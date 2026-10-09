use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex, OnceLock,
    },
    thread,
    time::{SystemTime, UNIX_EPOCH},
};

use crate::object_handles::{HandleError, ObjectHandle, StableHandleTable};
use crate::{
    contamination::{JavaContaminationMap, JavaContaminationSnapshot},
    runtime_guard::{RuntimeGuard, RuntimeRequirement, RuntimeRequirementKind},
    type_ownership::OwnershipDecision,
};
use jni::{
    errors::ThrowRuntimeExAndDefault,
    jni_sig, jni_str,
    objects::{Global, JClass, JObject, JString, JValue},
    refs::Reference,
    strings::JNIString,
    sys::{jint, jlong},
    AttachConfig, AttachmentExceptionPolicy, Env, EnvUnowned, InitArgsBuilder, JNIVersion, JavaVM,
    NativeMethod, DEFAULT_LOCAL_FRAME_CAPACITY,
};

const EXPECTED_FABRIC_SERVER_CLASS: &str =
    "net.minecraft.server.dedicated.MinecraftDedicatedServer";
const PHASE5_BLOCK_ENTITY_REGISTRY: &str = "minecraft:block_entity_type";
const PHASE5_BLOCK_ENTITY_TYPE: &str = "rsfabric:ownership_probe";
const PHASE6_SECOND_RUST_OBJECT_ID: u64 = 2;
const PHASE7_THIRD_RUST_OBJECT_ID: u64 = 3;

static PHASE4_CALLBACK_STATE: OnceLock<Mutex<Option<Arc<Phase4CallbackState>>>> = OnceLock::new();

fn delete_global_reference<T>(environment: &Env<'_>, reference: Global<T>)
where
    T: Into<JObject<'static>>
        + AsRef<JObject<'static>>
        + Default
        + Reference
        + Send
        + Sync
        + 'static,
{
    let raw_environment = environment.get_raw();
    let raw_reference = reference.into_raw();
    // Safety: `environment` is attached and `reference` transfers ownership of one live
    // global reference. DeleteGlobalRef cannot raise a Java exception.
    unsafe {
        let function_table = *raw_environment;
        ((*function_table).v1_1.DeleteGlobalRef)(raw_environment, raw_reference);
    }
}

fn with_attached_jni_scope<T>(
    java_vm: &JavaVM,
    operation: &str,
    callback: impl for<'local> FnOnce(&mut Env<'local>) -> jni::errors::Result<T>,
) -> Result<T, String> {
    let result = java_vm
        .attach_current_thread_with_config(
            || {
                AttachConfig::new()
                    .scoped(true)
                    .exceptions_policy(AttachmentExceptionPolicy::PreCheckPostCatch)
            },
            Some(DEFAULT_LOCAL_FRAME_CAPACITY),
            |environment| -> jni::errors::Result<Result<T, String>> {
                match callback(environment) {
                    Ok(_value) if clear_pending_jni_exception(environment) => Ok(Err(
                        "JNI callback returned with a pending Java exception".to_string(),
                    )),
                    Ok(value) => Ok(Ok(value)),
                    Err(error) => {
                        let description = error.to_string();
                        clear_pending_jni_exception(environment);
                        // CaughtJavaException owns a global reference. Drop it before
                        // the scoped attachment is detached, even when the callback
                        // also left a pending Java exception behind.
                        drop(error);
                        Ok(Err(description))
                    }
                }
            },
        )
        .map_err(|error| format!("{operation}: could not enter JNI scope: {error}"))?;
    result.map_err(|error| format!("{operation}: {error}"))
}

fn clear_pending_jni_exception(environment: &mut Env<'_>) -> bool {
    if !environment.exception_check() {
        return false;
    }
    let pending_exception = environment.exception_occurred();
    environment.exception_clear();
    drop(pending_exception);
    true
}

fn phase4_callbacks() -> Option<Arc<Phase4CallbackState>> {
    PHASE4_CALLBACK_STATE
        .get()?
        .lock()
        .ok()
        .and_then(|state| state.clone())
}

fn install_phase4_callbacks(callbacks: Arc<Phase4CallbackState>) -> Result<(), String> {
    let state = PHASE4_CALLBACK_STATE.get_or_init(|| Mutex::new(None));
    let mut state = state
        .lock()
        .map_err(|_| "Phase 4 JNI callback state lock is poisoned".to_string())?;
    if state.is_some() {
        return Err("Phase 4 JNI callback state was already initialized".into());
    }
    *state = Some(callbacks);
    Ok(())
}

