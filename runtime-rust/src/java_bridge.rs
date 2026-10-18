use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock,
    },
    thread,
};

use crate::create_kinetics::{
    calculate_stress as calculate_create_kinetic_stress, MAX_STRESS_CONTRIBUTIONS,
};
use crate::object_handles::{HandleError, ObjectHandle, StableHandleTable};
use crate::{
    contamination::{
        JavaContaminationMap, JavaContaminationSnapshot, CREATE_BLOCK_ENTITY_MASK,
        JAVA_BLOCK_ENTITY_MASK,
    },
    runtime_guard::{RuntimeGuard, RuntimeRequirement, RuntimeRequirementKind},
    type_ownership::OwnershipDecision,
    world_authority::WorldAuthorityLease,
};
use jni::{
    errors::ThrowRuntimeExAndDefault,
    jni_sig, jni_str,
    objects::{Global, JClass, JFloatArray, JObject, JString, JValue, ReleaseMode},
    strings::JNIString,
    sys::{jfloat, jint, jlong},
    EnvUnowned, InitArgsBuilder, JNIVersion, JavaVM, NativeMethod,
};

const EXPECTED_FABRIC_SERVER_CLASS: &str =
    "net.minecraft.server.dedicated.MinecraftDedicatedServer";
const PHASE5_BLOCK_ENTITY_REGISTRY: &str = "minecraft:block_entity_type";
const PHASE5_BLOCK_ENTITY_TYPE: &str = "rsfabric:ownership_probe";
const PHASE6_SECOND_RUST_OBJECT_ID: u64 = 2;
const PHASE7_THIRD_RUST_OBJECT_ID: u64 = 3;

