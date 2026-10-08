use std::{
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex, OnceLock,
    },
    thread,
};

use crate::type_ownership::{OwnershipDecision, TypeOwnershipRegistry};
use jni::{
    errors::ThrowRuntimeExAndDefault,
    jni_sig, jni_str,
    objects::{Global, JClass, JObject, JString, JValue},
    strings::JNIString,
    sys::{jint, jlong},
    EnvUnowned, InitArgsBuilder, JNIVersion, JavaVM, NativeMethod,
};

const EXPECTED_FABRIC_SERVER_CLASS: &str =
    "net.minecraft.server.dedicated.MinecraftDedicatedServer";
const PHASE5_BLOCK_ENTITY_REGISTRY: &str = "minecraft:block_entity_type";
const PHASE5_BLOCK_ENTITY_TYPE: &str = "rsfabric:ownership_probe";

static PHASE4_CALLBACK_STATE: OnceLock<Arc<Phase4CallbackState>> = OnceLock::new();

#[derive(Default)]
struct Phase4CallbackState {
    server_started: AtomicBool,
    server_stopped: AtomicBool,
    server_stop_requested: AtomicBool,
    listener_interest: AtomicU64,
    event_dispatches: AtomicU64,
    server_identity: Mutex<Option<i32>>,
    server_class: Mutex<Option<String>>,
    type_ownership: Mutex<TypeOwnershipRegistry>,
    failure: Mutex<Option<String>>,
}

impl Phase4CallbackState {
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

    fn register_java_owned_type(
        &self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<(), String> {
        self.type_ownership
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?
            .register_java_owned(registry, id, runtime_class)
    }

    fn classify_type(&self, registry: &str, id: &str) -> Result<OwnershipDecision, String> {
        let type_ownership = self
            .type_ownership
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?;
        Ok(type_ownership.classify(registry, id))
    }

    fn observe_java_owned_instance(
        &self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<OwnershipDecision, String> {
        self.type_ownership
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?
            .observe_java_instance(registry, id, runtime_class)
    }

    fn phase5_probe_status(&self) -> Result<(usize, u64), String> {
        let type_ownership = self
            .type_ownership
            .lock()
            .map_err(|_| "Java type ownership registry lock is poisoned".to_string())?;
        Ok((
            type_ownership.registration_count(),
            type_ownership
                .observed_instance_count(PHASE5_BLOCK_ENTITY_REGISTRY, PHASE5_BLOCK_ENTITY_TYPE),
        ))
    }
}

/// Persistent handle for the optional JVM island used by the runtime.
#[derive(bevy_ecs::prelude::Resource)]
pub struct JavaCallbackRuntime {
    java_vm: JavaVM,
    phase4_callbacks: Option<Arc<Phase4CallbackState>>,
    bridge_class: Option<Global<JClass<'static>>>,
    embedded_fabric: bool,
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
        })
    }

    pub fn start_embedded_fabric(
        config_path: &Path,
        game_directory: Option<&Path>,
        tick_probe: bool,
        phase5_probe: bool,
    ) -> Result<Self, String> {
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
        jvm_options.push("-Drsfabric.phase4.embeddedHost=true".into());

        validate_embedded_jdk17()?;
        let java_vm = create_java_vm(classpath, jvm_options, true)?;
        let callbacks = Arc::new(Phase4CallbackState::default());
        PHASE4_CALLBACK_STATE
            .set(callbacks.clone())
            .map_err(|_| "Phase 4 JNI callback state was already initialized".to_string())?;
        let bridge_class = register_phase4_native_callbacks(&java_vm)?;
        start_fabric_server(&java_vm, &bridge_class, main_class, &program_arguments)?;

        Ok(Self {
            java_vm,
            phase4_callbacks: Some(callbacks),
            bridge_class: Some(bridge_class),
            embedded_fabric: true,
        })
    }

    /// Makes the single coarse Java call required by the Phase 3 proof.
    pub fn invoke_once(&self, payload: &str) -> Result<String, String> {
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
        })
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
                            jni_str!("onJavaOwnedTypeRegistered"),
                            jni_str!("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V"),
                            phase5_java_owned_type_registered as *mut std::ffi::c_void,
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

fn jstring_to_rust(
    environment: &mut jni::Env<'_>,
    value: &JString<'_>,
    description: &str,
) -> Result<String, String> {
    value
        .try_to_string(environment)
        .map_err(|error| format!("cannot read Phase 5 {description}: {error}"))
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