fn remove_phase4_callbacks(expected: &Arc<Phase4CallbackState>) -> Result<(), String> {
    let state = PHASE4_CALLBACK_STATE
        .get()
        .ok_or_else(|| "Phase 4 JNI callback state was never initialized".to_string())?;
    let mut state = state
        .lock()
        .map_err(|_| "Phase 4 JNI callback state lock is poisoned".to_string())?;
    let Some(current) = state.as_ref() else {
        return Err("Phase 4 JNI callback state was already released".into());
    };
    if !Arc::ptr_eq(current, expected) {
        return Err("Phase 4 JNI callback state identity changed before JVM shutdown".into());
    }
    state.take();
    Ok(())
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Phase6ProbeStatus {
    pub materializations: u64,
    pub duplicate_requests: u64,
    pub releases: u64,
    pub stale_resolutions: u64,
    pub slot_reuses: u64,
    pub active_handles: usize,
    pub objects_without_handles: usize,
    pub handles_released_on_server_stop: usize,
    pub closed: bool,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Phase7ProbeStatus {
    pub checkpoints: u64,
    pub active_objects: usize,
    pub active_chunks: usize,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Phase8RuntimeRequirement {
    pub kind: RuntimeRequirementKind,
    pub subject: String,
}

#[derive(Clone, Debug)]
pub struct FullJavaLaunchConfiguration {
    pub main_class: String,
    pub classpath: String,
    pub jvm_arguments: Vec<String>,
    pub program_arguments: Vec<String>,
    pub working_directory: PathBuf,
    pub verify_phase8_restart: bool,
}

#[derive(Default)]
struct Phase6NativeObject {
    java_handle: Option<ObjectHandle>,
    materializing: bool,
    retired: bool,
}

enum Phase6MaterializationRequest {
    Existing(ObjectHandle),
    Create,
}

struct Phase6JavaObjectHandles {
    objects: HashMap<u64, Phase6NativeObject>,
    handles: StableHandleTable<Global<JObject<'static>>>,
    status: Phase6ProbeStatus,
    last_released: Option<ObjectHandle>,
    closed: bool,
}

impl Default for Phase6JavaObjectHandles {
    fn default() -> Self {
        Self::new(PHASE6_SECOND_RUST_OBJECT_ID)
    }
}

impl Phase6JavaObjectHandles {
    fn new(object_count: u64) -> Self {
        Self {
            objects: (1..=object_count)
                .map(|object_id| (object_id, Phase6NativeObject::default()))
                .collect(),
            handles: StableHandleTable::default(),
            status: Phase6ProbeStatus::default(),
            last_released: None,
            closed: false,
        }
    }

    fn reserve(&mut self, rust_object_id: u64) -> Result<Phase6MaterializationRequest, String> {
        if self.closed {
            return Err("cannot materialize an object after the Fabric server has stopped".into());
        }
        let object = self.objects.get_mut(&rust_object_id).ok_or_else(|| {
            format!("Rust object {rust_object_id} is not registered for Phase 6 materialization")
        })?;
        if object.retired {
            return Err(format!(
                "Rust object {rust_object_id} was retired after its Java object was released"
            ));
        }
        if let Some(handle) = object.java_handle {
            self.status.duplicate_requests += 1;
            return Ok(Phase6MaterializationRequest::Existing(handle));
        }
        if object.materializing {
            return Err(format!(
                "Rust object {rust_object_id} is already being materialized"
            ));
        }
        object.materializing = true;
        Ok(Phase6MaterializationRequest::Create)
    }

    fn cancel_reservation(&mut self, rust_object_id: u64) {
        if let Some(object) = self.objects.get_mut(&rust_object_id) {
            object.materializing = false;
        }
    }

    fn complete_materialization(
        &mut self,
        rust_object_id: u64,
        object: Global<JObject<'static>>,
    ) -> Result<ObjectHandle, String> {
        if self.closed {
            return Err("Fabric server stopped while a Java object was being materialized".into());
        }
        if !self
            .objects
            .get(&rust_object_id)
            .is_some_and(|object| object.materializing && object.java_handle.is_none())
        {
            return Err(format!(
                "Rust object {rust_object_id} has no matching materialization request"
            ));
        }
        let handle = self
            .handles
            .insert(object)
            .map_err(|error| format!("cannot allocate Java object handle: {error}"))?;
        let native_object = self
            .objects
            .get_mut(&rust_object_id)
            .expect("validated Rust object remains registered");
        native_object.materializing = false;
        native_object.java_handle = Some(handle);
        self.status.materializations += 1;
        if self
            .last_released
            .is_some_and(|released| handle.reuses_slot_after(released))
        {
            self.status.slot_reuses += 1;
        }
        Ok(handle)
    }

    fn resolve<'local>(
        &mut self,
        environment: &mut jni::Env<'local>,
        raw_handle: u64,
    ) -> Result<Option<JObject<'local>>, String> {
        if self.closed {
            return Err("cannot resolve a Java object after the Fabric server has stopped".into());
        }
        let handle = match ObjectHandle::from_raw(raw_handle) {
            Ok(handle) => handle,
            Err(HandleError::Invalid) => {
                self.status.stale_resolutions += 1;
                return Ok(None);
            }
            Err(error) => return Err(format!("cannot decode Java object handle: {error}")),
        };
        let reference = match self.handles.get(handle) {
            Ok(reference) => reference,
            Err(HandleError::Stale) => {
                self.status.stale_resolutions += 1;
                return Ok(None);
            }
            Err(error) => return Err(format!("cannot resolve Java object handle: {error}")),
        };
        environment
            .new_local_ref(reference)
            .map(Some)
            .map_err(|error| {
                format!("cannot create a local reference for Java object handle: {error}")
            })
    }

    fn release(
        &mut self,
        environment: &Env<'_>,
        rust_object_id: u64,
        raw_handle: u64,
    ) -> Result<(), String> {
        if self.closed {
            return Err("cannot release a Java object after the Fabric server has stopped".into());
        }
        let handle = ObjectHandle::from_raw(raw_handle)
            .map_err(|error| format!("cannot release invalid Java object handle: {error}"))?;
        let object = self.objects.get(&rust_object_id).ok_or_else(|| {
            format!("Rust object {rust_object_id} is not registered for Phase 6 materialization")
        })?;
        if object.java_handle != Some(handle) || object.materializing {
            return Err(format!(
                "Rust object {rust_object_id} does not own the supplied Java object handle"
            ));
        }
        let reference = self
            .handles
            .remove(handle)
            .map_err(|error| format!("cannot release Java object handle: {error}"))?;
        delete_global_reference(environment, reference);
        let object = self
            .objects
            .get_mut(&rust_object_id)
            .expect("validated Rust object remains registered");
        object.java_handle = None;
        object.retired = true;
        self.status.releases += 1;
        self.last_released = Some(handle);
        Ok(())
    }

    fn validate_release(&self, rust_object_id: u64, handle: ObjectHandle) -> Result<(), String> {
        if self.closed {
            return Err("cannot release a Java object after the Fabric server has stopped".into());
        }
        let object = self.objects.get(&rust_object_id).ok_or_else(|| {
            format!("Rust object {rust_object_id} is not registered for Phase 6 materialization")
        })?;
        if object.java_handle != Some(handle) || object.materializing {
            return Err(format!(
                "Rust object {rust_object_id} does not own the supplied Java object handle"
            ));
        }
        self.handles
            .get(handle)
            .map(|_| ())
            .map_err(|error| format!("cannot release Java object handle: {error}"))
    }

    fn discard_failed_commit(
        &mut self,
        environment: &Env<'_>,
        rust_object_id: u64,
        handle: ObjectHandle,
    ) -> Result<(), String> {
        self.validate_release(rust_object_id, handle)?;
        let reference = self
            .handles
            .remove(handle)
            .map_err(|error| format!("cannot undo Java object handle commit: {error}"))?;
        delete_global_reference(environment, reference);
        let object = self
            .objects
            .get_mut(&rust_object_id)
            .expect("validated Rust object remains registered");
        object.java_handle = None;
        object.materializing = false;
        self.status.materializations = self.status.materializations.saturating_sub(1);
        if self
            .last_released
            .is_some_and(|released| handle.reuses_slot_after(released))
        {
            self.status.slot_reuses = self.status.slot_reuses.saturating_sub(1);
        }
        Ok(())
    }

    fn close(&mut self, environment: &Env<'_>) -> Result<(), String> {
        if self.closed {
            return Err("Phase 6 Java object handles were closed more than once".into());
        }
        let materialization_in_progress = self.objects.values().any(|object| object.materializing);
        self.status.handles_released_on_server_stop = self.handles.len();
        for reference in self.handles.drain() {
            delete_global_reference(environment, reference);
        }
        for object in self.objects.values_mut() {
            object.java_handle = None;
            object.retired = true;
        }
        self.closed = true;
        self.status.active_handles = self.handles.len();
        self.status.objects_without_handles = self
            .objects
            .values()
            .filter(|object| object.java_handle.is_none())
            .count();
        self.status.closed = true;
        if materialization_in_progress {
            Err("Fabric server stopped during a Java object materialization".into())
        } else {
            Ok(())
        }
    }

    fn snapshot(&self) -> Phase6ProbeStatus {
        let mut status = self.status;
        status.active_handles = self.handles.len();
        status.objects_without_handles = self
            .objects
            .values()
            .filter(|object| object.java_handle.is_none())
            .count();
        status.closed = self.closed;
        status
    }
}

struct Phase4CallbackState {
    server_started: AtomicBool,
    server_run_loop_entered: AtomicBool,
    world_session_opening: AtomicBool,
    server_stopped: AtomicBool,
    server_stop_requested: AtomicBool,
    listener_interest: AtomicU64,
    event_dispatches: AtomicU64,
    server_identity: Mutex<Option<i32>>,
    server_class: Mutex<Option<String>>,
    server_world_directory: Mutex<Option<PathBuf>>,
    contamination: Mutex<JavaContaminationMap>,
    phase6_handles: Mutex<Phase6JavaObjectHandles>,
    phase7_probe: bool,
    phase7_checkpoints: AtomicU64,
    runtime_guard: RuntimeGuard,
    failure: Mutex<Option<String>>,
    world_save_failure: Mutex<Option<String>>,
}

impl Phase4CallbackState {
    fn new(phase7_probe: bool) -> Self {
        Self {
            server_started: AtomicBool::new(false),
            server_run_loop_entered: AtomicBool::new(false),
            world_session_opening: AtomicBool::new(false),
            server_stopped: AtomicBool::new(false),
            server_stop_requested: AtomicBool::new(false),
            listener_interest: AtomicU64::new(0),
            event_dispatches: AtomicU64::new(0),
            server_identity: Mutex::new(None),
            server_class: Mutex::new(None),
            server_world_directory: Mutex::new(None),
            contamination: Mutex::new(JavaContaminationMap::default()),
            phase6_handles: Mutex::new(Phase6JavaObjectHandles::new(if phase7_probe {
                PHASE7_THIRD_RUST_OBJECT_ID
            } else {
                PHASE6_SECOND_RUST_OBJECT_ID
            })),
            phase7_probe,
            phase7_checkpoints: AtomicU64::new(0),
            runtime_guard: RuntimeGuard::default(),
            failure: Mutex::new(None),
            world_save_failure: Mutex::new(None),
        }
    }

    fn record_server(
        &self,
        class_name: String,
        identity: i32,
        world_directory: PathBuf,
    ) -> Result<(), String> {
        if class_name != EXPECTED_FABRIC_SERVER_CLASS {
            return Err(format!(
                "server lifecycle callback received {}, expected {}",
                class_name, EXPECTED_FABRIC_SERVER_CLASS
            ));
        }

        let mut server_class = self
            .server_class
            .lock()
            .map_err(|_| "server class state lock is poisoned".to_string())?;
        if server_class
            .as_deref()
            .is_some_and(|observed| observed != class_name)
        {
            return Err("Fabric lifecycle callback changed MinecraftServer runtime class".into());
        }
        *server_class = Some(class_name);
        drop(server_class);

        let mut server_identity = self
            .server_identity
            .lock()
            .map_err(|_| "server identity lock is poisoned".to_string())?;
        if server_identity.is_some_and(|observed| observed != identity) {
            return Err("Fabric lifecycle callback changed MinecraftServer object identity".into());
        }
        *server_identity = Some(identity);
        drop(server_identity);

        if !world_directory.is_absolute() {
            return Err("Fabric lifecycle returned a non-absolute Minecraft world path".into());
        }
        let mut server_world_directory = self
            .server_world_directory
            .lock()
            .map_err(|_| "server world-directory state lock is poisoned".to_string())?;
        if server_world_directory
            .as_ref()
            .is_some_and(|observed| observed != &world_directory)
        {
            return Err(
                "Fabric lifecycle callback changed the active Minecraft world directory".into(),
            );
        }
        if server_world_directory.is_none() {
            println!(
                "RS_FABRIC_PHASE4_SERVER_WORLD_DIRECTORY path={}",
                world_directory.display()
            );
        }
        *server_world_directory = Some(world_directory);
        Ok(())
    }

    fn fail(&self, message: String) {
        if let Ok(mut failure) = self.failure.lock() {
            if failure.is_none() {
                eprintln!("RS_FABRIC_PHASE4_CALLBACK_FAILED detail={message:?}");
                *failure = Some(message);
            }
        }
    }

    fn failure(&self) -> Option<String> {
        self.failure.lock().ok().and_then(|failure| failure.clone())
    }

    fn record_world_save_failure(&self, message: String) {
        if let Ok(mut failure) = self.world_save_failure.lock() {
            if failure.is_none() {
                eprintln!("RS_FABRIC_PHASE8_WORLD_SAVE_FAILURE_REPORTED detail={message:?}");
                *failure = Some(message);
            }
        }
    }

    fn world_save_failure(&self) -> Option<String> {
        self.world_save_failure
            .lock()
            .ok()
            .and_then(|failure| failure.clone())
    }

    fn record_runtime_requirement(&self, kind: &str, subject: String) {
        let requirement = RuntimeRequirement {
            kind: RuntimeRequirementKind::parse(kind),
            subject,
        };
        if self.runtime_guard.invalidate(requirement.clone()) {
            eprintln!(
                "RS_FABRIC_RUNTIME_REQUIREMENT_INVALIDATED kind={} subject={:?}",
                requirement.kind.as_str(),
                requirement.subject
            );
        }
    }

    fn runtime_requirement(&self) -> Option<Phase8RuntimeRequirement> {
        self.runtime_guard
            .requirement()
            .map(|requirement| Phase8RuntimeRequirement {
                kind: requirement.kind,
                subject: requirement.subject,
            })
    }

    fn register_java_owned_type(
        &self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<(), String> {
        self.contamination
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?
            .register_java_owned_type(registry, id, runtime_class)
    }

    fn classify_type(&self, registry: &str, id: &str) -> Result<OwnershipDecision, String> {
        let contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?;
        Ok(contamination.classify_type(registry, id))
    }

    fn observe_java_owned_instance(
        &self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<OwnershipDecision, String> {
        self.contamination
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?
            .observe_java_instance(registry, id, runtime_class)
    }

    fn phase5_probe_status(&self) -> Result<(usize, u64), String> {
        let contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?;
        Ok((
            contamination.type_registration_count(),
            contamination
                .observed_instance_count(PHASE5_BLOCK_ENTITY_REGISTRY, PHASE5_BLOCK_ENTITY_TYPE),
        ))
    }

    fn contamination_snapshot(&self) -> Result<JavaContaminationSnapshot, String> {
        self.contamination
            .lock()
            .map_err(|_| "Java contamination map lock is poisoned".to_string())?
            .snapshot()
    }

    fn validate_phase7_checkpoint(&self, stage: jint) -> Result<(), String> {
        if !self.phase7_probe {
            return Err("Phase 7 contamination checkpoint was requested outside Phase 7".into());
        }
        let snapshot = self.contamination_snapshot()?;
        let expected: &[(i32, i32)] = match stage {
            0 => &[],
            1 => &[(0, 0), (1, 0)],
            2 => &[(1, 0)],
            3 => &[(1, 0), (16, 0)],
            4 => &[(16, 0)],
            5 => &[],
            _ => return Err(format!("unknown Phase 7 contamination checkpoint {stage}")),
        };
        let actual = snapshot
            .objects
            .iter()
            .map(|object| (object.block_x, object.block_z))
            .collect::<Vec<_>>();
        if actual != expected {
            return Err(format!(
                "Phase 7 checkpoint {stage} expected object positions {expected:?}, received {actual:?}"
            ));
        }
        let expected_chunk_xs: &[i32] = match stage {
            0 | 5 => &[],
            1 | 2 => &[0],
            3 => &[0, 1],
            4 => &[1],
            _ => unreachable!(),
        };
        let actual_chunk_xs = snapshot
            .chunks
            .iter()
            .map(|chunk| {
                if chunk.key.dimension() != "minecraft:overworld"
                    || chunk.key.z() != 0
                    || chunk.contributors.is_empty()
                {
                    return Err(format!(
                        "Phase 7 checkpoint has an invalid chunk entry: {chunk:?}"
                    ));
                }
                Ok(chunk.key.x())
            })
            .collect::<Result<Vec<_>, _>>()?;
        if actual_chunk_xs != expected_chunk_xs {
            return Err(format!(
                "Phase 7 checkpoint {stage} expected chunk X coordinates {expected_chunk_xs:?}, received {actual_chunk_xs:?}"
            ));
        }
        if self.classify_type(PHASE5_BLOCK_ENTITY_REGISTRY, PHASE5_BLOCK_ENTITY_TYPE)?
            != OwnershipDecision::JavaOwned
            || self.classify_type(PHASE5_BLOCK_ENTITY_REGISTRY, "minecraft:furnace")?
                != OwnershipDecision::Unclassified
        {
            return Err("Phase 7 exact type policy changed during live object indexing".into());
        }
        if stage == 1
            && snapshot
                .chunks
                .first()
                .map(|chunk| chunk.contributors.len())
                != Some(2)
        {
            return Err(
                "two objects in one chunk did not create two independent contributors".into(),
            );
        }
        if stage == 2
            && snapshot
                .chunks
                .first()
                .map(|chunk| chunk.contributors.len())
                != Some(1)
        {
            return Err(
                "removing one object incorrectly cleared a shared chunk contributor".into(),
            );
        }
        if stage == 5 && self.phase5_probe_status()?.1 != 3 {
            return Err(
                "Phase 7 did not observe exactly three materialized custom instances".into(),
            );
        }
        self.phase7_checkpoints.fetch_add(1, Ordering::AcqRel);
        Ok(())
    }

    fn phase6_probe_status(&self) -> Result<Phase6ProbeStatus, String> {
        Ok(self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?
            .snapshot())
    }

    fn phase7_probe_status(&self) -> Result<Phase7ProbeStatus, String> {
        let contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
        Ok(Phase7ProbeStatus {
            checkpoints: self.phase7_checkpoints.load(Ordering::Acquire),
            active_objects: contamination.active_object_count(),
            active_chunks: contamination.active_chunk_count(),
        })
    }

    fn complete_materialization(
        &self,
        environment: &Env<'_>,
        rust_object_id: u64,
        object: Global<JObject<'static>>,
        registry: &str,
        type_id: &str,
        dimension: &str,
        block_x: i32,
        block_z: i32,
    ) -> Result<ObjectHandle, String> {
        let mut handles = self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?;
        if self.phase7_probe {
            let mut contamination = self
                .contamination
                .lock()
                .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
            let handle = handles.complete_materialization(rust_object_id, object)?;
            let record = contamination
                .record_java_object(handle, registry, type_id, dimension, block_x, block_z);
            if let Err(error) = record {
                handles.discard_failed_commit(environment, rust_object_id, handle)?;
                return Err(error);
            }
            Ok(handle)
        } else {
            handles.complete_materialization(rust_object_id, object)
        }
    }

    fn release_materialized_object(
        &self,
        environment: &Env<'_>,
        rust_object_id: u64,
        raw_handle: u64,
    ) -> Result<(), String> {
        let mut handles = self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?;
        let handle = ObjectHandle::from_raw(raw_handle)
            .map_err(|error| format!("cannot release invalid Java object handle: {error}"))?;
        handles.validate_release(rust_object_id, handle)?;
        if self.phase7_probe {
            let mut contamination = self
                .contamination
                .lock()
                .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
            contamination.remove_java_object(handle)?;
            // Keep the map lock until the handle table has invalidated the same object.
            return handles.release(environment, rust_object_id, raw_handle);
        }
        handles.release(environment, rust_object_id, raw_handle)
    }
}

/// Persistent handle for the optional JVM island used by the runtime.
#[derive(bevy_ecs::prelude::Resource)]
// JNI calls may run on long-lived Bevy task-pool workers. Keep each attachment
// scoped so those workers detach before an embedded JVM is destroyed.
pub struct JavaCallbackRuntime {
    java_vm: Option<JavaVM>,
    phase4_callbacks: Option<Arc<Phase4CallbackState>>,
    bridge_class: Option<Global<JClass<'static>>>,
    embedded_fabric: bool,
    full_java_launch: Option<FullJavaLaunchConfiguration>,
}

impl JavaCallbackRuntime {
    pub fn start(callback_jar: &Path) -> Result<Self, String> {
        if !callback_jar.is_file() {
            return Err(format!(
                "callback jar does not exist or is not a file: {}",
                callback_jar.display()
            ));
        }
        let callback_jar = callback_jar
            .canonicalize()
            .map_err(|error| format!("cannot resolve callback jar path: {error}"))?;
        let classpath = std::env::join_paths([callback_jar.as_os_str()])
            .map_err(|error| {
                format!("callback jar path cannot be used as a JVM classpath: {error}")
            })?
            .into_string()
            .map_err(|_| "callback jar path is not valid UTF-8".to_string())?;

        let java_vm = create_java_vm(classpath, Vec::new(), false)?;

        Ok(Self {
            java_vm: Some(java_vm),
            phase4_callbacks: None,
            bridge_class: None,
            embedded_fabric: false,
            full_java_launch: None,
        })
    }

    pub fn start_embedded_fabric(
        config_path: &Path,
        game_directory: Option<&Path>,
        tick_probe: bool,
        phase5_probe: bool,
        phase6_probe: bool,
        phase7_probe: bool,
        phase8_probe: Option<&str>,
    ) -> Result<Self, String> {
        if phase6_probe && phase7_probe || phase8_probe.is_some() && (phase6_probe || phase7_probe)
        {
            return Err("Phase 6, Phase 7, and Phase 8 probes cannot share one run".into());
        }
        let config_bytes = std::fs::read(config_path)
            .map_err(|error| format!("cannot read embedded Fabric launch config: {error}"))?;
        let config: serde_json::Value = serde_json::from_slice(&config_bytes)
            .map_err(|error| format!("invalid embedded Fabric launch config: {error}"))?;
        let main_class = config
            .get("mainClass")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| "embedded Fabric launch config has no mainClass".to_string())?;
        if main_class != "net.fabricmc.devlaunchinjector.Main" {
            return Err(format!(
                "unexpected Fabric development launcher main class {main_class:?}"
            ));
        }
        let classpath = config
            .get("classpath")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| "embedded Fabric launch config has no classpath".to_string())?
            .to_owned();
        let default_game_directory = config
            .get("workingDirectory")
            .and_then(serde_json::Value::as_str)
            .map(PathBuf::from)
            .ok_or_else(|| "embedded Fabric launch config has no workingDirectory".to_string())?;
        let game_directory = game_directory.unwrap_or(&default_game_directory);
        std::fs::create_dir_all(game_directory).map_err(|error| {
            format!(
                "cannot create Fabric game directory {}: {error}",
                game_directory.display()
            )
        })?;
        let game_directory = game_directory.canonicalize().map_err(|error| {
            format!(
                "cannot resolve Fabric game directory {}: {error}",
                game_directory.display()
            )
        })?;
        validate_fabric_game_directory(&game_directory)?;

        let original_jvm_options = config
            .get("jvmArgs")
            .and_then(serde_json::Value::as_array)
            .ok_or_else(|| "embedded Fabric launch config has no jvmArgs array".to_string())?
            .iter()
            .map(|value| {
                value
                    .as_str()
                    .map(ToOwned::to_owned)
                    .ok_or_else(|| "Fabric JVM argument is not a string".to_string())
            })
            .collect::<Result<Vec<_>, _>>()?;
        let runtime_guard_enabled = !phase6_probe || phase8_probe.is_some();
        let native_class_definition_gate =
            validate_observer_launch_arguments(&original_jvm_options, runtime_guard_enabled)?;
        let mut jvm_options = original_jvm_options.clone();
        if let Some(native_agent) = native_class_definition_gate {
            let observer_position = jvm_options
                .iter()
                .position(|argument| argument.starts_with("-javaagent:"))
                .ok_or_else(|| {
                    "embedded Fabric observer -javaagent disappeared after validation".to_string()
                })?;
            jvm_options.insert(
                observer_position,
                format!("-agentpath:{}", native_agent.display()),
            );
        }
        let program_arguments = config
            .get("programArgs")
            .and_then(serde_json::Value::as_array)
            .ok_or_else(|| "embedded Fabric launch config has no programArgs array".to_string())?
            .iter()
            .map(|value| {
                value
                    .as_str()
                    .map(ToOwned::to_owned)
                    .ok_or_else(|| "Fabric program argument is not a string".to_string())
            })
            .collect::<Result<Vec<_>, _>>()?;
        jvm_options.push(format!("-Duser.dir={}", game_directory.display()));
        if let Some(temp_directory) = std::env::var_os("TMPDIR") {
            jvm_options.push(format!(
                "-Djava.io.tmpdir={}",
                PathBuf::from(temp_directory).display()
            ));
        }
        if tick_probe {
            jvm_options.push("-Drsfabric.phase4.tickProbe=true".into());
        }
        if phase5_probe {
            jvm_options.push("-Drsfabric.phase5.probe=true".into());
        }
        if phase6_probe {
            jvm_options.push("-Drsfabric.phase6.probe=true".into());
        }
        if phase7_probe {
            jvm_options.push("-Drsfabric.phase7.probe=true".into());
        }
        // Runtime guarding is enabled for normal embedded launches and all Phase 8
        // probes. Phase 6's isolated fixture deliberately exercises bridge-level
        // off-thread rejection, so the Thread.start guard must stay out of that one
        // legacy regression run.
        if runtime_guard_enabled {
            jvm_options.push("-Drsfabric.observer.runtimeGuard=true".into());
        }
        if let Some(probe) = phase8_probe {
            if !matches!(
                probe,
                "class"
                    | "hidden"
                    | "retransform"
                    | "thread"
                    | "mixin-thread"
                    | "mixin-provenance"
                    | "thread-init-failure"
                    | "session-init-failure"
                    | "save-failure"
                    | "dispatch-race"
                    | "world-drift"
            ) {
                return Err(format!("unknown Phase 8 probe kind {probe:?}"));
            }
            let protocol_gate =
                std::env::var_os("RS_FABRIC_PHASE8_PROTOCOL_GATE").ok_or_else(|| {
                    "Phase 8 live probe needs RS_FABRIC_PHASE8_PROTOCOL_GATE".to_string()
                })?;
            jvm_options.push(format!("-Drsfabric.phase8.probe={probe}"));
            if probe == "dispatch-race" {
                jvm_options.push("-Drsfabric.phase8.dispatchRace=true".into());
            }
            jvm_options.push(format!(
                "-Drsfabric.phase8.protocolGate={}",
                PathBuf::from(protocol_gate).display()
            ));
            jvm_options.push(format!(
                "-Drsfabric.phase8.gameDirectory={}",
                game_directory.display()
            ));
        }
        jvm_options.push("-Drsfabric.phase4.embeddedHost=true".into());

        let full_java_launch = FullJavaLaunchConfiguration {
            main_class: main_class.to_owned(),
            classpath: classpath.clone(),
            jvm_arguments: original_jvm_options,
            program_arguments: program_arguments.clone(),
            working_directory: game_directory.clone(),
            verify_phase8_restart: phase8_probe.is_some_and(|probe| {
                probe != "thread-init-failure" && probe != "session-init-failure"
            }),
        };

        validate_embedded_jdk17()?;
        let java_vm = create_java_vm(classpath, jvm_options, true)?;
        let callbacks = Arc::new(Phase4CallbackState::new(phase7_probe));
        install_phase4_callbacks(callbacks.clone())?;
        let bridge_class = register_phase4_native_callbacks(&java_vm)?;
        start_fabric_server(&java_vm, &bridge_class, main_class, &program_arguments)?;

        Ok(Self {
            java_vm: Some(java_vm),
            phase4_callbacks: Some(callbacks),
            bridge_class: Some(bridge_class),
            embedded_fabric: true,
            full_java_launch: Some(full_java_launch),
        })
    }

    /// Makes the single coarse Java call required by the Phase 3 proof.
    pub fn invoke_once(&self, payload: &str) -> Result<String, String> {
        with_attached_jni_scope(self.java_vm()?, "JVM callback failed", |environment| {
            let callback_class =
                environment.find_class(jni_str!("dev/rsfabric/bridge/Phase3CallbackProbe"))?;
            let request = environment.new_string(payload)?;
            let response = environment.call_static_method(
                callback_class,
                jni_str!("onRustInvocation"),
                jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                &[JValue::Object(&request)],
            )?;
            let response = JString::cast_local(environment, response.l()?)?;
            response.try_to_string(environment)
        })
    }

    fn java_vm(&self) -> Result<&JavaVM, String> {
        self.java_vm
            .as_ref()
            .ok_or_else(|| "embedded compatibility JVM was already destroyed".into())
    }

    pub fn phase4_event_dispatches(&self) -> u64 {
        self.phase4_callbacks
            .as_ref()
            .map(|callbacks| callbacks.event_dispatches.load(Ordering::Acquire))
            .unwrap_or(0)
    }

    pub fn phase4_listener_interest(&self) -> u64 {
        self.phase4_callbacks
            .as_ref()
            .map(|callbacks| callbacks.listener_interest.load(Ordering::Acquire))
            .unwrap_or(0)
    }

    pub fn phase4_server_started(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.server_started.load(Ordering::Acquire))
    }

    pub fn phase4_server_run_loop_entered(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.server_run_loop_entered.load(Ordering::Acquire))
    }

    pub fn phase4_world_session_opening(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.world_session_opening.load(Ordering::Acquire))
    }

    pub fn phase4_server_world_directory(&self) -> Option<PathBuf> {
        self.phase4_callbacks.as_ref().and_then(|callbacks| {
            callbacks
                .server_world_directory
                .lock()
                .ok()
                .and_then(|directory| directory.clone())
        })
    }

    pub fn phase4_server_stopped(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.server_stopped.load(Ordering::Acquire))
    }

    pub fn phase4_dispatch_enabled(&self) -> bool {
        self.phase4_callbacks.as_ref().is_some_and(|callbacks| {
            callbacks.listener_interest.load(Ordering::Acquire) > 0
                && callbacks.server_started.load(Ordering::Acquire)
                && !callbacks.server_stopped.load(Ordering::Acquire)
                && !callbacks.server_stop_requested.load(Ordering::Acquire)
                && callbacks.runtime_guard.is_safe()
        })
    }

    pub fn phase4_failure(&self) -> Option<String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.failure())
    }

    pub fn phase4_world_save_failure(&self) -> Option<String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.world_save_failure())
    }

    pub fn phase4_server_class(&self) -> Option<String> {
        self.phase4_callbacks.as_ref().and_then(|callbacks| {
            callbacks
                .server_class
                .lock()
                .ok()
                .and_then(|server_class| server_class.clone())
        })
    }

    pub fn phase4_server_identity(&self) -> Option<i32> {
        self.phase4_callbacks.as_ref().and_then(|callbacks| {
            callbacks
                .server_identity
                .lock()
                .ok()
                .and_then(|identity| *identity)
        })
    }

    pub fn phase5_probe_status(&self) -> Result<(usize, u64), String> {
        self.phase4_callbacks
            .as_ref()
            .ok_or_else(|| "Phase 5 ownership probe needs embedded Fabric".to_string())?
            .phase5_probe_status()
    }

    pub fn phase6_probe_status(&self) -> Result<Phase6ProbeStatus, String> {
        self.phase4_callbacks
            .as_ref()
            .ok_or_else(|| "Phase 6 handle probe needs embedded Fabric".to_string())?
            .phase6_probe_status()
    }

    pub fn phase7_probe_status(&self) -> Result<Phase7ProbeStatus, String> {
        self.phase4_callbacks
            .as_ref()
            .ok_or_else(|| "Phase 7 contamination probe needs embedded Fabric".to_string())?
            .phase7_probe_status()
    }

    pub fn phase8_runtime_requirement(&self) -> Option<Phase8RuntimeRequirement> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.runtime_requirement())
    }

    pub fn full_java_launch_configuration(&self) -> Option<FullJavaLaunchConfiguration> {
        self.full_java_launch.clone()
    }

    pub fn is_fabric_server(&self) -> bool {
        self.embedded_fabric
    }

    pub fn request_fabric_server_stop(&self) -> Result<(), String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "server stop request needs the embedded Fabric runtime".to_string())?;
        let bridge_class = self.require_bridge_class()?;
        if callbacks
            .server_stop_requested
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return Err("embedded Fabric server stop was already requested".into());
        }
        let result = with_attached_jni_scope(
            self.java_vm()?,
            "cannot stop embedded Fabric server",
            |environment| {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("requestStop"),
                    jni_sig!("()V"),
                    &[],
                )?;
                Ok(())
            },
        );
        if result.is_err() {
            callbacks
                .server_stop_requested
                .store(false, Ordering::Release);
        }
        result
    }

    pub fn await_fabric_server_exit(&self, timeout_millis: u64) -> Result<(), String> {
        let bridge_class = self.require_bridge_class()?;
        with_attached_jni_scope(
            self.java_vm()?,
            "could not confirm embedded Fabric process exit",
            |environment| {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("awaitEmbeddedServerExit"),
                    jni_sig!("(J)V"),
                    &[JValue::Long(timeout_millis as jlong)],
                )?;
                Ok(())
            },
        )
    }

    pub fn await_failed_fabric_startup_before_world_open(
        &self,
        timeout_millis: u64,
    ) -> Result<(), String> {
        if self.phase4_world_session_opening()
            || self.phase4_server_run_loop_entered()
            || self.phase4_server_started()
        {
            return Err("refusing startup fallback after Minecraft entered world loading".into());
        }
        let bridge_class = self.require_bridge_class()?;
        with_attached_jni_scope(
            self.java_vm()?,
            "cannot close failed pre-world Fabric startup",
            |environment| {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("awaitEmbeddedStartupFailureBeforeWorldOpen"),
                    jni_sig!("(J)V"),
                    &[JValue::Long(timeout_millis as jlong)],
                )?;
                Ok(())
            },
        )
    }

    pub fn await_failed_fabric_startup_after_world_session(
        &self,
        timeout_millis: u64,
    ) -> Result<(), String> {
        if !self.phase4_world_session_opening()
            || self.phase4_server_run_loop_entered()
            || self.phase4_server_started()
        {
            return Err(
                "post-session startup failure was not before Minecraft server startup".into(),
            );
        }
        let bridge_class = self.require_bridge_class()?;
        with_attached_jni_scope(
            self.java_vm()?,
            "cannot close failed post-session Fabric startup",
            |environment| {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("awaitEmbeddedStartupFailureAfterWorldSession"),
                    jni_sig!("(J)V"),
                    &[JValue::Long(timeout_millis as jlong)],
                )?;
                Ok(())
            },
        )
    }

    pub fn destroy_embedded_jvm(&mut self) -> Result<(), String> {
        if !self.embedded_fabric {
            return Err("FULL_JAVA fallback can only destroy an embedded Fabric JVM".into());
        }
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "embedded Fabric callback state was already released".to_string())?;
        let mut handle_close_error = None;
        {
            let java_vm = self
                .java_vm
                .as_ref()
                .ok_or_else(|| "embedded compatibility JVM was already destroyed".to_string())?;
            with_attached_jni_scope(java_vm, "could not release Java handles", |environment| {
                match callbacks.phase6_handles.lock() {
                    Ok(mut handles) if !handles.closed => {
                        if let Err(error) = handles.close(environment) {
                            handle_close_error = Some(error);
                        }
                    }
                    Ok(_) => {}
                    Err(_) => {
                        handle_close_error =
                            Some("Phase 6 Java object handle registry lock is poisoned".into());
                    }
                }
                Ok(())
            })?;
        }
        if let Some(error) = handle_close_error {
            return Err(error);
        }
        remove_phase4_callbacks(&callbacks)?;
        let callbacks = self
            .phase4_callbacks
            .take()
            .expect("callback state was checked immediately before removal");
        let bridge_class = self.bridge_class.take();
        {
            let java_vm = self
                .java_vm
                .as_ref()
                .ok_or_else(|| "embedded compatibility JVM was already destroyed".to_string())?;
            with_attached_jni_scope(java_vm, "could not release JNI globals", |environment| {
                if let Some(bridge_class) = bridge_class {
                    delete_global_reference(environment, bridge_class);
                }
                drop(callbacks);
                Ok(())
            })?;
        }
        let java_vm = self
            .java_vm
            .take()
            .ok_or_else(|| "embedded compatibility JVM was already destroyed".to_string())?;
        // Safety: server/launcher threads have joined; callback state and every JNI
        // global reference owned by this bridge were released above.
        unsafe { java_vm.destroy() }
            .map_err(|error| format!("could not destroy the embedded Fabric JVM: {error}"))?;
        drop(java_vm);
        self.embedded_fabric = false;
        println!("RS_FABRIC_PHASE8_EMBEDDED_JVM_DESTROYED");
        Ok(())
    }

    pub fn dispatch_phase4_fabric_tick(&self, sequence: u64) -> Result<u64, String> {
        let callbacks = self.phase4_callbacks.as_ref().ok_or_else(|| {
            "Rust-originated Fabric tick needs the embedded Fabric runtime".to_string()
        })?;
        if callbacks.listener_interest.load(Ordering::Acquire) == 0 {
            return Err("Rust attempted a Fabric tick dispatch without listener interest".into());
        }
        if !callbacks.server_started.load(Ordering::Acquire)
            || callbacks.server_stopped.load(Ordering::Acquire)
            || callbacks.server_stop_requested.load(Ordering::Acquire)
            || !callbacks.runtime_guard.is_safe()
        {
            return Err(
                "Rust attempted a Fabric tick dispatch outside the running lifecycle".into(),
            );
        }
        let expected_sequence = callbacks.event_dispatches.load(Ordering::Acquire) + 1;
        if sequence != expected_sequence {
            return Err(format!(
                "Rust Fabric event sequence {sequence} is not the next expected sequence {expected_sequence}"
            ));
        }
        let bridge_class = self.require_bridge_class()?;
        let observed = with_attached_jni_scope(
            self.java_vm()?,
            "Rust-originated Fabric tick dispatch failed",
            |environment| {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("dispatchRustServerTick"),
                        jni_sig!("(J)J"),
                        &[JValue::Long(sequence as jlong)],
                    )?
                    .j()
                    .map(|value| value as u64)
            },
        )?;
        if observed != sequence {
            return Err(format!(
                "Fabric returned Rust event sequence {observed}, expected {sequence}"
            ));
        }
        callbacks
            .event_dispatches
            .store(sequence, Ordering::Release);
        Ok(observed)
    }

    fn require_bridge_class(&self) -> Result<&Global<JClass<'static>>, String> {
        self.bridge_class
            .as_ref()
            .ok_or_else(|| "this JVM runtime has no embedded Fabric bridge class".to_string())
    }
}