static PHASE4_CALLBACK_STATE: OnceLock<Arc<Phase4CallbackState>> = OnceLock::new();
static EMBEDDED_WORLD_AUTHORITY: OnceLock<WorldAuthorityLease> = OnceLock::new();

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

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Phase10ProbeStatus {
    pub checkpoints: u64,
    pub observed_additions: u64,
    pub observed_removals: u64,
    pub active_objects: usize,
    pub active_chunks: usize,
    pub active_handles: usize,
    pub handles_released_on_server_stop: usize,
    pub closed: bool,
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
    observed_handles: HashSet<ObjectHandle>,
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
            observed_handles: HashSet::new(),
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

    fn retain_observed_object(
        &mut self,
        object: Global<JObject<'static>>,
    ) -> Result<ObjectHandle, String> {
        if self.closed {
            return Err("cannot observe a Java object after the Fabric server has stopped".into());
        }
        let handle = self
            .handles
            .insert(object)
            .map_err(|error| format!("cannot allocate Java object handle: {error}"))?;
        if !self.observed_handles.insert(handle) {
            let _ = self.handles.remove(handle);
            return Err("Java object handle was already tracked as a live observation".into());
        }
        Ok(handle)
    }

    fn release_observed_object(&mut self, handle: ObjectHandle) -> Result<(), String> {
        if self.closed {
            return Err("cannot release a Java object after the Fabric server has stopped".into());
        }
        if !self.observed_handles.contains(&handle) {
            return Err(format!(
                "Java object handle {} is not an observed world object",
                handle.raw()
            ));
        }
        self.handles
            .get(handle)
            .map_err(|error| format!("cannot release observed Java object handle: {error}"))?;
        drop(
            self.handles
                .remove(handle)
                .map_err(|error| format!("cannot release observed Java object handle: {error}"))?,
        );
        self.observed_handles.remove(&handle);
        Ok(())
    }

    fn observed_handle_count(&self) -> usize {
        self.observed_handles.len()
    }

    fn release(&mut self, rust_object_id: u64, raw_handle: u64) -> Result<(), String> {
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
        drop(
            self.handles
                .remove(handle)
                .map_err(|error| format!("cannot release Java object handle: {error}"))?,
        );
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
        rust_object_id: u64,
        handle: ObjectHandle,
    ) -> Result<(), String> {
        self.validate_release(rust_object_id, handle)?;
        drop(
            self.handles
                .remove(handle)
                .map_err(|error| format!("cannot undo Java object handle commit: {error}"))?,
        );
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

    fn close(&mut self) -> Result<(), String> {
        if self.closed {
            return Err("Phase 6 Java object handles were closed more than once".into());
        }
        let materialization_in_progress = self.objects.values().any(|object| object.materializing);
        self.status.handles_released_on_server_stop = self.handles.len();
        drop(self.handles.drain());
        self.observed_handles.clear();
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
    server_stopped: AtomicBool,
    server_stop_requested: AtomicBool,
    listener_interest: AtomicU64,
    event_dispatches: AtomicU64,
    server_identity: Mutex<Option<i32>>,
    server_class: Mutex<Option<String>>,
    contamination: Mutex<JavaContaminationMap>,
    phase6_handles: Mutex<Phase6JavaObjectHandles>,
    phase7_probe: bool,
    phase10_probe: bool,
    phase8_world_state_probe: bool,
    phase7_checkpoints: AtomicU64,
    phase10_checkpoints: AtomicU64,
    phase10_observed_additions: AtomicU64,
    phase10_observed_removals: AtomicU64,
    phase10_handles_released_on_server_stop: AtomicUsize,
    runtime_guard: RuntimeGuard,
    failure: Mutex<Option<String>>,
}

impl Phase4CallbackState {
    fn new(phase7_probe: bool, phase10_probe: bool, phase8_world_state_probe: bool) -> Self {
        Self {
            server_started: AtomicBool::new(false),
            server_stopped: AtomicBool::new(false),
            server_stop_requested: AtomicBool::new(false),
            listener_interest: AtomicU64::new(0),
            event_dispatches: AtomicU64::new(0),
            server_identity: Mutex::new(None),
            server_class: Mutex::new(None),
            contamination: Mutex::new(JavaContaminationMap::default()),
            phase6_handles: Mutex::new(Phase6JavaObjectHandles::new(if phase7_probe {
                PHASE7_THIRD_RUST_OBJECT_ID
            } else {
                PHASE6_SECOND_RUST_OBJECT_ID
            })),
            phase7_probe,
            phase10_probe,
            phase8_world_state_probe,
            phase7_checkpoints: AtomicU64::new(0),
            phase10_checkpoints: AtomicU64::new(0),
            phase10_observed_additions: AtomicU64::new(0),
            phase10_observed_removals: AtomicU64::new(0),
            phase10_handles_released_on_server_stop: AtomicUsize::new(0),
            runtime_guard: RuntimeGuard::default(),
            failure: Mutex::new(None),
        }
    }

    fn record_server(&self, class_name: String, identity: i32) -> Result<(), String> {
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
        Ok(())
    }

    fn fail(&self, message: String) {
        if let Ok(mut failure) = self.failure.lock() {
            if failure.is_none() {
                *failure = Some(message);
            }
        }
    }

    fn failure(&self) -> Option<String> {
        self.failure.lock().ok().and_then(|failure| failure.clone())
    }

    fn invalidate_runtime_requirement(&self, kind: &str, subject: &str) -> bool {
        self.runtime_guard
            .invalidate(RuntimeRequirementKind::parse(kind), subject)
    }

    fn runtime_requirement(&self) -> Option<RuntimeRequirement> {
        self.runtime_guard.requirement()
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

    fn register_java_owned_type_with_mask(
        &self,
        registry: &str,
        id: &str,
        runtime_class: &str,
        mask: u32,
    ) -> Result<(), String> {
        self.contamination
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?
            .register_java_owned_type_with_mask(registry, id, runtime_class, mask)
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

    fn observe_java_block_entity(
        &self,
        environment: &mut jni::Env<'_>,
        instance: &JObject<'_>,
    ) -> Result<Option<ObjectHandle>, String> {
        if instance.is_null() {
            return Err("Java BlockEntity observation received a null instance".into());
        }
        if !self.phase10_probe || self.server_stopped.load(Ordering::Acquire) {
            return Err(
                "Java BlockEntity observation occurred outside the active Phase 10 lifecycle"
                    .into(),
            );
        }
        // Startup chunk deserialization can call WorldChunk.setBlockEntity before Fabric's
        // SERVER_STARTED callback. Those objects are not live observations yet; Phase 10
        // registers its exact type after the server capture and explicitly scans/reloads chunks.
        if !self.server_started.load(Ordering::Acquire) {
            return Ok(None);
        }

        let (registry, type_id, dimension, block_x, block_z) =
            java_block_entity_spatial_metadata(environment, instance)?;
        if registry != PHASE5_BLOCK_ENTITY_REGISTRY {
            return Err(format!(
                "observed Java object used registry {registry:?}, expected {PHASE5_BLOCK_ENTITY_REGISTRY:?}"
            ));
        }
        if self.classify_type(&registry, &type_id)? == OwnershipDecision::Unclassified {
            return Ok(None);
        }

        let runtime_class = java_object_runtime_class(environment, instance)?;
        if self.observe_java_owned_instance(&registry, &type_id, &runtime_class)?
            != OwnershipDecision::JavaOwned
        {
            return Ok(None);
        }
        let global = environment
            .new_global_ref(instance)
            .map_err(|error| format!("cannot retain observed Java BlockEntity: {error}"))?;

        let mut handles = self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?;
        let mut contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
        let handle = handles.retain_observed_object(global)?;
        if let Err(error) = contamination
            .record_java_object(handle, &registry, &type_id, &dimension, block_x, block_z)
        {
            let rollback = handles.release_observed_object(handle);
            return match rollback {
                Ok(()) => Err(error),
                Err(rollback_error) => Err(format!(
                    "cannot record observed Java BlockEntity: {error}; handle rollback failed: {rollback_error}"
                )),
            };
        }
        if self.phase10_probe {
            self.phase10_observed_additions
                .fetch_add(1, Ordering::AcqRel);
        }
        Ok(Some(handle))
    }

    fn release_observed_java_block_entity(&self, raw_handle: u64) -> Result<(), String> {
        let handle = ObjectHandle::from_raw(raw_handle)
            .map_err(|error| format!("cannot release invalid observed object handle: {error}"))?;
        let mut handles = self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?;
        let mut contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
        if !handles.observed_handles.contains(&handle) {
            return Err(format!(
                "Java object handle {} is not an observed world object",
                handle.raw()
            ));
        }
        if !contamination.contains_handle(handle) {
            return Err(format!(
                "observed Java object handle {} is missing its contamination record",
                handle.raw()
            ));
        }
        contamination.remove_java_object(handle)?;
        handles.release_observed_object(handle)?;
        if self.phase10_probe {
            self.phase10_observed_removals
                .fetch_add(1, Ordering::AcqRel);
        }
        Ok(())
    }

    fn validate_phase10_checkpoint(&self, stage: jint) -> Result<(), String> {
        if !self.phase10_probe {
            return Err("Phase 10 contamination checkpoint was requested outside Phase 10".into());
        }
        let snapshot = self.contamination_snapshot()?;
        let expected_objects = match stage {
            0 => 3,
            1 => 2,
            2 => 1,
            3 => 0,
            4 => 1,
            5 => 0,
            _ => return Err(format!("unknown Phase 10 contamination checkpoint {stage}")),
        };
        if snapshot.objects.len() != expected_objects || snapshot.chunks.len() != expected_objects {
            return Err(format!(
                "Phase 10 checkpoint {stage} expected {expected_objects} live Create objects in distinct chunks, received {} objects and {} chunks",
                snapshot.objects.len(),
                snapshot.chunks.len()
            ));
        }
        for object in &snapshot.objects {
            if object.type_key.registry() != PHASE5_BLOCK_ENTITY_REGISTRY
                || object.type_key.id() != "create:motor"
                || object.mask.bits() != (JAVA_BLOCK_ENTITY_MASK | CREATE_BLOCK_ENTITY_MASK)
                || object.chunk.dimension() != "minecraft:overworld"
            {
                return Err(format!(
                    "Phase 10 checkpoint {stage} contains an unexpected type, mask, or dimension: {object:?}"
                ));
            }
        }
        for chunk in &snapshot.chunks {
            if chunk.key.dimension() != "minecraft:overworld"
                || !chunk.mask.contains(JAVA_BLOCK_ENTITY_MASK)
                || !chunk.mask.contains(CREATE_BLOCK_ENTITY_MASK)
                || chunk.types.len() != 1
                || chunk.types[0].id() != "create:motor"
            {
                return Err(format!(
                    "Phase 10 checkpoint {stage} has an unexpected chunk contamination entry: {chunk:?}"
                ));
            }
        }
        if matches!(stage, 0 | 4)
            && snapshot
                .chunks
                .windows(2)
                .any(|chunks| chunks[0].key == chunks[1].key)
        {
            return Err("Phase 10 Create fixtures did not isolate contamination by chunk".into());
        }
        if self.classify_type(PHASE5_BLOCK_ENTITY_REGISTRY, "create:motor")?
            != OwnershipDecision::JavaOwned
            || self.classify_type(PHASE5_BLOCK_ENTITY_REGISTRY, "minecraft:furnace")?
                != OwnershipDecision::Unclassified
        {
            return Err(
                "Phase 10 exact Create type policy changed or captured a vanilla type".into(),
            );
        }
        let (expected_additions, expected_removals) = match stage {
            0 => (4, 1),
            1 => (4, 2),
            2 => (4, 3),
            3 => (4, 4),
            4 => (1, 0),
            5 => (1, 1),
            _ => unreachable!(),
        };
        let actual_additions = self.phase10_observed_additions.load(Ordering::Acquire);
        if actual_additions != expected_additions {
            return Err(format!(
                "Phase 10 checkpoint {stage} expected {expected_additions} object additions, observed {actual_additions}"
            ));
        }
        let actual_removals = self.phase10_observed_removals.load(Ordering::Acquire);
        if actual_removals != expected_removals {
            return Err(format!(
                "Phase 10 checkpoint {stage} expected {expected_removals} object removals, observed {actual_removals}"
            ));
        }
        self.phase10_checkpoints.fetch_add(1, Ordering::AcqRel);
        Ok(())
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

    fn phase10_probe_status(&self) -> Result<Phase10ProbeStatus, String> {
        let handles = self
            .phase6_handles
            .lock()
            .map_err(|_| "Phase 6 Java object handle registry lock is poisoned".to_string())?;
        let contamination = self
            .contamination
            .lock()
            .map_err(|_| "Java contamination map lock is poisoned".to_string())?;
        Ok(Phase10ProbeStatus {
            checkpoints: self.phase10_checkpoints.load(Ordering::Acquire),
            observed_additions: self.phase10_observed_additions.load(Ordering::Acquire),
            observed_removals: self.phase10_observed_removals.load(Ordering::Acquire),
            active_objects: contamination.active_object_count(),
            active_chunks: contamination.active_chunk_count(),
            active_handles: handles.observed_handle_count(),
            handles_released_on_server_stop: self
                .phase10_handles_released_on_server_stop
                .load(Ordering::Acquire),
            closed: handles.closed,
        })
    }

    fn complete_materialization(
        &self,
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
                handles.discard_failed_commit(rust_object_id, handle)?;
                return Err(error);
            }
            Ok(handle)
        } else {
            handles.complete_materialization(rust_object_id, object)
        }
    }

    fn release_materialized_object(
        &self,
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
            return handles.release(rust_object_id, raw_handle);
        }
        handles.release(rust_object_id, raw_handle)
    }
}

/// Persistent handle for the optional JVM island used by the runtime.
#[derive(bevy_ecs::prelude::Resource)]
pub struct JavaCallbackRuntime {
    java_vm: JavaVM,
    phase4_callbacks: Option<Arc<Phase4CallbackState>>,
    bridge_class: Option<Global<JClass<'static>>>,
    embedded_fabric: bool,
    // This is the Rust caller thread that owns outbound JNI, not the JVM's launcher thread.
    jni_owner_thread: thread::ThreadId,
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
            java_vm,
            phase4_callbacks: None,
            bridge_class: None,
            embedded_fabric: false,
            jni_owner_thread: thread::current().id(),
        })
    }

    pub fn start_embedded_fabric(
        config_path: &Path,
        game_directory: Option<&Path>,
        tick_probe: bool,
        phase5_probe: bool,
        phase6_probe: bool,
        phase7_probe: bool,
        phase10_probe: bool,
        phase8_world_state_probe: bool,
        phase8_runtime_requirement_probe: bool,
    ) -> Result<Self, String> {
        if phase6_probe && phase7_probe {
            return Err("Phase 6 and Phase 7 probes are mutually exclusive".into());
        }
        if phase8_world_state_probe && !tick_probe {
            return Err("Phase 8 world-state probe requires guarded Fabric tick dispatch".into());
        }
        if phase8_runtime_requirement_probe && !tick_probe {
            return Err(
                "Phase 8 runtime-requirement probe requires guarded Fabric tick dispatch".into(),
            );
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

        let mut program_arguments = config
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
        reject_world_directory_overrides(&program_arguments)?;

        let mut jvm_options = config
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
        if phase10_probe {
            jvm_options.push("-Drsfabric.phase10.contamination=true".into());
            jvm_options.push("-Drsfabric.phase10.startupTypes=create:motor".into());
        }
        if phase8_world_state_probe {
            jvm_options.push("-Drsfabric.phase8.worldStateProbe=true".into());
        }
        if phase8_runtime_requirement_probe {
            jvm_options.push("-Drsfabric.observer.runtimeGuard=true".into());
            jvm_options.push("-Drsfabric.phase8.sourceRequirementProbe=true".into());
        }
        jvm_options.push("-Drsfabric.phase4.embeddedHost=true".into());

        validate_embedded_jdk17()?;
        let java_vm = create_java_vm(classpath, jvm_options, true)?;
        let bridge_class = register_phase4_native_callbacks(&java_vm)?;
        let (world_name, _) =
            resolve_embedded_fabric_world(&java_vm, &bridge_class, &game_directory)?;
        let prepared_world =
            crate::world_authority::prepare_world_root(&game_directory, &world_name)?;
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
        world_authority.verify_visible_path()?;
        let universe = game_directory.to_str().ok_or_else(|| {
            format!(
                "Fabric game directory is not valid UTF-8 and cannot be passed to Java: {}",
                game_directory.display()
            )
        })?;
        program_arguments.extend([
            format!("--universe={universe}"),
            format!("--world={world_name}"),
        ]);
        let callbacks = Arc::new(Phase4CallbackState::new(
            phase7_probe,
            phase10_probe,
            phase8_world_state_probe,
        ));
        PHASE4_CALLBACK_STATE
            .set(callbacks.clone())
            .map_err(|_| "Phase 4 JNI callback state was already initialized".to_string())?;
        retain_world_authority_until_process_exit(&EMBEDDED_WORLD_AUTHORITY, world_authority)?;
        start_fabric_server(&java_vm, &bridge_class, main_class, &program_arguments)?;

        Ok(Self {
            java_vm,
            phase4_callbacks: Some(callbacks),
            bridge_class: Some(bridge_class),
            embedded_fabric: true,
            jni_owner_thread: thread::current().id(),
        })
    }

    /// Makes the single coarse Java call required by the Phase 3 proof.
    pub fn invoke_once(&self, payload: &str) -> Result<String, String> {
        self.require_jni_owner_thread("invoke the Java callback")?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<String> {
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
            .map_err(|error| format!("JVM callback failed: {error}"))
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

    pub fn phase8_runtime_requirement(&self) -> Option<RuntimeRequirement> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.runtime_requirement())
    }

    pub fn phase4_failure(&self) -> Option<String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.failure())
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

    pub fn phase10_probe_status(&self) -> Result<Phase10ProbeStatus, String> {
        self.phase4_callbacks
            .as_ref()
            .ok_or_else(|| {
                "Phase 10 probe is unavailable without the embedded Fabric runtime".to_string()
            })?
            .phase10_probe_status()
    }

    pub fn is_fabric_server(&self) -> bool {
        self.embedded_fabric
    }

    pub fn request_fabric_server_stop(&self) -> Result<(), String> {
        self.require_jni_owner_thread("stop the embedded Fabric server")?;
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
        let result = self
            .java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<()> {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("requestStop"),
                    jni_sig!("()V"),
                    &[],
                )?;
                Ok(())
            })
            .map_err(|error| format!("cannot stop embedded Fabric server: {error}"));
        if result.is_err() {
            callbacks
                .server_stop_requested
                .store(false, Ordering::Release);
        }
        result
    }

    pub fn dispatch_phase4_fabric_tick(&self, sequence: u64) -> Result<Option<u64>, String> {
        self.require_jni_owner_thread("dispatch a Fabric tick")?;
        let callbacks = self.phase4_callbacks.as_ref().ok_or_else(|| {
            "Rust-originated Fabric tick needs the embedded Fabric runtime".to_string()
        })?;
        if !callbacks.runtime_guard.is_safe() {
            return Ok(None);
        }
        if callbacks.listener_interest.load(Ordering::Acquire) == 0 {
            return Err("Rust attempted a Fabric tick dispatch without listener interest".into());
        }
        if !callbacks.server_started.load(Ordering::Acquire)
            || callbacks.server_stopped.load(Ordering::Acquire)
            || callbacks.server_stop_requested.load(Ordering::Acquire)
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
        let observed = self
            .java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<u64> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("dispatchRustServerTick"),
                        jni_sig!("(J)J"),
                        &[JValue::Long(sequence as jlong)],
                    )?
                    .j()
                    .map(|value| value as u64)
            })
            .map_err(|error| format!("Rust-originated Fabric tick dispatch failed: {error}"))?;
        if observed == 0 {
            return Ok(None);
        }
        if observed != sequence {
            return Err(format!(
                "Fabric returned Rust event sequence {observed}, expected {sequence}"
            ));
        }
        callbacks
            .event_dispatches
            .store(sequence, Ordering::Release);
        if callbacks.phase8_world_state_probe && sequence == 40 {
            println!(
                "RS_FABRIC_PHASE8_WORLD_STATE_CONFIRMED value={observed} source=overworld-persistent-state rust_sequence={sequence}"
            );
        }
        Ok(Some(observed))
    }

    fn require_bridge_class(&self) -> Result<&Global<JClass<'static>>, String> {
        self.bridge_class
            .as_ref()
            .ok_or_else(|| "this JVM runtime has no embedded Fabric bridge class".to_string())
    }

    fn require_jni_owner_thread(&self, operation: &str) -> Result<(), String> {
        ensure_jni_owner_thread(self.jni_owner_thread, thread::current().id(), operation)
    }
}

