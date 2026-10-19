#![cfg(not(feature = "jvm-callback"))]

use std::{
    fs,
    path::PathBuf,
    process::Command,
    time::{SystemTime, UNIX_EPOCH},
};

#[test]
fn default_binary_rejects_phase8_smoke_before_config_or_world_access() {
    let target = std::env::var_os("CARGO_TARGET_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target"));
    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let fixture_root = target
        .join("phase8-cli-feature-gate")
        .join(format!("{}-{nonce}", std::process::id()));
    let game_directory = fixture_root.join("game");
    let launch_config = fixture_root.join("missing-launch-config.json");
    fs::create_dir_all(&fixture_root).unwrap();

    let output = Command::new(env!("CARGO_BIN_EXE_rs-fabric-runtime"))
        .arg("--phase8-promotion-smoke")
        .arg(&launch_config)
        .env("RS_FABRIC_GAME_DIRECTORY", &game_directory)
        .env_remove("RS_FABRIC_PHASE8_PROMOTION_WORKER")
        .output()
        .unwrap();
    let combined = format!(
        "{}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );

    assert_eq!(output.status.code(), Some(1), "{combined}");
    assert!(
        combined.contains("requires the `jvm-callback` Cargo feature"),
        "the feature gate did not reject this command before preflight: {combined}"
    );
    assert!(
        !combined.contains("RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED"),
        "a Hybrid worker was started by a default build: {combined}"
    );
    assert!(
        !game_directory.exists(),
        "the default build touched its world directory before feature rejection"
    );
    assert!(
        !launch_config.exists(),
        "the feature-gated command unexpectedly created or rewrote its launch config"
    );

    fs::remove_dir_all(fixture_root).unwrap();
}