pub fn run_full_java_server(
    configuration: &FullJavaLaunchConfiguration,
    saved_world_directory: Option<&Path>,
) -> Result<(), String> {
    let java_home = validate_embedded_jdk17()?;
    let resolved_saved_world_directory = if let Some(world_directory) = saved_world_directory {
        let resolved = world_directory.canonicalize().map_err(|error| {
            format!("cannot resolve the saved Minecraft world directory: {error}")
        })?;
        if !resolved.is_dir() || !resolved.join("level.dat").is_file() {
            return Err(format!(
                "refusing FULL_JAVA restart without the saved Minecraft world at {}",
                resolved.display()
            ));
        }
        if resolved.to_str().is_none() {
            return Err(
                "saved Minecraft world path is not representable as a Java system property".into(),
            );
        }
        println!(
            "RS_FABRIC_PHASE8_SAVED_WORLD_CONFIRMED path={}",
            resolved.display()
        );
        Some(resolved)
    } else {
        println!("RS_FABRIC_PHASE8_NO_SAVED_WORLD_REQUIRED startup_failed_before_world_open=true");
        None
    };
    let java = java_home
        .join("bin")
        .join(if cfg!(windows) { "java.exe" } else { "java" });
    let temporary_directory = std::env::var_os("TMPDIR")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    std::fs::create_dir_all(&temporary_directory).map_err(|error| {
        format!(
            "cannot create FULL_JAVA observer report directory {}: {error}",
            temporary_directory.display()
        )
    })?;
    let timestamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|error| {
            format!("system clock cannot name the FULL_JAVA observer report: {error}")
        })?
        .as_nanos();
    let observer_output = temporary_directory.join(format!(
        "rs-fabric-full-java-observations-{}-{timestamp}.json",
        std::process::id()
    ));
    if observer_output.exists() {
        return Err(format!(
            "refusing to overwrite an existing FULL_JAVA observer report: {}",
            observer_output.display()
        ));
    }
    let mut command = std::process::Command::new(&java);
    command.args(full_java_restart_jvm_arguments(
        &configuration.jvm_arguments,
        &observer_output,
        configuration.verify_phase8_restart,
        resolved_saved_world_directory.as_deref(),
    ));
    command
        .arg(format!(
            "-Duser.dir={}",
            configuration.working_directory.display()
        ))
        .stdin(std::process::Stdio::inherit());
    if let Some(temp_directory) = std::env::var_os("TMPDIR") {
        command.arg(format!(
            "-Djava.io.tmpdir={}",
            PathBuf::from(temp_directory).display()
        ));
    }
    let mut child = command
        .arg("-cp")
        .arg(&configuration.classpath)
        .arg(&configuration.main_class)
        .args(&configuration.program_arguments)
        .current_dir(&configuration.working_directory)
        .spawn()
        .map_err(|error| {
            format!(
                "could not start FULL_JAVA server with {}: {error}",
                java.display()
            )
        })?;
    println!(
        "RS_FABRIC_PHASE8_FULL_JAVA_PROCESS_STARTED pid={}",
        child.id()
    );
    let status = child
        .wait()
        .map_err(|error| format!("could not wait for FULL_JAVA server process: {error}"))?;
    if !status.success() && status.code() != Some(130) {
        verify_full_java_observer_report(&observer_output).map_err(|error| {
            format!(
                "FULL_JAVA exited unsuccessfully and its observer report failed validation; report retained at {}: {error}",
                observer_output.display()
            )
        })?;
        eprintln!(
            "RS_FABRIC_PHASE8_FULL_JAVA_PROCESS_EXIT code={:?} observer_report=validated",
            status.code()
        );
        return Err(format!(
            "FULL_JAVA server exited with status {status}; observer report retained at {}",
            observer_output.display()
        ));
    }
    verify_full_java_observer_report(&observer_output).map_err(|error| {
        format!(
            "FULL_JAVA observer report validation failed; report retained at {}: {error}",
            observer_output.display()
        )
    })?;
    std::fs::remove_file(&observer_output).map_err(|error| {
        format!(
            "could not remove validated FULL_JAVA observer report {}: {error}",
            observer_output.display()
        )
    })?;
    eprintln!(
        "RS_FABRIC_PHASE8_FULL_JAVA_PROCESS_EXIT code={:?} observer_report=validated",
        status.code()
    );
    Ok(())
}

