#[cfg(all(feature = "jvm-callback", target_os = "linux"))]
mod tests {
    use std::{env, fs, io::Write, net::TcpListener, path::PathBuf, process::Command};

    use uuid::Uuid;
    use zip::{write::SimpleFileOptions, ZipWriter};

    const NOOP_MIXIN: &[u8] =
        include_bytes!("../src/execution_profile/testdata/M3ServerPropertiesSnapshotMixin.class");

    struct TestDirectory(PathBuf);

    impl TestDirectory {
        fn new() -> Self {
            let parent = env::var_os("TMPDIR")
                .map(PathBuf::from)
                .unwrap_or_else(env::temp_dir);
            fs::create_dir_all(&parent).unwrap();
            let path = parent.join(format!("rs-fabric-m3-noop-mixin-{}", Uuid::new_v4()));
            fs::create_dir(&path).unwrap();
            Self(path)
        }

        fn path(&self) -> &std::path::Path {
            &self.0
        }
    }

    impl Drop for TestDirectory {
        fn drop(&mut self) {
            fs::remove_dir_all(&self.0).unwrap();
        }
    }

    fn available_port(bind_address: &str) -> u16 {
        let listener = TcpListener::bind((bind_address, 0)).unwrap();
        listener.local_addr().unwrap().port()
    }

    fn write_noop_frontend(path: &std::path::Path) {
        let mut jar = ZipWriter::new(fs::File::create(path).unwrap());
        jar.start_file("fabric.mod.json", SimpleFileOptions::default())
            .unwrap();
        jar.write_all(
            br#"{"id":"rs_fabric_frontend_probe","version":"0.1.0","entrypoints":{"main":["dev.rsfabric.frontend.Phase4EventProbeMod"]},"mixins":["rs-fabric-frontend.mixins.json"]}"#,
        )
        .unwrap();

        jar.start_file(
            "rs-fabric-frontend.mixins.json",
            SimpleFileOptions::default(),
        )
        .unwrap();
        jar.write_all(
            serde_json::json!({
                "required": true,
                "minVersion": "0.8",
                "package": "dev.rsfabric.frontend.mixin",
                "plugin": "dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin",
                "compatibilityLevel": "JAVA_17",
                "mixins": [
                    "MinecraftServerTickGateMixin",
                    "PlayerManagerSaveGuardMixin",
                    "ServerWorldTickGateMixin",
                    "M3PlayerActionWorldWriteIntentMixin",
                    "M3ServerPropertiesSnapshotMixin"
                ],
                "injectors": { "defaultRequire": 1 }
            })
            .to_string()
            .as_bytes(),
        )
        .unwrap();

        jar.start_file(
            "dev/rsfabric/frontend/mixin/M3ServerPropertiesSnapshotMixin.class",
            SimpleFileOptions::default(),
        )
        .unwrap();
        jar.write_all(NOOP_MIXIN).unwrap();
        jar.start_file(
            "dev/rsfabric/frontend/mixin/M3ServerPropertiesBridge.class",
            SimpleFileOptions::default(),
        )
        .unwrap();
        jar.write_all(&[0xca, 0xfe, 0xba, 0xbe]).unwrap();
        jar.finish().unwrap();
    }

    #[test]
    fn noop_m3_properties_mixin_is_rejected_before_jvm_and_listener_bind() {
        assert!(
            NOOP_MIXIN.len() > 4,
            "fixture must be a real Java classfile"
        );
        assert_eq!(&NOOP_MIXIN[..4], &[0xca, 0xfe, 0xba, 0xbe]);

        let server = TestDirectory::new();
        fs::write(server.path().join("eula.txt"), "eula=true\n").unwrap();
        let server_port = available_port("0.0.0.0");
        fs::write(
            server.path().join("server.properties"),
            format!(
                "server-ip=0.0.0.0\nserver-port={server_port}\nonline-mode=false\nenable-rcon=false\nenable-query=false\n"
            ),
        )
        .unwrap();
        let mods = server.path().join("mods");
        fs::create_dir(&mods).unwrap();
        write_noop_frontend(&mods.join("rs-fabric-frontend-0.1.0.jar"));

        let rust_port = available_port("127.0.0.1");
        let scenario = server.path().join("scenario.json");
        fs::write(
            &scenario,
            serde_json::json!({
                "server_directory": server.path(),
                "profile": "TransportOnly",
            })
            .to_string(),
        )
        .unwrap();
        fs::set_permissions(
            &scenario,
            std::os::unix::fs::PermissionsExt::from_mode(0o600),
        )
        .unwrap();
        let result = Command::new(env!("CARGO_BIN_EXE_rs-fabric-runtime"))
            .arg("--m3-scenario")
            .arg(&scenario)
            .env_clear()
            .env("RS_FABRIC_BIND", format!("127.0.0.1:{rust_port}"))
            .env("RS_FABRIC_OFFLINE_AUTH", "1")
            .env("TMPDIR", env::var_os("TMPDIR").unwrap_or_default())
            .output()
            .unwrap();
        let output = String::from_utf8_lossy(&result.stderr);
        assert!(
            !result.status.success(),
            "runtime unexpectedly accepted the no-op Mixin"
        );
        assert!(
            output.contains("not the pinned M3 pre-bind artifact"),
            "runtime did not reject the no-op artifact during preflight: {output}"
        );
        assert!(
            !output.contains("Starting Minecraft server on")
                && !output.contains("RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED"),
            "Minecraft reached startup despite the unpinned artifact: {output}"
        );

        let listener = TcpListener::bind(("0.0.0.0", server_port))
            .expect("no Minecraft listener may remain on the external test port");
        drop(listener);
    }
}