fn ensure_jni_owner_thread(
    owner_thread: thread::ThreadId,
    current_thread: thread::ThreadId,
    operation: &str,
) -> Result<(), String> {
    if current_thread == owner_thread {
        Ok(())
    } else {
        Err(format!(
            "cannot {operation} from Rust thread {current_thread:?}; the JavaVM is owned by {owner_thread:?}"
        ))
    }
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

fn register_phase4_native_callbacks(java_vm: &JavaVM) -> Result<Global<JClass<'static>>, String> {
    java_vm
        .attach_current_thread(
            |environment| -> jni::errors::Result<Global<JClass<'static>>> {
                let bridge = environment
                    .find_class(jni_str!("dev/rsfabric/bridge/Phase4NativeEventBridge"))?;
                // Safety: each Rust entry point has the exact name, argument list, and return
                // descriptor declared by Phase4NativeEventBridge.
                let methods = unsafe {
                    [
                        NativeMethod::from_raw_parts(
                            jni_str!("onServerStarted"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_server_started as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onServerStopped"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_server_stopped as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onTickListenerRegistered"),
                            jni_str!("()V"),
                            phase4_tick_listener_registered as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onLaunchFailure"),
                            jni_str!("(Ljava/lang/String;)V"),
                            phase4_launch_failed as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onRuntimeRequirement"),
                            jni_str!("(Ljava/lang/String;Ljava/lang/String;)V"),
                            phase8_runtime_requirement as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onJavaOwnedTypeRegistered"),
                            jni_str!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"),
                            phase5_java_owned_type_registered as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onJavaOwnedTypeRegisteredWithMask"),
                            jni_str!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V"),
                            phase10_java_owned_type_registered as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("classifyType"),
                            jni_str!("(Ljava/lang/String;Ljava/lang/String;)I"),
                            phase5_classify_type as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onJavaOwnedTypeInstance"),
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
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeObserveJavaBlockEntity"),
                            jni_str!("(Ljava/lang/Object;)J"),
                            phase10_observe_java_block_entity as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeReleaseObservedJavaBlockEntity"),
                            jni_str!("(J)V"),
                            phase10_release_observed_java_block_entity as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeComputeCreateKineticStress"),
                            jni_str!("([FF)F"),
                            phase11_compute_create_kinetic_stress as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeValidatePhase10ContaminationCheckpoint"),
                            jni_str!("(I)V"),
                            phase10_validate_contamination_checkpoint as *mut std::ffi::c_void,
                        ),
                    ]
                };
                unsafe { environment.register_native_methods(&bridge, &methods) }
                    .map(|()| environment.new_global_ref(&bridge))?
            },
        )
        .map_err(|error| {
            format!("cannot register Fabric lifecycle callbacks with the JVM: {error}")
        })
}