fn verify_full_java_observer_report(path: &Path) -> Result<(), String> {
    let report = std::fs::read_to_string(path)
        .map_err(|error| format!("cannot read observer report: {error}"))?;
    validate_full_java_observer_report(&report)
}

fn validate_full_java_observer_report(report: &str) -> Result<(), String> {
    const PROBE_CLASS: &str = "net/minecraft/server/MinecraftServer";
    const PROBE_MARKER: &str = "rs-fabric-phase2-post-mixin-v1";
    let value: serde_json::Value =
        serde_json::from_str(report).map_err(|error| format!("invalid JSON: {error}"))?;
    let field = |name: &str| {
        value
            .get(name)
            .ok_or_else(|| format!("observer report is missing {name:?}"))
    };
    if field("schemaVersion")?.as_u64() != Some(1) {
        return Err("observer report schemaVersion must be 1".into());
    }
    if field("observer")?.as_str() != Some("java.lang.instrument.ClassFileTransformer") {
        return Err("observer report has the wrong observer".into());
    }
    if field("capturePoint")?.as_str() != Some("class-definition-input") {
        return Err("observer report has the wrong capturePoint".into());
    }
    if field("probeClass")?.as_str() != Some(PROBE_CLASS)
        || field("probeMarker")?.as_str() != Some(PROBE_MARKER)
        || field("probeMarkerObserved")?.as_bool() != Some(true)
    {
        return Err("observer report did not observe the configured MinecraftServer probe".into());
    }
    let captured_count = field("capturedClassCount")?.as_u64().ok_or_else(|| {
        "observer report capturedClassCount must be an unsigned integer".to_string()
    })?;
    let dropped_count = field("droppedClassCount")?.as_u64().ok_or_else(|| {
        "observer report droppedClassCount must be an unsigned integer".to_string()
    })?;
    if captured_count == 0 || dropped_count != 0 {
        return Err(format!(
            "observer report has unusable capture counts: captured={captured_count} dropped={dropped_count}"
        ));
    }
    let classes = field("classes")?
        .as_array()
        .ok_or_else(|| "observer report classes must be an array".to_string())?;
    if classes.len() as u64 != captured_count {
        return Err("observer report capturedClassCount does not match its classes array".into());
    }
    if !classes.iter().any(|entry| {
        entry
            .get("internalName")
            .and_then(serde_json::Value::as_str)
            == Some(PROBE_CLASS)
            && entry
                .get("probeMarkerPresent")
                .and_then(serde_json::Value::as_bool)
                == Some(true)
    }) {
        return Err("observer report has no marked MinecraftServer class entry".into());
    }
    Ok(())
}

