#![cfg(not(feature = "jvm-callback"))]

use std::process::Command;

#[path = "../src/test_support/test_directory.rs"]
mod test_directory;

use test_directory::TestDirectory;

#[test]
fn default_binary_rejects_phase8_smoke_before_config_or_world_access() {
    let fixture_root = TestDirectory::new("phase8-cli-feature-gate");
    let game_directory = fixture_root.path().join("game");
    let launch_config = fixture_root.path().join("missing-launch-config.json");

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
}