fn resolve_embedded_fabric_world(
    java_vm: &JavaVM,
    bridge_class: &Global<JClass<'static>>,
    game_directory: &Path,
) -> Result<(String, PathBuf), String> {
    let game_directory_argument = game_directory.to_str().ok_or_else(|| {
        format!(
            "Fabric game directory is not valid UTF-8 and cannot be passed to Java: {}",
            game_directory.display()
        )
    })?;
    let world_name = java_vm
        .attach_current_thread(|environment| -> jni::errors::Result<String> {
            let game_directory = environment.new_string(game_directory_argument)?;
            let value = environment.call_static_method(
                bridge_class,
                jni_str!("resolveWorldName"),
                jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                &[JValue::Object(&game_directory)],
            )?;
            JString::cast_local(environment, value.l()?)?.try_to_string(environment)
        })
        .map_err(|error| format!("cannot resolve embedded Fabric world name: {error}"))?;

    let world_root =
        crate::world_authority::world_directory_for_level_name(game_directory, &world_name)?;
    Ok((world_name, world_root))
}

fn reject_world_directory_overrides(program_arguments: &[String]) -> Result<(), String> {
    for argument in program_arguments {
        let option_name = argument
            .split_once('=')
            .map(|(option, _)| option)
            .unwrap_or(argument.as_str());
        if matches!(option_name, "--world" | "--universe" | "--level-name") {
            return Err(format!(
                "embedded Fabric launch does not accept {option_name}; the world authority is pinned from server.properties level-name"
            ));
        }
    }
    Ok(())
}