fn full_java_restart_jvm_arguments(
    arguments: &[String],
    observer_output: &Path,
    verify_phase8_restart: bool,
    expected_world_directory: Option<&Path>,
) -> Vec<String> {
    let output_argument = format!("-Drsfabric.observer.output={}", observer_output.display());
    let mut result: Vec<String> = arguments
        .iter()
        .map(|argument| {
            if argument.starts_with("-Drsfabric.observer.output=") {
                output_argument.clone()
            } else {
                argument.clone()
            }
        })
        .collect();
    if verify_phase8_restart {
        result.push("-Drsfabric.phase8.verifyRestart=true".into());
    }
    if let Some(world_directory) = expected_world_directory {
        result.push(format!(
            "-Drsfabric.phase8.expectedWorldDirectory={}",
            world_directory.display()
        ));
    }
    result
}

fn validate_observer_launch_arguments(
    arguments: &[String],
    require_native_class_definition_gate: bool,
) -> Result<Option<PathBuf>, String> {
    let java_agents: Vec<_> = arguments
        .iter()
        .filter_map(|argument| argument.strip_prefix("-javaagent:"))
        .collect();
    if java_agents.len() != 1 {
        return Err(format!(
            "embedded Fabric requires exactly one -javaagent path to rs-fabric-frontend-agent.jar; found {} javaagent arguments",
            java_agents.len()
        ));
    }
    let observer_agent = PathBuf::from(
        java_agents[0]
            .split_once('=')
            .map_or(java_agents[0], |(path, _)| path),
    );
    if observer_agent.file_name() != Some(std::ffi::OsStr::new("rs-fabric-frontend-agent.jar")) {
        return Err(format!(
            "embedded Fabric javaagent must be rs-fabric-frontend-agent.jar, got {}",
            observer_agent.display()
        ));
    }
    if !observer_agent.is_file() {
        return Err(format!(
            "embedded Fabric observer agent is missing: {}",
            observer_agent.display()
        ));
    }

    let native_gate = observer_agent.with_file_name("librs-fabric-jvmti-agent.so");
    let native_gate = if require_native_class_definition_gate {
        if !native_gate.is_file() {
            return Err(format!(
                "embedded runtime guard requires the adjacent JDK 17 native class-definition gate: {}",
                native_gate.display()
            ));
        }
        Some(native_gate)
    } else {
        None
    };

    let output_paths: Vec<_> = arguments
        .iter()
        .filter_map(|argument| argument.strip_prefix("-Drsfabric.observer.output="))
        .collect();
    if output_paths.len() != 1 {
        return Err(format!(
            "embedded Fabric requires exactly one -Drsfabric.observer.output path; found {}",
            output_paths.len()
        ));
    }
    if output_paths[0].trim().is_empty() {
        return Err("embedded Fabric requires a non-empty -Drsfabric.observer.output path".into());
    }
    Ok(native_gate)
}

fn jvm_library_path(java_home: &Path) -> Result<std::path::PathBuf, String> {
    #[cfg(target_os = "windows")]
    let relative_path = Path::new("bin/server/jvm.dll");
    #[cfg(target_os = "macos")]
    let relative_path = Path::new("lib/server/libjvm.dylib");
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let relative_path = Path::new("lib/server/libjvm.so");

    let library_path = java_home.join(relative_path);
    if !library_path.is_file() {
        return Err(format!(
            "RS_FABRIC_JDK17_HOME does not contain a JVM library at {}",
            library_path.display()
        ));
    }
    library_path
        .canonicalize()
        .map_err(|error| format!("cannot resolve JVM library path: {error}"))
}

