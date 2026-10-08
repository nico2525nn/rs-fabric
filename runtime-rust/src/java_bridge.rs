use std::{path::Path, thread};

use jni::{
    jni_sig, jni_str,
    objects::{JString, JValue},
    InitArgsBuilder, JNIVersion, JavaVM,
};

/// Persistent handle for the optional JVM island used by the runtime.
#[derive(bevy_ecs::prelude::Resource)]
pub struct JavaCallbackRuntime {
    java_vm: JavaVM,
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

        // HotSpot recommends creating an embedded VM from a dedicated thread,
        // rather than using the native process's primordial thread.
        let java_vm = thread::Builder::new()
            .name("rs-fabric-jvm-bootstrap".into())
            .stack_size(8 * 1024 * 1024)
            .spawn(move || {
                let classpath = format!("-Djava.class.path={classpath}");
                let builder = InitArgsBuilder::new().version(JNIVersion::V1_8);
                let builder = if std::env::var("RS_FABRIC_JNI_CHECK").as_deref() == Ok("1") {
                    builder.option("-Xcheck:jni")
                } else {
                    builder
                };
                let arguments = builder
                    .option(classpath)
                    .build()
                    .map_err(|error| format!("invalid JVM startup arguments: {error}"))?;

                let java_vm = if let Some(java_home) =
                    std::env::var_os("RS_FABRIC_JDK17_HOME").map(std::path::PathBuf::from)
                {
                    let library_path = jvm_library_path(&java_home)?;
                    JavaVM::with_libjvm(arguments, || Ok(library_path))
                } else {
                    JavaVM::new(arguments)
                };
                java_vm.map_err(|error| format!("cannot create JVM: {error}"))
            })
            .map_err(|error| format!("cannot create JVM bootstrap thread: {error}"))?
            .join()
            .map_err(|_| "JVM bootstrap thread panicked".to_string())??;

        Ok(Self { java_vm })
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