fn retain_world_authority_until_process_exit(
    process_authority: &'static OnceLock<WorldAuthorityLease>,
    lease: WorldAuthorityLease,
) -> Result<(), String> {
    process_authority.set(lease).map_err(|_| {
        "embedded Fabric world authority was already installed in this process".to_string()
    })
}

fn start_fabric_server(
    java_vm: &JavaVM,
    bridge_class: &Global<JClass<'static>>,
    main_class: &str,
    program_arguments: &[String],
) -> Result<(), String> {
    java_vm
        .attach_current_thread(|environment| -> jni::errors::Result<()> {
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
        })
        .map_err(|error| format!("cannot start embedded Fabric server: {error}"))
}

extern "system" fn phase4_server_started<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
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
                throw_phase4_callback_error(environment, callbacks, message)?;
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
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 4 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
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
                        callbacks
                            .phase10_handles_released_on_server_stop
                            .store(handles.observed_handle_count(), Ordering::Release);
                        let close = handles.close();
                        let cleared = contamination.clear_active_objects();
                        close?;
                        if callbacks.phase7_probe && cleared != 0 {
                            return Err(format!(
                                "Phase 7 server shutdown had to clear {cleared} unreleased contamination object(s)"
                            ));
                        }
                        if callbacks.phase10_probe && cleared != 0 {
                            return Err(format!(
                                "Phase 10 server shutdown had to clear {cleared} unreleased contamination object(s)"
                            ));
                        }
                        Ok(())
                    }
                });
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_tick_listener_registered<'local>(mut unowned_env: EnvUnowned<'local>) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
                    callbacks,
                    "Fabric tick listener interest was registered more than once".into(),
                )?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_launch_failed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    message: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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