fn validate_fabric_game_directory(game_directory: &Path) -> Result<(), String> {
    let eula_path = game_directory.join("eula.txt");
    let eula = std::fs::read_to_string(&eula_path).map_err(|error| {
        format!(
            "Fabric game directory needs an accepted eula.txt at {}: {error}",
            eula_path.display()
        )
    })?;
    if !eula
        .lines()
        .any(|line| line.trim().eq_ignore_ascii_case("eula=true"))
    {
        return Err(format!(
            "Fabric game directory has not accepted the Minecraft EULA in {}",
            eula_path.display()
        ));
    }

    let properties_path = game_directory.join("server.properties");
    if !properties_path.is_file() {
        return Err(format!(
            "Fabric game directory needs server.properties at {}",
            properties_path.display()
        ));
    }
    let mod_path = game_directory.join("mods/rs-fabric-noop-mod.jar");
    if !mod_path.is_file() {
        return Err(format!(
            "Fabric game directory needs the no-op validation Mod at {}",
            mod_path.display()
        ));
    }
    Ok(())
}

fn validate_embedded_jdk17() -> Result<PathBuf, String> {
    let java_home = std::env::var_os("RS_FABRIC_JDK17_HOME")
        .map(PathBuf::from)
        .ok_or_else(|| {
            "embedded Fabric requires RS_FABRIC_JDK17_HOME to pin Java 17".to_string()
        })?;
    let release_path = java_home.join("release");
    let release = std::fs::read_to_string(&release_path).map_err(|error| {
        format!(
            "cannot verify the configured Java 17 release file {}: {error}",
            release_path.display()
        )
    })?;
    let version = release
        .lines()
        .find_map(|line| line.strip_prefix("JAVA_VERSION=\""))
        .and_then(|line| line.strip_suffix('"'))
        .ok_or_else(|| format!("{} has no JAVA_VERSION entry", release_path.display()))?;
    if !version.starts_with("17.") && version != "17" {
        return Err(format!(
            "embedded Fabric launch requires Java 17, configured JDK reports {version:?}"
        ));
    }
    jvm_library_path(&java_home)?;
    Ok(java_home)
}

fn create_java_vm(
    classpath: String,
    jvm_options: Vec<String>,
    require_configured_jdk: bool,
) -> Result<JavaVM, String> {
    // HotSpot recommends creating an embedded VM from a dedicated thread,
    // rather than using the native process's primordial thread.
    thread::Builder::new()
        .name("rs-fabric-jvm-bootstrap".into())
        .stack_size(8 * 1024 * 1024)
        .spawn(move || {
            let mut builder = InitArgsBuilder::new().version(JNIVersion::V1_8);
            builder = builder.option(format!("-Djava.class.path={classpath}"));
            if std::env::var("RS_FABRIC_JNI_CHECK").as_deref() == Ok("1") {
                builder = builder.option("-Xcheck:jni");
            }
            for option in jvm_options {
                builder = builder.option(option);
            }
            let arguments = builder
                .build()
                .map_err(|error| format!("invalid JVM startup arguments: {error}"))?;

            if let Some(java_home) = std::env::var_os("RS_FABRIC_JDK17_HOME").map(PathBuf::from) {
                let library_path = jvm_library_path(&java_home)?;
                JavaVM::with_libjvm(arguments, || Ok(library_path))
                    .map_err(|error| format!("cannot create JVM from configured JDK: {error}"))
            } else if require_configured_jdk {
                Err("embedded Fabric requires RS_FABRIC_JDK17_HOME to pin Java 17".to_string())
            } else {
                JavaVM::new(arguments).map_err(|error| format!("cannot create JVM: {error}"))
            }
        })
        .map_err(|error| format!("cannot create JVM bootstrap thread: {error}"))?
        .join()
        .map_err(|_| "JVM bootstrap thread panicked".to_string())?
}

fn require_native_callback_caller(
    environment: &mut jni::Env<'_>,
    bridge: &JClass<'_>,
    native_method: &str,
    wrapper_method: &str,
) -> jni::errors::Result<()> {
    let native_method = environment.new_string(native_method)?;
    let wrapper_method = environment.new_string(wrapper_method)?;
    environment.call_static_method(
        bridge,
        jni_str!("requireNativeCallbackCaller"),
        jni_sig!("(Ljava/lang/String;Ljava/lang/String;)V"),
        &[
            JValue::Object(&native_method),
            JValue::Object(&wrapper_method),
        ],
    )?;
    Ok(())
}

fn register_phase4_native_callbacks(java_vm: &JavaVM) -> Result<Global<JClass<'static>>, String> {
    with_attached_jni_scope(
        java_vm,
        "cannot register Fabric lifecycle callbacks with the JVM",
        |environment| {
            let bridge =
                environment.find_class(jni_str!("dev/rsfabric/bridge/Phase4NativeEventBridge"))?;
            // Safety: each Rust entry point has the exact name, argument list, and return
            // descriptor declared by Phase4NativeEventBridge.
            let methods = unsafe {
                [
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnServerStarted"),
                        jni_str!("(Ljava/lang/Object;)V"),
                        phase4_server_started as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnServerRunLoopEntered"),
                        jni_str!("()V"),
                        phase4_server_run_loop_entered as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnWorldSessionOpening"),
                        jni_str!("()V"),
                        phase4_world_session_opening as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnServerStopped"),
                        jni_str!("(Ljava/lang/Object;)V"),
                        phase4_server_stopped as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnTickListenerRegistered"),
                        jni_str!("()V"),
                        phase4_tick_listener_registered as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnLaunchFailure"),
                        jni_str!("(Ljava/lang/String;)V"),
                        phase4_launch_failed as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnWorldSaveFailure"),
                        jni_str!("(Ljava/lang/String;)V"),
                        phase4_world_save_failed as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnJavaOwnedTypeRegistered"),
                        jni_str!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"),
                        phase5_java_owned_type_registered as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeClassifyType"),
                        jni_str!("(Ljava/lang/String;Ljava/lang/String;)I"),
                        phase5_classify_type as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeOnJavaOwnedTypeInstance"),
                        jni_str!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)I"),
                        phase5_java_owned_type_instance as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeRequestJavaMaterialization"),
                        jni_str!("(Ljava/lang/Object;J)J"),
                        phase6_request_java_materialization as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeResolveJavaObject"),
                        jni_str!("(J)Ljava/lang/Object;"),
                        phase6_resolve_java_object as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeReleaseJavaObject"),
                        jni_str!("(JJ)V"),
                        phase6_release_java_object as *mut std::ffi::c_void,
                    ),
                    NativeMethod::from_raw_parts(
                        jni_str!("nativeValidatePhase7ContaminationCheckpoint"),
                        jni_str!("(I)V"),
                        phase7_validate_contamination_checkpoint as *mut std::ffi::c_void,
                    ),
                ]
            };
            unsafe { environment.register_native_methods(&bridge, &methods) }?;
            let observer = environment.find_class(jni_str!(
                "dev/rsfabric/frontend/observer/PostMixinObserverAgent"
            ))?;
            let observer_methods = unsafe {
                [NativeMethod::from_raw_parts(
                    jni_str!("nativeRuntimeAssumptionViolation"),
                    jni_str!("(Ljava/lang/String;Ljava/lang/String;)V"),
                    phase8_runtime_assumption_violation as *mut std::ffi::c_void,
                )]
            };
            unsafe { environment.register_native_methods(&observer, &observer_methods) }?;
            environment.new_global_ref(&bridge)
        },
    )
}

fn start_fabric_server(
    java_vm: &JavaVM,
    bridge_class: &Global<JClass<'static>>,
    main_class: &str,
    program_arguments: &[String],
) -> Result<(), String> {
    with_attached_jni_scope(
        java_vm,
        "cannot start embedded Fabric server",
        |environment| {
            let main_class = environment.new_string(main_class)?;
            let arguments = environment.new_object_array(
                program_arguments.len() as i32,
                jni_str!("java/lang/String"),
                JObject::null(),
            )?;
            for (index, argument) in program_arguments.iter().enumerate() {
                let argument = environment.new_string(argument)?;
                arguments.set_element(environment, index, &argument)?;
            }
            environment.call_static_method(
                bridge_class,
                jni_str!("startFabricServer"),
                jni_sig!("(Ljava/lang/String;[Ljava/lang/String;)V"),
                &[JValue::Object(&main_class), JValue::Object(&arguments)],
            )?;
            Ok(())
        },
    )
}

extern "system" fn phase4_server_run_loop_entered<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnServerRunLoopEntered",
                "serverRunLoopEntered",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                return Ok(());
            };
            if callbacks
                .server_run_loop_entered
                .swap(true, Ordering::AcqRel)
            {
                throw_phase4_callback_error(
                    environment,
                    &callbacks,
                    "Minecraft server run loop was entered more than once".into(),
                )?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_world_session_opening<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnWorldSessionOpening",
                "worldSessionOpening",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            if callbacks.world_session_opening.swap(true, Ordering::AcqRel) {
                throw_phase4_callback_error(
                    environment,
                    &callbacks,
                    "embedded Fabric entered more than one LevelStorage session".into(),
                )?;
            } else {
                println!("RS_FABRIC_PHASE8_WORLD_SESSION_OPENING_RECORDED");
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_server_started<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnServerStarted",
                "serverStarted",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity, world_directory)| {
                    callbacks.record_server(class_name, identity, world_directory)
                })
                .and_then(|()| {
                    if callbacks.server_started.swap(true, Ordering::AcqRel) {
                        Err("Fabric server-started lifecycle callback was repeated".into())
                    } else {
                        callbacks.server_stopped.store(false, Ordering::Release);
                        callbacks
                            .server_stop_requested
                            .store(false, Ordering::Release);
                        Ok(())
                    }
                });
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, &callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_server_stopped<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnServerStopped",
                "serverStopped",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity, world_directory)| {
                    callbacks.record_server(class_name, identity, world_directory)
                })
                .and_then(|()| {
                    if !callbacks.server_started.swap(false, Ordering::AcqRel) {
                        Err("Fabric server-stopped lifecycle callback had no matching start".into())
                    } else {
                        callbacks.server_stopped.store(true, Ordering::Release);
                        let mut handles = callbacks
                            .phase6_handles
                            .lock()
                            .map_err(|_| {
                                "Phase 6 Java object handle registry lock is poisoned".to_string()
                            })?;
                        let mut contamination = callbacks
                            .contamination
                            .lock()
                            .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
                        let close = handles.close(environment);
                        let cleared = contamination.clear_active_objects();
                        close?;
                        if callbacks.phase7_probe && cleared != 0 {
                            return Err(format!(
                                "Phase 7 server shutdown had to clear {cleared} unreleased contamination object(s)"
                            ));
                        }
                        Ok(())
                    }
                });
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, &callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_tick_listener_registered<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnTickListenerRegistered",
                "registerRustServerTickDispatcher",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            if callbacks
                .listener_interest
                .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
                .is_err()
            {
                throw_phase4_callback_error(
                    environment,
                    &callbacks,
                    "Fabric tick listener interest was registered more than once".into(),
                )?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_launch_failed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    message: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnLaunchFailure",
                "reportLaunchFailure",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                return Ok(());
            };
            match message.try_to_string(environment) {
                Ok(message) => callbacks.fail(format!("embedded Fabric launch failed: {message}")),
                Err(error) => {
                    callbacks.fail(format!("could not read Fabric launch failure: {error}"))
                }
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_world_save_failed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    message: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnWorldSaveFailure",
                "reportWorldSaveFailure",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            match message.try_to_string(environment) {
                Ok(message) => callbacks.record_world_save_failure(message),
                Err(error) => callbacks.record_world_save_failure(format!(
                    "could not read Minecraft world-save failure: {error}"
                )),
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_java_owned_type_registered<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
    runtime_class: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnJavaOwnedTypeRegistered",
                "onJavaOwnedTypeRegistered",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 5 Rust ownership registry is unavailable"),
                )?;
                return Ok(());
            };
            let declaration = (|| {
                let registry = jstring_to_rust(environment, &registry, "registry key")?;
                let id = jstring_to_rust(environment, &id, "type identifier")?;
                let runtime_class = jstring_to_rust(environment, &runtime_class, "runtime class")?;
                callbacks.register_java_owned_type(&registry, &id, &runtime_class)?;
                Ok::<(), String>(())
            })();
            if let Err(message) = declaration {
                throw_phase4_callback_error(environment, &callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_classify_type<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
) -> jint {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jint> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeClassifyType",
                "classifyType",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 5 Rust ownership registry is unavailable"),
                )?;
                return Ok(0);
            };
            let decision = (|| {
                let registry = jstring_to_rust(environment, &registry, "registry key")?;
                let id = jstring_to_rust(environment, &id, "type identifier")?;
                callbacks.classify_type(&registry, &id)
            })();
            match decision {
                Ok(OwnershipDecision::Unclassified) => Ok(0),
                Ok(OwnershipDecision::JavaOwned) => Ok(1),
                Err(message) => {
                    throw_phase4_callback_error(environment, &callbacks, message)?;
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_java_owned_type_instance<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
    instance: JObject<'local>,
) -> jint {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jint> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeOnJavaOwnedTypeInstance",
                "onJavaOwnedTypeInstance",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 5 Rust ownership registry is unavailable"),
                )?;
                return Ok(0);
            };
            let observation = (|| {
                if instance.is_null() {
                    return Err("Phase 5 received a null BlockEntity instance".to_string());
                }
                let registry = jstring_to_rust(environment, &registry, "registry key")?;
                let id = jstring_to_rust(environment, &id, "type identifier")?;
                let runtime_class = environment
                    .get_object_class(&instance)
                    .and_then(|class| {
                        environment.call_method(
                            &class,
                            jni_str!("getName"),
                            jni_sig!("()Ljava/lang/String;"),
                            &[],
                        )
                    })
                    .and_then(|value| value.l())
                    .map_err(|error| {
                        clear_pending_exception(environment);
                        format!("cannot read live BlockEntity runtime class: {error}")
                    })?;
                let runtime_class = JString::cast_local(environment, runtime_class)
                    .and_then(|value| value.try_to_string(environment))
                    .map_err(|error| {
                        format!("cannot convert BlockEntity runtime class: {error}")
                    })?;
                callbacks.observe_java_owned_instance(&registry, &id, &runtime_class)
            })();
            match observation {
                Ok(OwnershipDecision::JavaOwned) => Ok(1),
                Ok(OwnershipDecision::Unclassified) => {
                    let message =
                        "live BlockEntity type unexpectedly remained unclassified".to_string();
                    throw_phase4_callback_error(environment, &callbacks, message)?;
                    Ok(0)
                }
                Err(message) => {
                    throw_phase4_callback_error(environment, &callbacks, message)?;
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase6_request_java_materialization<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
    rust_object_id: jlong,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeRequestJavaMaterialization",
                "requestJavaMaterialization",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 6 Rust object registry is unavailable"),
                )?;
                return Ok(0);
            };
            let result = (|| -> Result<jlong, String> {
                if server.is_null() || rust_object_id <= 0 {
                    return Err(
                        "Phase 6 materialization needs a live server and positive Rust object id"
                            .into(),
                    );
                }
                let (server_class, server_identity, world_directory) =
                    lifecycle_server_details(environment, &bridge, &server)?;
                callbacks.record_server(server_class, server_identity, world_directory)?;
                if !callbacks.server_started.load(Ordering::Acquire)
                    || callbacks.server_stopped.load(Ordering::Acquire)
                {
                    return Err(
                        "Phase 6 materialization was requested outside the live server lifecycle"
                            .into(),
                    );
                }
                let object_id = rust_object_id as u64;
                let reservation = callbacks
                    .phase6_handles
                    .lock()
                    .map_err(|_| {
                        "Phase 6 Java object handle registry lock is poisoned".to_string()
                    })?
                    .reserve(object_id)?;
                if let Phase6MaterializationRequest::Existing(handle) = reservation {
                    return jlong::try_from(handle.raw()).map_err(|_| {
                        "Java object handle does not fit the JNI long range".to_string()
                    });
                }

                let mut materialized_instance = JObject::null();
                let materialization = (|| -> Result<ObjectHandle, String> {
                    let record = environment
                        .call_static_method(
                            &bridge,
                            jni_str!("materializeJavaObject"),
                            jni_sig!("(JLjava/lang/Object;)Ldev/rsfabric/bridge/Phase4NativeEventBridge$JavaObjectMaterialization;"),
                            &[JValue::Long(rust_object_id), JValue::Object(&server)],
                        )
                        .and_then(|value| value.l())
                        .map_err(|error| format!("Java object materializer failed: {error}"))?;
                    if record.is_null() {
                        return Err("Java object materializer returned null metadata".into());
                    }
                    materialized_instance = environment
                        .call_method(
                            &record,
                            jni_str!("instance"),
                            jni_sig!("()Ljava/lang/Object;"),
                            &[],
                        )
                        .and_then(|value| value.l())
                        .map_err(|error| format!("cannot read materialized Java instance: {error}"))?;
                    if materialized_instance.is_null() {
                        return Err("Java object materializer returned null".into());
                    }
                    let registry = java_object_string_method(environment, &record, "registryKey")?;
                    let type_id = java_object_string_method(environment, &record, "typeId")?;
                    let dimension = java_object_string_method(environment, &record, "dimensionKey")?;
                    let block_x = java_object_int_method(environment, &record, "blockX")?;
                    let block_z = java_object_int_method(environment, &record, "blockZ")?;
                    if registry != PHASE5_BLOCK_ENTITY_REGISTRY {
                        return Err(format!(
                            "materialized Java object used registry {registry:?}, expected {PHASE5_BLOCK_ENTITY_REGISTRY:?}"
                        ));
                    }
                    let runtime_class = java_object_runtime_class(environment, &materialized_instance)?;
                    if callbacks.observe_java_owned_instance(
                        &registry,
                        &type_id,
                        &runtime_class,
                    )? != OwnershipDecision::JavaOwned
                    {
                        return Err("materialized BlockEntity type is not Java-owned".into());
                    }
                    let global = environment.new_global_ref(&materialized_instance).map_err(|error| {
                        format!("cannot retain materialized Java object: {error}")
                    })?;
                    callbacks.complete_materialization(
                        environment,
                        object_id,
                        global,
                        &registry,
                        &type_id,
                        &dimension,
                        block_x,
                        block_z,
                    )
                })();
                match materialization {
                    Ok(handle) => jlong::try_from(handle.raw()).map_err(|_| {
                        "Java object handle does not fit the JNI long range".to_string()
                    }),
                    Err(error) => {
                        let mut error = error;
                        if !materialized_instance.is_null() {
                            clear_pending_exception(environment);
                            if let Err(rollback_error) = rollback_phase6_java_object(
                                environment,
                                &bridge,
                                &server,
                                rust_object_id,
                                &materialized_instance,
                            ) {
                                error = format!(
                                    "{error}; Java world rollback after materialization failure also failed: {rollback_error}"
                                );
                            }
                        }
                        if let Ok(mut handles) = callbacks.phase6_handles.lock() {
                            handles.cancel_reservation(object_id);
                        }
                        Err(error)
                    }
                }
            })();
            match result {
                Ok(handle) => Ok(handle),
                Err(message) => {
                    throw_phase6_operation_error(environment, message)?;
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase6_resolve_java_object<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    raw_handle: jlong,
) -> JObject<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JObject<'local>> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeResolveJavaObject",
                "resolveJavaObject",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 6 Rust object registry is unavailable"),
                )?;
                return Ok(JObject::null());
            };
            let result = callbacks
                .phase6_handles
                .lock()
                .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())
                .and_then(|mut handles| handles.resolve(environment, raw_handle as u64));
            match result {
                Ok(Some(object)) => Ok(object),
                Ok(None) => Ok(JObject::null()),
                Err(message) => {
                    throw_phase6_operation_error(environment, message)?;
                    Ok(JObject::null())
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase6_release_java_object<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    rust_object_id: jlong,
    raw_handle: jlong,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeReleaseJavaObject",
                "releaseJavaObject",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 6 Rust object registry is unavailable"),
                )?;
                return Ok(());
            };
            let result = if rust_object_id <= 0 {
                Err("Phase 6 release needs a positive Rust object id".to_string())
            } else {
                callbacks.release_materialized_object(
                    environment,
                    rust_object_id as u64,
                    raw_handle as u64,
                )
            };
            if let Err(message) = result {
                throw_phase6_operation_error(environment, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase7_validate_contamination_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    stage: jint,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &bridge,
                "nativeValidatePhase7ContaminationCheckpoint",
                "validatePhase7ContaminationCheckpoint",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 7 contamination map is unavailable"),
                )?;
                return Ok(());
            };
            if let Err(message) = callbacks.validate_phase7_checkpoint(stage) {
                throw_phase4_callback_error(environment, &callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase8_runtime_assumption_violation<'local>(
    mut unowned_env: EnvUnowned<'local>,
    observer: JClass<'local>,
    kind: JString<'local>,
    subject: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            require_native_callback_caller(
                environment,
                &observer,
                "nativeRuntimeAssumptionViolation",
                "runtimeAssumptionViolation",
            )?;
            let Some(callbacks) = phase4_callbacks() else {
                return Ok(());
            };
            let kind = match jstring_to_rust(environment, &kind, "runtime requirement kind") {
                Ok(kind) => kind,
                Err(error) => {
                    callbacks.record_runtime_requirement(
                        "observer-failure",
                        format!("could not decode observer event kind: {error}"),
                    );
                    return Ok(());
                }
            };
            let subject =
                match jstring_to_rust(environment, &subject, "runtime requirement subject") {
                    Ok(subject) => subject,
                    Err(error) => {
                        callbacks.record_runtime_requirement(
                            "observer-failure",
                            format!("could not decode observer event subject: {error}"),
                        );
                        return Ok(());
                    }
                };
            callbacks.record_runtime_requirement(&kind, subject);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn jstring_to_rust(
    environment: &mut jni::Env<'_>,
    value: &JString<'_>,
    description: &str,
) -> Result<String, String> {
    value
        .try_to_string(environment)
        .map_err(|error| format!("cannot read JNI string {description}: {error}"))
}

fn java_object_runtime_class(
    environment: &mut jni::Env<'_>,
    object: &JObject<'_>,
) -> Result<String, String> {
    let class_name = environment
        .get_object_class(object)
        .and_then(|class| {
            environment.call_method(
                &class,
                jni_str!("getName"),
                jni_sig!("()Ljava/lang/String;"),
                &[],
            )
        })
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read materialized Java object runtime class: {error}")
        })?;
    JString::cast_local(environment, class_name)
        .and_then(|value| value.try_to_string(environment))
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot convert materialized Java object runtime class: {error}")
        })
}