extern "system" fn phase8_runtime_requirement<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    kind: JString<'local>,
    subject: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 8 runtime guard state is unavailable"),
                )?;
                return Ok(());
            };
            let requirement = (|| {
                let kind = jstring_to_rust(environment, &kind, "runtime requirement kind")?;
                let subject =
                    jstring_to_rust(environment, &subject, "runtime requirement subject")?;
                Ok::<_, String>((kind, subject))
            })();
            match requirement {
                Ok((kind, subject)) => {
                    callbacks.invalidate_runtime_requirement(&kind, &subject);
                }
                Err(error) => {
                    callbacks.invalidate_runtime_requirement(
                        RuntimeRequirementKind::ObserverFailure.as_str(),
                        &format!("runtime requirement JNI conversion failed: {error}"),
                    );
                }
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_java_owned_type_registered<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
    runtime_class: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase10_java_owned_type_registered<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
    runtime_class: JString<'local>,
    mask: jint,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 10 Java type ownership registry is unavailable"),
                )?;
                return Ok(());
            };
            let declaration = (|| {
                if mask <= 0 {
                    return Err("Java contamination domain mask must be positive".to_string());
                }
                let registry = jstring_to_rust(environment, &registry, "registry key")?;
                let id = jstring_to_rust(environment, &id, "type identifier")?;
                let runtime_class = jstring_to_rust(environment, &runtime_class, "runtime class")?;
                callbacks.register_java_owned_type_with_mask(
                    &registry,
                    &id,
                    &runtime_class,
                    mask as u32,
                )
            })();
            if let Err(message) = declaration {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_classify_type<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
) -> jint {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jint> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
                    throw_phase4_callback_error(environment, callbacks, message)?;
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase5_java_owned_type_instance<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    registry: JString<'local>,
    id: JString<'local>,
    instance: JObject<'local>,
) -> jint {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jint> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
                    throw_phase4_callback_error(environment, callbacks, message)?;
                    Ok(0)
                }
                Err(message) => {
                    throw_phase4_callback_error(environment, callbacks, message)?;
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
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
                let (server_class, server_identity) =
                    lifecycle_server_details(environment, &bridge, &server)?;
                callbacks.record_server(server_class, server_identity)?;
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
    _bridge: JClass<'local>,
    raw_handle: jlong,
) -> JObject<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JObject<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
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
    _bridge: JClass<'local>,
    rust_object_id: jlong,
    raw_handle: jlong,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 6 Rust object registry is unavailable"),
                )?;
                return Ok(());
            };
            let result = if rust_object_id <= 0 {
                Err("Phase 6 release needs a positive Rust object id".to_string())
            } else {
                callbacks.release_materialized_object(rust_object_id as u64, raw_handle as u64)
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
    _bridge: JClass<'local>,
    stage: jint,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 7 contamination map is unavailable"),
                )?;
                return Ok(());
            };
            if let Err(message) = callbacks.validate_phase7_checkpoint(stage) {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase10_observe_java_block_entity<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    instance: JObject<'local>,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 10 Java contamination map is unavailable"),
                )?;
                return Ok(0);
            };
            match callbacks.observe_java_block_entity(environment, &instance) {
                Ok(Some(handle)) => Ok(handle.raw() as jlong),
                Ok(None) => Ok(0),
                Err(message) => {
                    throw_phase4_callback_error(environment, callbacks, message)?;
                    Ok(0)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase10_release_observed_java_block_entity<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    raw_handle: jlong,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 10 Java contamination map is unavailable"),
                )?;
                return Ok(());
            };
            let result = if raw_handle <= 0 {
                Err("observed Java object release needs a positive handle".to_string())
            } else {
                callbacks.release_observed_java_block_entity(raw_handle as u64)
            };
            if let Err(message) = result {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase10_validate_contamination_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    stage: jint,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 10 Java contamination map is unavailable"),
                )?;
                return Ok(());
            };
            if let Err(message) = callbacks.validate_phase10_checkpoint(stage) {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase11_compute_create_kinetic_stress<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    contributions: JFloatArray<'local>,
    unloaded_stress: jfloat,
) -> jfloat {
    // Keep this callback free of timing counters: the Phase 11 probe measures end-to-end latency.
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jfloat> {
            let length = contributions.len(environment)? as usize;
            if length % 2 != 0 || length / 2 > MAX_STRESS_CONTRIBUTIONS {
                environment.throw_new(
                    jni_str!("java/lang/IllegalArgumentException"),
                    JNIString::new(
                        "Create stress input must contain a bounded number of impact/speed pairs",
                    ),
                )?;
                return Ok(0.0);
            }

            let calculation = {
                // Use the regular array guard so the JVM does not have to suspend GC for a
                // numeric reduction; the snapshot is bounded and read-only.
                let values =
                    unsafe { contributions.get_elements(environment, ReleaseMode::NoCopyBack)? };
                calculate_create_kinetic_stress(&values, unloaded_stress)
            };
            match calculation {
                Ok(result) => Ok(result),
                Err(message) => {
                    environment.throw_new(
                        jni_str!("java/lang/IllegalArgumentException"),
                        JNIString::new(message),
                    )?;
                    Ok(0.0)
                }
            }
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
        .map_err(|error| format!("cannot read JNI string for {description}: {error}"))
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

fn java_block_entity_spatial_metadata(
    environment: &mut jni::Env<'_>,
    instance: &JObject<'_>,
) -> Result<(String, String, String, i32, i32), String> {
    let block_entity_type = environment
        .call_method(
            instance,
            jni_str!("getType"),
            jni_sig!("()Lnet/minecraft/block/entity/BlockEntityType;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read observed BlockEntity registry type: {error}")
        })?;
    if block_entity_type.is_null() {
        return Err("observed Java BlockEntity has a null registry type".into());
    }
    let block_entity_type_class =
        environment
            .get_object_class(&block_entity_type)
            .map_err(|error| {
                clear_pending_exception(environment);
                format!("cannot resolve observed BlockEntity type class: {error}")
            })?;
    let identifier = environment
        .call_static_method(
            &block_entity_type_class,
            jni_str!("getId"),
            jni_sig!(
                "(Lnet/minecraft/block/entity/BlockEntityType;)Lnet/minecraft/util/Identifier;"
            ),
            &[JValue::Object(&block_entity_type)],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot resolve observed BlockEntity registry identifier: {error}")
        })?;
    if identifier.is_null() {
        return Err("observed Java BlockEntity type is not registered".into());
    }
    let type_id = java_object_string_method(environment, &identifier, "toString")?;

    let position = environment
        .call_method(
            instance,
            jni_str!("getPos"),
            jni_sig!("()Lnet/minecraft/util/math/BlockPos;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read observed BlockEntity position: {error}")
        })?;
    if position.is_null() {
        return Err("observed Java BlockEntity has a null block position".into());
    }
    let block_x = java_object_int_method(environment, &position, "getX")?;
    let block_z = java_object_int_method(environment, &position, "getZ")?;

    let world = environment
        .call_method(
            instance,
            jni_str!("getWorld"),
            jni_sig!("()Lnet/minecraft/world/World;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read observed BlockEntity world: {error}")
        })?;
    if world.is_null() {
        return Err("observed Java BlockEntity is not attached to a world".into());
    }
    let dimension_key = environment
        .call_method(
            &world,
            jni_str!("getRegistryKey"),
            jni_sig!("()Lnet/minecraft/registry/RegistryKey;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read observed BlockEntity dimension key: {error}")
        })?;
    let dimension_identifier = environment
        .call_method(
            &dimension_key,
            jni_str!("getValue"),
            jni_sig!("()Lnet/minecraft/util/Identifier;"),
            &[],
        )
        .and_then(|value| value.l())
        .map_err(|error| {
            clear_pending_exception(environment);
            format!("cannot read observed BlockEntity dimension identifier: {error}")
        })?;
    let dimension = java_object_string_method(environment, &dimension_identifier, "toString")?;
    Ok((
        PHASE5_BLOCK_ENTITY_REGISTRY.to_string(),
        type_id,
        dimension,
        block_x,
        block_z,
    ))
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
) -> Result<(String, i32), String> {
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
    Ok((class_name, identity))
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
mod world_directory_tests {
    use std::{path::Path, process::Command, sync::OnceLock};

    use crate::world_authority::{world_directory_for_level_name, WorldAuthorityLease};
    use uuid::Uuid;

    use super::{reject_world_directory_overrides, retain_world_authority_until_process_exit};

    static TEST_PROCESS_WORLD_AUTHORITY: OnceLock<WorldAuthorityLease> = OnceLock::new();

    const WORLD_AUTHORITY_PROBE_ENV: &str = "RS_FABRIC_WORLD_AUTHORITY_PROBE_ROOT";

    #[test]
    fn world_authority_process_probe() {
        let Some(root) = std::env::var_os(WORLD_AUTHORITY_PROBE_ENV) else {
            return;
        };
        let error = WorldAuthorityLease::acquire(Path::new(&root))
            .err()
            .expect("parent process should retain the authority lease");
        assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}");
        println!("RS_FABRIC_WORLD_AUTHORITY_PROBE_BUSY");
    }

    #[test]
    fn process_lease_survives_the_startup_owner_scope_and_blocks_another_process() {
        let root = std::env::temp_dir().join(format!(
            "rs-fabric-world-authority-process-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        std::fs::create_dir(&root).unwrap();
        {
            let lease = WorldAuthorityLease::acquire(&root).unwrap();
            retain_world_authority_until_process_exit(&TEST_PROCESS_WORLD_AUTHORITY, lease)
                .unwrap();
        }

        let output = Command::new(std::env::current_exe().unwrap())
            .arg("--exact")
            .arg("java_bridge::world_directory_tests::world_authority_process_probe")
            .arg("--nocapture")
            .env(WORLD_AUTHORITY_PROBE_ENV, &root)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "child probe failed: {}{}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            String::from_utf8_lossy(&output.stdout)
                .contains("RS_FABRIC_WORLD_AUTHORITY_PROBE_BUSY"),
            "child probe did not observe the process-owned lease: {}",
            String::from_utf8_lossy(&output.stdout)
        );
        // The lease is intentionally retained in a process-lifetime OnceLock,
        // so the world directory remains locked until this test process exits.
        assert!(root.join(".rs-fabric-world-identity.json").is_file());
        #[cfg(target_os = "linux")]
        assert!(!root.join(".rs-fabric-authority.lock").exists());
        #[cfg(not(target_os = "linux"))]
        assert!(root.join(".rs-fabric-authority.lock").is_file());
    }

    #[test]
    fn effective_relative_level_name_selects_the_world_root() {
        let game_directory = Path::new("/srv/rs-fabric");

        assert_eq!(
            world_directory_for_level_name(game_directory, "phase8-custom-world").unwrap(),
            game_directory.join("phase8-custom-world")
        );
        assert_eq!(
            world_directory_for_level_name(game_directory, "world").unwrap(),
            game_directory.join("world")
        );
    }

    #[test]
    fn empty_absolute_and_traversing_level_names_are_rejected() {
        let game_directory = Path::new("/srv/rs-fabric");
        for level_name in [
            "",
            "/srv/other-world",
            ".",
            "../other-world",
            "world/../other",
        ] {
            assert!(
                world_directory_for_level_name(game_directory, level_name).is_err(),
                "level-name {level_name:?} must not escape or alias the game directory"
            );
        }
    }

    #[test]
    fn command_line_world_root_overrides_are_rejected() {
        for argument in ["--world", "--world=other", "--universe", "--universe=other"] {
            assert!(
                reject_world_directory_overrides(&[argument.to_owned()]).is_err(),
                "world override {argument:?} must be rejected"
            );
        }
        assert!(reject_world_directory_overrides(&["--nogui".to_owned()]).is_ok());
    }
}

#[cfg(test)]
mod jni_owner_thread_tests {
    use std::thread;

    use super::ensure_jni_owner_thread;

    #[test]
    fn owner_thread_is_allowed_and_other_threads_are_rejected() {
        let owner_thread = thread::current().id();

        assert!(
            ensure_jni_owner_thread(owner_thread, owner_thread, "dispatch a Fabric tick").is_ok()
        );

        let foreign_thread = thread::spawn(|| thread::current().id())
            .join()
            .expect("foreign thread should return its identity");
        let error = ensure_jni_owner_thread(owner_thread, foreign_thread, "dispatch a Fabric tick")
            .expect_err("a foreign thread must not own outbound JavaVM access");
        assert!(error.contains("cannot dispatch a Fabric tick"), "{error}");
        assert!(error.contains(&format!("{foreign_thread:?}")), "{error}");
        assert!(error.contains(&format!("{owner_thread:?}")), "{error}");
    }
}