fn java_object_string_method(
    environment: &mut jni::Env<'_>,
    object: &JObject<'_>,
    method_name: &str,
) -> Result<String, String> {
    let value = environment
        .call_method(
            object,
            JNIString::new(method_name),
            jni_sig!("()Ljava/lang/String;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read materialized Java object {method_name}: {error}")
        })?;
    JString::cast_local(environment, value)
        .and_then(|value| value.try_to_string(environment))
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot convert materialized Java object {method_name}: {error}")
        })
}

fn java_object_int_method(
    environment: &mut jni::Env<'_>,
    object: &JObject<'_>,
    method_name: &str,
) -> Result<i32, String> {
    environment
        .call_method(object, JNIString::new(method_name), jni_sig!("()I"), &[])
        .and_then(|value| value.i())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read materialized Java object {method_name}: {error}")
        })
}

fn rollback_phase6_java_object(
    environment: &mut jni::Env<'_>,
    bridge: &JClass<'_>,
    server: &JObject<'_>,
    rust_object_id: jlong,
    instance: &JObject<'_>,
) -> Result<(), String> {
    environment
        .call_static_method(
            bridge,
            jni_str!("rollbackJavaMaterializedObject"),
            jni_sig!("(JLjava/lang/Object;Ljava/lang/Object;)V"),
            &[
                JValue::Long(rust_object_id),
                JValue::Object(server),
                JValue::Object(instance),
            ],
        )
        .map(|_| ())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot roll back failed Java materialization: {error}")
        })
}

fn lifecycle_server_details<'local>(
    environment: &mut jni::Env<'local>,
    bridge: &JClass<'local>,
    server: &JObject<'local>,
) -> Result<(String, i32, PathBuf), String> {
    let class_name = environment
        .call_static_method(
            bridge,
            jni_str!("minecraftServerRuntimeClass"),
            jni_sig!("(Ljava/lang/Object;)Ljava/lang/String;"),
            &[JValue::Object(server)],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot validate Fabric lifecycle server class: {error}")
        })?;
    let class_name = JString::cast_local(environment, class_name)
        .and_then(|value| value.try_to_string(environment))
        .map_err(|error| format!("cannot convert Fabric lifecycle server class name: {error}"))?;

    let identity = environment
        .call_static_method(
            jni_str!("java/lang/System"),
            jni_str!("identityHashCode"),
            jni_sig!("(Ljava/lang/Object;)I"),
            &[JValue::Object(server)],
        )
        .and_then(|value| value.i())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot identify Fabric lifecycle server object: {error}")
        })?;

    let world_path = environment
        .call_static_method(
            bridge,
            jni_str!("minecraftServerWorldPath"),
            jni_sig!("(Ljava/lang/Object;)Ljava/lang/String;"),
            &[JValue::Object(server)],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot resolve Fabric server world directory: {error}")
        })?;
    let world_path = JString::cast_local(environment, world_path)
        .and_then(|value| value.try_to_string(environment))
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot convert Fabric server world directory: {error}")
        })?;
    Ok((class_name, identity, PathBuf::from(world_path)))
}

fn clear_pending_exception(environment: &mut jni::Env<'_>) {
    if environment.exception_check() {
        environment.exception_describe();
        environment.exception_clear();
    }
}

fn throw_phase4_callback_error<'local>(
    environment: &mut jni::Env<'local>,
    callbacks: &Phase4CallbackState,
    message: String,
) -> jni::errors::Result<()> {
    callbacks.fail(message.clone());
    clear_pending_exception(environment);
    environment.throw_new(
        jni_str!("java/lang/IllegalStateException"),
        JNIString::new(message),
    )
}

fn throw_phase6_operation_error(
    environment: &mut jni::Env<'_>,
    message: String,
) -> jni::errors::Result<()> {
    clear_pending_exception(environment);
    environment.throw_new(
        jni_str!("java/lang/IllegalStateException"),
        JNIString::new(message),
    )
}

#[cfg(test)]
mod tests {
    use std::path::Path;
    use std::time::{SystemTime, UNIX_EPOCH};

    use super::{
        create_java_vm, full_java_restart_jvm_arguments, validate_full_java_observer_report,
        validate_observer_launch_arguments, verify_full_java_observer_report,
        with_attached_jni_scope,
    };

    #[test]
    fn scoped_jni_callback_clears_thrown_java_exception_before_detach() {
        use jni::{jni_sig, jni_str, objects::JValue};

        let java_vm = create_java_vm(String::new(), Vec::new(), false)
            .expect("a test JVM should start for the scoped JNI regression");
        std::thread::scope(|scope| {
            scope
                .spawn(|| {
                    let error = with_attached_jni_scope(
                        &java_vm,
                        "throwing Java callback",
                        |environment| {
                            let invalid_integer = environment.new_string("not-an-integer")?;
                            environment
                                .call_static_method(
                                    jni_str!("java/lang/Integer"),
                                    jni_str!("parseInt"),
                                    jni_sig!("(Ljava/lang/String;)I"),
                                    &[JValue::Object(&invalid_integer)],
                                )?
                                .i()?;
                            Ok(())
                        },
                    )
                    .expect_err("Integer.parseInt should throw for an invalid decimal string");
                    assert!(error.contains("throwing Java callback:"), "{error}");
                    assert!(!java_vm.is_thread_attached().unwrap());

                    let pending = with_attached_jni_scope(
                        &java_vm,
                        "check pending Java exception",
                        |environment| Ok(environment.exception_check()),
                    )
                    .unwrap();
                    assert!(
                        !pending,
                        "the throwing callback left a Java exception pending"
                    );
                    assert!(!java_vm.is_thread_attached().unwrap());
                })
                .join()
                .expect("the JNI regression worker should complete");
        });
        // Safety: the only test attachment was scoped and the worker has joined.
        unsafe { java_vm.destroy() }
            .expect("the test JVM should shut down after its worker detaches");
    }

    #[test]
    fn full_java_restart_uses_a_distinct_observer_report_path() {
        let arguments = vec![
            "-Dfile.encoding=UTF-8".to_string(),
            "-javaagent:/mods/rs-fabric-frontend-agent.jar".to_string(),
            "-Drsfabric.observer.output=/build/phase2-observations.json".to_string(),
        ];

        let restarted = full_java_restart_jvm_arguments(
            &arguments,
            Path::new("/persistent-tmp/rs-fabric-full-java-observations-42.json"),
            true,
            Some(Path::new("/worlds/active-world")),
        );

        assert_eq!(restarted[0], arguments[0]);
        assert_eq!(restarted[1], arguments[1]);
        assert_eq!(
            restarted[2],
            "-Drsfabric.observer.output=/persistent-tmp/rs-fabric-full-java-observations-42.json"
        );
        assert_eq!(restarted[3], "-Drsfabric.phase8.verifyRestart=true");
        assert_eq!(
            restarted[4],
            "-Drsfabric.phase8.expectedWorldDirectory=/worlds/active-world"
        );
    }

    #[test]
    fn full_java_observer_report_requires_the_post_mixin_probe_without_dropped_classes() {
        let report = r#"{
            "schemaVersion":1,
            "observer":"java.lang.instrument.ClassFileTransformer",
            "capturePoint":"class-definition-input",
            "probeClass":"net/minecraft/server/MinecraftServer",
            "probeMarker":"rs-fabric-phase2-post-mixin-v1",
            "probeMarkerObserved":true,
            "capturedClassCount":1,
            "droppedClassCount":0,
            "classes":[{"internalName":"net/minecraft/server/MinecraftServer","probeMarkerPresent":true}]
        }"#;
        assert!(validate_full_java_observer_report(report).is_ok());

        let invalid_reports = [
            "{truncated".to_string(),
            report.replace(
                "\"probeMarkerObserved\":true",
                "\"probeMarkerObserved\":false",
            ),
            report.replace("\"droppedClassCount\":0", "\"droppedClassCount\":1"),
            report.replace("\"capturedClassCount\":1", "\"capturedClassCount\":2"),
        ];
        for invalid in &invalid_reports {
            assert!(
                validate_full_java_observer_report(invalid).is_err(),
                "invalid child report must fail closed: {invalid}"
            );
        }
    }

    #[test]
    fn full_java_observer_report_missing_from_child_is_a_failure() {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let missing = std::env::temp_dir().join(format!(
            "rs-fabric-missing-child-report-{}-{nonce}.json",
            std::process::id()
        ));
        assert!(!missing.exists());
        assert!(verify_full_java_observer_report(&missing)
            .unwrap_err()
            .contains("cannot read observer report"));
    }

    #[test]
    fn embedded_launch_requires_only_the_present_frontend_agent_and_one_output_path() {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let agent_directory = std::env::temp_dir().join(format!(
            "rs-fabric-agent-test-{}-{nonce}",
            std::process::id()
        ));
        std::fs::create_dir_all(&agent_directory).unwrap();
        let agent = agent_directory.join("rs-fabric-frontend-agent.jar");
        std::fs::write(&agent, b"").unwrap();
        let valid = vec![
            format!("-javaagent:{}", agent.display()),
            "-Drsfabric.observer.output=/persistent/phase2-report.json".into(),
        ];
        assert_eq!(
            validate_observer_launch_arguments(&valid, false).unwrap(),
            None
        );
        assert!(validate_observer_launch_arguments(&valid, true).is_err());
        let native_gate = agent.with_file_name("librs-fabric-jvmti-agent.so");
        std::fs::write(&native_gate, b"").unwrap();
        assert_eq!(
            validate_observer_launch_arguments(&valid, true).unwrap(),
            Some(native_gate.clone())
        );

        let mut duplicate_agent = valid.clone();
        duplicate_agent.push("-javaagent:/mods/other-agent.jar".into());
        assert!(validate_observer_launch_arguments(&duplicate_agent, false).is_err());

        let mut duplicate_output = valid.clone();
        duplicate_output.push("-Drsfabric.observer.output=".into());
        assert!(validate_observer_launch_arguments(&duplicate_output, false).is_err());

        let missing_agent = agent.with_file_name(format!(
            "rs-fabric-missing-agent-{}-{nonce}.jar",
            std::process::id()
        ));
        let missing_arguments = vec![
            format!("-javaagent:{}", missing_agent.display()),
            "-Drsfabric.observer.output=/persistent/phase2-report.json".into(),
        ];
        assert!(validate_observer_launch_arguments(&missing_arguments, false).is_err());
        std::fs::remove_file(native_gate).unwrap();
        std::fs::remove_file(agent).unwrap();
        std::fs::remove_dir(agent_directory).unwrap();
    }
}
