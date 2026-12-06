use std::{env, net::SocketAddr, str::FromStr};

#[cfg(feature = "jvm-callback")]
use std::time::{Duration, Instant};

#[cfg(feature = "jvm-callback")]
use std::path::PathBuf;

#[cfg(feature = "jvm-callback")]
use bevy_app::AppExit;
#[cfg(feature = "jvm-callback")]
use rs_fabric_runtime::event_dispatch::DispatchMode;
use rs_fabric_runtime::{
    event_dispatch::GuardedEventDispatcher,
    execution_profile::{
        authenticate_phase8_promotion_worker, run_phase8_promotion_smoke, select_and_launch,
        LaunchOutcome,
    },
    pumpkin_adapter::{initialize_clients, stream_visible_chunks, PumpkinChunkWorker},
    tick::{advance_runtime_tick, FixedTickClock, RuntimeTick},
};
use valence::{
    network::{ConnectionMode, NetworkSettings},
    prelude::{App, DefaultPlugins, IntoSystemConfigs, Update},
};

#[cfg(feature = "jvm-callback")]
struct M3PlayerSessionConfig {
    network: NetworkSettings,
    failure_injection: rs_fabric_runtime::m3_player_transport::FailureInjection,
    session_limit: Option<u64>,
    max_active_sessions: usize,
    pause_packet_drain_after_player_action: bool,
    action_observation: rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation,
}

#[cfg(feature = "jvm-callback")]
// Keep outbound JNI on the Rust app thread that creates JavaCallbackRuntime.
struct JavaBridgeMainThread(std::marker::PhantomData<std::rc::Rc<()>>);

#[cfg(feature = "jvm-callback")]
const PHASE4_TICK_DISPATCH_READY_COUNT: u64 = 40;
#[cfg(feature = "jvm-callback")]
// Cold embedded Fabric/Mixin startup exceeded the old two-minute guard; the runner allows 15 minutes.
const EMBEDDED_FABRIC_SERVER_START_TIMEOUT_TICKS: u64 = 12_000;
#[cfg(feature = "jvm-callback")]
// World generation can leave substantially more work for the normal Minecraft save path.
// Allow slow disk saves to finish without leaving the smoke harness unbounded.
const EMBEDDED_FABRIC_SERVER_STOP_TIMEOUT_TICKS: u64 = 6_000;
#[cfg(feature = "jvm-callback")]
const M3_STARTUP_REJECTION_FAILURE: &str =
    "M3 persisted startup identity or live-world authority reconciliation failed before the first tick";
#[cfg(feature = "jvm-callback")]
const M3_WORLD_TIME_STATE_DIVERGENCE_ENV: &str =
    "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE";
#[cfg(feature = "jvm-callback")]
const M3_ACTION_SMOKE_FIXTURE_MARKER: &str = ".rs-fabric-m3-installed-fixture";
#[cfg(feature = "jvm-callback")]
const M3_ACTION_SMOKE_FIXTURE_MARKER_CONTENT: &str =
    "created by scripts/m3-installed-player-session-smoke.py\n";
#[cfg(feature = "jvm-callback")]
const M3_TEST_CONCURRENT_ACTION_START_OVERLAP_ENV: &str =
    "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP";

fn main() {
    let command = selected_runtime_command().unwrap_or_else(|error| {
        eprintln!("runtime launch selection failed: {error}");
        std::process::exit(2);
    });
    let phase8_worker_requested = matches!(&command, RuntimeCommand::Phase8HybridWorker);
    let promotion_worker_environment =
        env::var("RS_FABRIC_PHASE8_PROMOTION_WORKER").is_ok_and(|value| value == "1");
    if phase8_worker_requested != promotion_worker_environment {
        eprintln!("runtime launch selection failed: Phase 8 worker command and authenticated worker environment do not match");
        std::process::exit(2);
    }

    #[cfg(feature = "jvm-callback")]
    let m3_player_session_config = match preflight_m3_player_session(
        &command,
        matches!(
            &command,
            RuntimeCommand::Embedded | RuntimeCommand::Phase8HybridWorker
        ),
    ) {
        Ok(config) => config,
        Err(error) => {
            eprintln!("M3 transport configuration rejected before JVM startup: {error}");
            std::process::exit(2);
        }
    };

    match &command {
        RuntimeCommand::SelectLaunch(config_path) => match select_and_launch(&config_path) {
            Ok(LaunchOutcome::FullJava { exit_code, .. }) => std::process::exit(exit_code),
            Err(error) => {
                eprintln!("runtime launch selection failed: {error}");
                std::process::exit(1);
            }
        },
        RuntimeCommand::Phase8PromotionSmoke(config_path) => {
            match run_phase8_promotion_smoke(&config_path) {
                Ok(LaunchOutcome::FullJava { exit_code, .. }) => std::process::exit(exit_code),
                Err(error) => {
                    eprintln!("Phase 8 promotion smoke failed: {error}");
                    std::process::exit(1);
                }
            }
        }
        RuntimeCommand::Embedded
        | RuntimeCommand::Phase8HybridWorker
        | RuntimeCommand::M3HybridServer { .. }
        | RuntimeCommand::M3InstalledPlayerSession { .. } => {}
    }

    // Keep the authenticated control socket and validated world lease alive
    // while the embedded worker runs. JNI startup independently revalidates
    // the same sealed descriptors immediately before creating HotSpot.
    let _phase8_worker_authority = if phase8_worker_requested {
        Some(
            authenticate_phase8_promotion_worker().unwrap_or_else(|error| {
                eprintln!("Phase 8 promotion worker rejected: {error}");
                std::process::exit(1);
            }),
        )
    } else {
        None
    };

    #[cfg(feature = "jvm-callback")]
    let (java_callback, phase4_harness) =
        start_optional_java_runtime(&command).unwrap_or_else(|error| {
            rs_fabric_runtime::java_bridge::cleanup_m3_receipt_journal_global();
            eprintln!("JVM callback startup failed: {error}");
            std::process::exit(1);
        });
    #[cfg(not(feature = "jvm-callback"))]
    if let RuntimeCommand::M3InstalledPlayerSession {
        server_directory,
        mode,
    } = &command
    {
        eprintln!(
            "JVM callback startup failed: installed M3 player-session profile requires the `jvm-callback` Cargo feature (profile={mode:?} server={})",
            server_directory.display(),
        );
        std::process::exit(2);
    }
    #[cfg(not(feature = "jvm-callback"))]
    if let RuntimeCommand::M3HybridServer {
        server_directory,
        max_active_sessions,
        ..
    } = &command
    {
        eprintln!(
            "JVM callback startup failed: M3 Hybrid server mode requires the `jvm-callback` Cargo feature (server={}, max_active_sessions={max_active_sessions})",
            server_directory.display(),
        );
        std::process::exit(2);
    }
    #[cfg(not(feature = "jvm-callback"))]
    reject_jvm_options_without_feature().unwrap_or_else(|error| {
        eprintln!("JVM callback startup failed: {error}");
        std::process::exit(1);
    });

    // The root runtime owns the one Valence application. Individual runtime
    // profiles add only the plugins and systems that match their authority.
    let mut app = App::new();

    #[cfg(feature = "jvm-callback")]
    if matches!(&command, RuntimeCommand::M3HybridServer { .. }) {
        let runtime = java_callback
            .as_ref()
            .expect("M3 Hybrid server mode starts its embedded Fabric runtime");
        let config = m3_player_session_config
            .expect("M3 Hybrid server settings were validated before JVM startup");
        let injected_durability_failure =
            env::var("RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE").ok();
        let run_result = match injected_durability_failure.as_deref() {
            Some(
                "participant-file" | "participant-directory" | "participant-published-directory",
            ) => {
                rs_fabric_runtime::m3_player_transport::run_on_app_until_participant_force_failure_with_max_active_sessions(
                    &mut app,
                    runtime,
                    config.network,
                    config.action_observation,
                    config.max_active_sessions,
                )
            }
            _ => {
                let region_failure =
                    env::var("RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE").ok();
                match region_failure.as_deref() {
                    Some("region-file" | "region-directory") => {
                        rs_fabric_runtime::m3_player_transport::run_on_app_until_region_force_failure(
                            &mut app,
                            runtime,
                            config.network,
                            config.action_observation,
                        )
                    }
                    _ => rs_fabric_runtime::m3_player_transport::run_on_app_until_server_stops(
                        &mut app,
                        runtime,
                        config.network,
                        config.max_active_sessions,
                        config.action_observation,
                    ),
                }
            }
        };
        if let Err(error) = run_result {
            phase4_m3_player_session_failure(runtime, error);
        }
        attest_clean_m3_server_stop(runtime);
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSH_REQUESTED");
        runtime
            .flush_m3_tick_gate_observation()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED");
        return;
    }

    #[cfg(feature = "jvm-callback")]
    if matches!(&command, RuntimeCommand::M3InstalledPlayerSession { .. }) {
        let runtime = java_callback
            .as_ref()
            .expect("installed M3 profile starts its embedded Fabric runtime");
        let config = m3_player_session_config
            .expect("installed M3 transport settings were validated before JVM startup");
        let player_session_result = match &command {
            RuntimeCommand::M3InstalledPlayerSession {
                mode: M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
                ..
            } => rs_fabric_runtime::m3_player_transport::run_on_app_until_playerdata_file_force_failure(
                &mut app,
                runtime,
                config.network,
                config.action_observation,
            ),
            RuntimeCommand::M3InstalledPlayerSession {
                mode: M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection,
                ..
            } => rs_fabric_runtime::m3_player_transport::run_on_app_until_playerdata_receipt_rejection(
                &mut app,
                runtime,
                config.network,
                config.action_observation,
            ),
            RuntimeCommand::M3InstalledPlayerSession {
                mode: M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
                ..
            } if env::var("RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE").is_ok_and(
                |boundary| matches!(
                    boundary.as_str(),
                    "participant-file" | "participant-directory" | "participant-published-directory"
                ),
            ) => rs_fabric_runtime::m3_player_transport::run_on_app_until_participant_force_failure(
                &mut app,
                runtime,
                config.network,
                config.action_observation,
            ),
            RuntimeCommand::M3InstalledPlayerSession {
                mode: M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
                ..
            } if env::var("RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE").is_ok_and(
                |boundary| matches!(boundary.as_str(), "region-file" | "region-directory"),
            ) => rs_fabric_runtime::m3_player_transport::run_on_app_until_region_force_failure(
                &mut app,
                runtime,
                config.network,
                config.action_observation,
            ),
            _ => rs_fabric_runtime::m3_player_transport::run_on_app_until_required_sessions_finish(
                &mut app,
                runtime,
                config.network,
                config
                    .session_limit
                    .expect("finite installed M3 profiles declare a session limit"),
                config.max_active_sessions,
                config.action_observation,
            ),
        };
        if let Err(error) = player_session_result {
            phase4_m3_player_session_failure(runtime, error);
        }
        #[cfg(target_os = "linux")]
        if env::var("RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF").as_deref() == Ok("1") {
            let RuntimeCommand::M3InstalledPlayerSession {
                server_directory, ..
            } = &command
            else {
                unreachable!("Full Java stop handoff requires an installed M3 fixture");
            };
            drop(app);
            match runtime.handoff_stopped_inventory_fixture_to_full_java(server_directory) {
                Ok(LaunchOutcome::FullJava { exit_code, .. }) => std::process::exit(exit_code),
                Err(error) => phase4_smoke_failure(error),
            }
        }
        attest_clean_m3_server_stop(runtime);
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSH_REQUESTED");
        runtime
            .flush_m3_tick_gate_observation()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED");
        return;
    }

    #[cfg(feature = "jvm-callback")]
    if let (Some(runtime), Some(harness)) = (java_callback.as_ref(), phase4_harness.as_ref()) {
        if harness.mode == Phase4SmokeMode::M3RustPlayerSession {
            let config = m3_player_session_config
                .expect("M3 player-session settings were validated before JVM startup");
            if let Err(error) =
                rs_fabric_runtime::m3_player_transport::run_on_app_with_max_active_sessions(
                    &mut app,
                    runtime,
                    config.network,
                    config.failure_injection,
                    config
                        .session_limit
                        .expect("Phase 4 M3 profiles declare a session limit"),
                    config.max_active_sessions,
                    config.pause_packet_drain_after_player_action,
                    config.action_observation,
                )
            {
                phase4_m3_player_session_failure(runtime, error);
            }
            println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSH_REQUESTED");
            runtime
                .flush_m3_tick_gate_observation()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED");
            return;
        }
    }

    let network = network_settings();
    app.insert_resource(network)
        .insert_resource(PumpkinChunkWorker::default())
        .add_plugins(DefaultPlugins);

    #[cfg(feature = "jvm-callback")]
    app.insert_non_send_resource(JavaBridgeMainThread(std::marker::PhantomData));

    #[cfg(feature = "jvm-callback")]
    let m3_bevy_tick_gate_mode = phase4_harness
        .as_ref()
        .map(|harness| harness.mode)
        .filter(|mode| mode.uses_bevy_tick_gate());

    #[cfg(feature = "jvm-callback")]
    if let Some(mode) = m3_bevy_tick_gate_mode {
        println!(
            "RS_FABRIC_M3_TICK_GATE_DRIVER mode={} driver=bevy-update fixed_tick_clock=disabled",
            mode.as_str()
        );
        let state_divergence_probe = phase4_harness
            .as_ref()
            .is_some_and(|harness| harness.m3_rust_world_time_state_divergence);
        let java_world_authority = phase4_harness
            .as_ref()
            .is_some_and(|harness| harness.m3_java_world_authority);
        app.insert_resource(M3BevyTickGateHarness::new(
            mode,
            java_world_authority,
            state_divergence_probe,
        ))
        .add_systems(
            Update,
            (
                initialize_clients,
                stream_visible_chunks.after(initialize_clients),
                drive_m3_bevy_tick_gate.after(stream_visible_chunks),
            ),
        );
    } else {
        install_fixed_tick_schedule(&mut app);
    }

    #[cfg(not(feature = "jvm-callback"))]
    install_fixed_tick_schedule(&mut app);

    #[cfg(feature = "jvm-callback")]
    if let Some(java_callback) = java_callback {
        app.insert_resource(java_callback);
    }
    #[cfg(feature = "jvm-callback")]
    if let Some(phase4_harness) = phase4_harness {
        if !phase4_harness.mode.uses_bevy_tick_gate() {
            app.insert_resource(phase4_harness);
            app.add_systems(
                Update,
                drive_phase4_harness.after(update_guarded_event_dispatch),
            );
        }
    }

    app.run();
}

fn install_fixed_tick_schedule(app: &mut App) {
    // Trace audits use this marker to prove the basic fixed clock never shares the M3 tick domain.
    println!("RS_FABRIC_RUST_FIXED_TICK_CLOCK_INSTALLED");
    app.insert_resource(FixedTickClock::default())
        .insert_resource(GuardedEventDispatcher::default())
        .add_event::<RuntimeTick>()
        .add_systems(
            Update,
            (
                initialize_clients,
                stream_visible_chunks.after(initialize_clients),
                advance_runtime_tick,
            ),
        );

    #[cfg(feature = "jvm-callback")]
    app.add_systems(
        Update,
        update_guarded_event_dispatch.after(advance_runtime_tick),
    );
}

#[derive(Debug)]
enum RuntimeCommand {
    Embedded,
    SelectLaunch(std::path::PathBuf),
    Phase8PromotionSmoke(std::path::PathBuf),
    Phase8HybridWorker,
    M3HybridServer {
        server_directory: std::path::PathBuf,
        max_active_sessions: usize,
        offline_loopback: bool,
        rust_player_action_once: bool,
        rust_player_action_repeat: bool,
        rust_player_action_repeat_with_fabric_after: bool,
        recover_missing_checkpoint_as_java: bool,
    },
    M3InstalledPlayerSession {
        server_directory: std::path::PathBuf,
        mode: M3InstalledPlayerSessionMode,
    },
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum M3InstalledPlayerSessionMode {
    TransportOnly,
    ConcurrentTransportOnly,
    OnlineTransportOnly,
    OnlineGlassBreak,
    OnlineDurableGlassBreak,
    OnlineDurableFabricCallbackGlassBreak,
    OnlineDurableFabricCallbackAfterWriteCrash,
    OfflineDurableFabricCallbackAfterTravel,
    OnlineInventoryCallback,
    OnlineDurableInventoryCallback,
    OfflineDurableInventoryCallback,
    OfflineDurableSequentialBlockBreak,
    OfflineDurableJavaFallbackBlockBreak,
    OfflineDurableStonePlacement { support_position: (i32, i32, i32) },
    OfflineDurableStonePlacementAfterPlayerDataForceCrash { support_position: (i32, i32, i32) },
    OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
    OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection,
    OfflineDurableInventoryCallbackAfterPlayerDataForceCrash,
    OnlineDurableInventoryCallbackAfterPlayerDataForceCrash,
    OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash,
    OnlineVerifySavedAir { position: (i32, i32, i32) },
    OnlineVerifySavedAirDurableRecovery { position: (i32, i32, i32) },
    OnlineVerifySavedAirAndInventory { position: (i32, i32, i32) },
    OnlineVerifySavedAirAndInventoryDurableRecovery { position: (i32, i32, i32) },
    VerifySavedAirAndInventoryDurableRecovery { position: (i32, i32, i32) },
    VerifySavedAirWithStoneInventoryDurableRecovery { position: (i32, i32, i32) },
    OnlineVerifySavedGlass { position: (i32, i32, i32) },
    OnlineVerifySavedGold { position: (i32, i32, i32) },
    OnlineVerifySavedGoldDurableRecovery { position: (i32, i32, i32) },
    VerifySavedEndGoldDurableRecovery { position: (i32, i32, i32) },
    VerifySavedGlassDurableRecovery { position: (i32, i32, i32) },
    VerifySavedJavaOwnerGoldDurableRecovery { position: (i32, i32, i32) },
    VerifySavedSequentialAirDurableRecovery { position: (i32, i32, i32) },
    VerifySavedStoneDurableRecovery { position: (i32, i32, i32) },
    GlassBreak,
    GlassBreakThenReconnect,
    InventoryCallback,
    InventoryCallbackOffThreadFault,
    InventoryCallbackPostAckReplayFault,
    PrepareSavedGlass,
    VerifySavedAir { position: (i32, i32, i32) },
    VerifySavedAirReadbackOnly { position: (i32, i32, i32) },
    VerifySavedGlass { position: (i32, i32, i32) },
    VerifySavedGlassReadbackOnly { position: (i32, i32, i32) },
    VerifySavedAirAndInventory { position: (i32, i32, i32) },
}

fn m3_installed_profile_uses_durable_player_action_commit(
    mode: M3InstalledPlayerSessionMode,
) -> bool {
    matches!(
        mode,
        M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
            | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
            | M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
            | M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak
            | M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. }
            | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. }
    )
}

fn validate_m3_test_probe_environment(
    mode: M3InstalledPlayerSessionMode,
    environment: impl IntoIterator<Item = (String, String)>,
) -> Result<(), String> {
    const REGION_WRITE_DELAY_ENVIRONMENT: [&str; 4] = [
        "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
        "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
        "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
        "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
    ];
    const PLAYERDATA_FORCE_FAILURE_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";
    const REGION_FORCE_FAILURE_BOUNDARIES: [&str; 2] = ["region-file", "region-directory"];
    const PLAYERDATA_FORCE_DELAY_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS";
    const REGION_DURABILITY_DELAY_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS";
    const PARTICIPANT_DURABILITY_DELAY_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS";
    const INVENTORY_LIFECYCLE_PROBES: [&str; 3] = [
        "RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY",
        "RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD",
        "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF",
    ];
    const PARTICIPANT_FORCE_FAILURE_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE";
    const PARTICIPANT_FORCE_FAILURE_BOUNDARIES: [&str; 3] = [
        "participant-file",
        "participant-directory",
        "participant-published-directory",
    ];
    const PLAYERDATA_RECEIPT_REJECTION_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT";
    const CROSS_TARGET_PROBE_ENVIRONMENT: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE";
    const CROSS_TARGET_POSITION_ENVIRONMENT: &str =
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION";
    const PLAYER_ACTION_DIMENSION_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION";
    const PLAYER_DIMENSION_TRAVEL_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL";
    const PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION";
    const DIMENSION_SCOPED_RECOVERY_CAPTURE_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE";
    const DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS";
    const SAME_CELL_JAVA_FALLBACK_ENVIRONMENT: &str =
        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE";
    const JAVA_FALLBACK_AFTER_WRITE_CRASH_ENVIRONMENT: &str =
        "RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE";
    const CHUNK_REGION_WRITE_CRASH_ENVIRONMENT: &str = "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH";
    const SAVE_TIMING_PROBE_ENVIRONMENT: &str = "RS_FABRIC_M3_SAVE_TIMING_PROBE";

    let allows_offline_inventory_durability_probes =
        mode == M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;
    let requires_playerdata_force_failure = mode
        == M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure;
    let requires_playerdata_receipt_rejection = mode
        == M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection;
    let cross_target_action_profile = matches!(
        mode,
        M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
            | M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak
    );
    let durable_fabric_callback_after_travel_profile =
        mode == M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel;
    let durable_end_gold_recovery_profile = matches!(
        mode,
        M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. }
    );
    let exact_first_end_gold_recovery_profile = matches!(
        mode,
        M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
            position: (100, 200, 0)
        }
    );
    let cross_target_recovery_profile = matches!(
        mode,
        M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { .. }
    );
    let same_cell_java_fallback_profile =
        mode == M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak;
    let mut playerdata_force_failure_configured = false;
    let mut playerdata_receipt_rejection_configured = false;
    let mut cross_target_probe_configured = false;
    let mut cross_target_position_configured = false;
    let mut player_action_dimension_configured = false;
    let mut player_action_dimension: Option<String> = None;
    let mut player_dimension_travel_configured = false;
    let mut player_action_prepare_position_configured = false;
    let mut dimension_scoped_recovery_capture_configured = false;
    let mut dimension_scoped_recovery_expectations_configured = false;
    let mut same_cell_java_fallback_configured = false;

    for (name, value) in environment {
        if name.starts_with("RS_FABRIC_PHASE4_") {
            return Err(
                "installed M3 player-session profiles cannot be combined with Phase 4 or M3 test-probe environment variables"
                    .into(),
            );
        }
        if !name.starts_with("RS_FABRIC_M3_") {
            continue;
        }

        if allows_offline_inventory_durability_probes
            && REGION_WRITE_DELAY_ENVIRONMENT.contains(&name.as_str())
        {
            continue;
        }
        if allows_offline_inventory_durability_probes
            && name == PLAYERDATA_FORCE_FAILURE_ENVIRONMENT
            && REGION_FORCE_FAILURE_BOUNDARIES.contains(&value.as_str())
        {
            continue;
        }
        if allows_offline_inventory_durability_probes && name == PLAYERDATA_FORCE_DELAY_ENVIRONMENT
        {
            let delay_millis = value.parse::<u64>().ok();
            if delay_millis.is_some_and(|delay| {
                delay > 0 && delay <= 120_000 && delay.to_string() == value.as_str()
            }) {
                continue;
            }
            return Err(format!(
                "{PLAYERDATA_FORCE_DELAY_ENVIRONMENT} must be a canonical millisecond value from 1 to 120000"
            ));
        }
        if allows_offline_inventory_durability_probes && name == REGION_DURABILITY_DELAY_ENVIRONMENT
        {
            let delay_millis = value.parse::<u64>().ok();
            if delay_millis.is_some_and(|delay| {
                delay > 0 && delay <= 120_000 && delay.to_string() == value.as_str()
            }) {
                continue;
            }
            return Err(format!(
                "{REGION_DURABILITY_DELAY_ENVIRONMENT} must be a canonical millisecond value from 1 to 120000"
            ));
        }
        if allows_offline_inventory_durability_probes
            && name == PARTICIPANT_DURABILITY_DELAY_ENVIRONMENT
        {
            let delay_millis = value.parse::<u64>().ok();
            if delay_millis.is_some_and(|delay| {
                delay > 0 && delay <= 120_000 && delay.to_string() == value.as_str()
            }) {
                continue;
            }
            return Err(format!(
                "{PARTICIPANT_DURABILITY_DELAY_ENVIRONMENT} must be a canonical millisecond value from 1 to 120000"
            ));
        }
        if allows_offline_inventory_durability_probes
            && INVENTORY_LIFECYCLE_PROBES.contains(&name.as_str())
        {
            if value == "1" {
                continue;
            }
            return Err(format!("{name} must be 1 when configured"));
        }
        if allows_offline_inventory_durability_probes
            && name == PARTICIPANT_FORCE_FAILURE_ENVIRONMENT
            && PARTICIPANT_FORCE_FAILURE_BOUNDARIES.contains(&value.as_str())
        {
            continue;
        }
        if requires_playerdata_force_failure
            && name == PLAYERDATA_FORCE_FAILURE_ENVIRONMENT
            && value == "playerdata-file"
        {
            playerdata_force_failure_configured = true;
            continue;
        }
        if requires_playerdata_receipt_rejection
            && name == PLAYERDATA_RECEIPT_REJECTION_ENVIRONMENT
            && value == "operation-sequence"
        {
            playerdata_receipt_rejection_configured = true;
            continue;
        }
        if name == CROSS_TARGET_PROBE_ENVIRONMENT
            && (cross_target_action_profile || cross_target_recovery_profile)
            && value == "1"
        {
            cross_target_probe_configured = true;
            continue;
        }
        if name == PLAYER_ACTION_DIMENSION_ENVIRONMENT {
            if ((cross_target_action_profile || cross_target_recovery_profile)
                && matches!(value.as_str(), "minecraft:the_nether" | "minecraft:the_end"))
                || (durable_fabric_callback_after_travel_profile && value == "minecraft:the_end")
                || (durable_end_gold_recovery_profile && value == "minecraft:the_end")
            {
                player_action_dimension_configured = true;
                player_action_dimension = Some(value);
                continue;
            }
            return Err(format!(
                "{PLAYER_ACTION_DIMENSION_ENVIRONMENT} is restricted to the durable sequential action and recovery profiles and the vanilla Nether or End"
            ));
        }
        if name == PLAYER_DIMENSION_TRAVEL_ENVIRONMENT {
            if value == "overworld-nether-end"
                && matches!(
                    mode,
                    M3InstalledPlayerSessionMode::TransportOnly
                        | M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
                        | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
                )
            {
                player_dimension_travel_configured = true;
                continue;
            }
            return Err(format!(
                "{PLAYER_DIMENSION_TRAVEL_ENVIRONMENT} is restricted to the transport-only session or exact durable End-action fixture"
            ));
        }
        if name == CHUNK_REGION_WRITE_CRASH_ENVIRONMENT
            && durable_fabric_callback_after_travel_profile
            && value == "1"
        {
            continue;
        }
        if name == CHUNK_REGION_WRITE_CRASH_ENVIRONMENT {
            return Err(format!(
                "{CHUNK_REGION_WRITE_CRASH_ENVIRONMENT}=1 is restricted to the durable End Fabric-callback profile"
            ));
        }
        if name == PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT {
            if matches!(
                mode,
                M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
                    | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
            ) && value == "100,200,0"
            {
                player_action_prepare_position_configured = true;
                continue;
            }
            return Err(format!(
                "{PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT} is restricted to the fixed vanilla End action fixture position 100,200,0"
            ));
        }
        if name == DIMENSION_SCOPED_RECOVERY_CAPTURE_ENVIRONMENT {
            if durable_fabric_callback_after_travel_profile && value == "1" {
                dimension_scoped_recovery_capture_configured = true;
                continue;
            }
            return Err(format!(
                "{DIMENSION_SCOPED_RECOVERY_CAPTURE_ENVIRONMENT}=1 is restricted to the exact first-End callback action profile"
            ));
        }
        if name == DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENVIRONMENT {
            if exact_first_end_gold_recovery_profile && !value.is_empty() && value.len() <= 512 {
                dimension_scoped_recovery_expectations_configured = true;
                continue;
            }
            return Err(format!(
                "{DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENVIRONMENT} is restricted to the bounded first-End Gold recovery profile"
            ));
        }
        #[cfg(feature = "jvm-callback")]
        if name == M3_TEST_CONCURRENT_ACTION_START_OVERLAP_ENV
            && matches!(
                mode,
                M3InstalledPlayerSessionMode::GlassBreak
                    | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
            )
            && value == "1"
        {
            continue;
        }
        if name == SAME_CELL_JAVA_FALLBACK_ENVIRONMENT
            && same_cell_java_fallback_profile
            && value == "1"
        {
            same_cell_java_fallback_configured = true;
            continue;
        }
        if name == JAVA_FALLBACK_AFTER_WRITE_CRASH_ENVIRONMENT
            && same_cell_java_fallback_profile
            && value == "1"
        {
            continue;
        }
        if name == CROSS_TARGET_POSITION_ENVIRONMENT && cross_target_recovery_profile {
            let coordinates = value
                .split(',')
                .map(str::parse::<i32>)
                .collect::<Result<Vec<_>, _>>()
                .map_err(|_| format!("{CROSS_TARGET_POSITION_ENVIRONMENT} must be x,y,z"))?;
            if coordinates.len() != 3
                || !(-29_999_984..=29_999_984).contains(&coordinates[0])
                || !(-64..=319).contains(&coordinates[1])
                || !(-29_999_984..=29_999_984).contains(&coordinates[2])
                || format!("{},{},{}", coordinates[0], coordinates[1], coordinates[2]) != value
            {
                return Err(format!(
                    "{CROSS_TARGET_POSITION_ENVIRONMENT} must be a canonical in-bounds x,y,z position"
                ));
            }
            cross_target_position_configured = true;
            continue;
        }
        if name == SAVE_TIMING_PROBE_ENVIRONMENT && value == "1" {
            continue;
        }
        return Err(
            "installed M3 player-session profiles cannot be combined with Phase 4 or M3 test-probe environment variables"
                .into(),
        );
    }

    if requires_playerdata_force_failure && !playerdata_force_failure_configured {
        return Err(format!(
            "the playerdata file-force failure profile requires {PLAYERDATA_FORCE_FAILURE_ENVIRONMENT}=playerdata-file"
        ));
    }
    if requires_playerdata_receipt_rejection && !playerdata_receipt_rejection_configured {
        return Err(format!(
            "the playerdata receipt-rejection profile requires {PLAYERDATA_RECEIPT_REJECTION_ENVIRONMENT}=operation-sequence"
        ));
    }
    if (cross_target_action_profile || cross_target_recovery_profile)
        && !cross_target_probe_configured
    {
        return Err(format!(
            "the sequential player-action profile requires {CROSS_TARGET_PROBE_ENVIRONMENT}=1"
        ));
    }
    if same_cell_java_fallback_profile && !same_cell_java_fallback_configured {
        return Err(format!(
            "the Java-fallback profile requires {SAME_CELL_JAVA_FALLBACK_ENVIRONMENT}=1"
        ));
    }
    if cross_target_action_profile && cross_target_position_configured {
        return Err(format!(
            "{CROSS_TARGET_POSITION_ENVIRONMENT} is recovery-only for the sequential player-action profile"
        ));
    }
    if cross_target_recovery_profile && !cross_target_position_configured {
        return Err(format!(
            "the cross-target recovery profile requires {CROSS_TARGET_POSITION_ENVIRONMENT}"
        ));
    }
    if player_action_dimension_configured
        && !(cross_target_action_profile
            || cross_target_recovery_profile
            || durable_fabric_callback_after_travel_profile
            || durable_end_gold_recovery_profile)
    {
        return Err(format!(
            "{PLAYER_ACTION_DIMENSION_ENVIRONMENT} requires an exact sequential player-action profile"
        ));
    }
    if player_dimension_travel_configured
        && mode != M3InstalledPlayerSessionMode::TransportOnly
        && !(cross_target_action_profile
            && player_action_dimension.as_deref() == Some("minecraft:the_end"))
        && !(durable_fabric_callback_after_travel_profile
            && player_action_dimension.as_deref() == Some("minecraft:the_end"))
    {
        return Err(format!(
            "{PLAYER_DIMENSION_TRAVEL_ENVIRONMENT} with a player action requires the exact durable sequential End-action profile"
        ));
    }
    if player_dimension_travel_configured
        && mode == M3InstalledPlayerSessionMode::TransportOnly
        && player_action_dimension_configured
    {
        return Err(format!(
            "{PLAYER_ACTION_DIMENSION_ENVIRONMENT} cannot be combined with transport-only dimension travel"
        ));
    }
    if durable_fabric_callback_after_travel_profile
        && (!player_dimension_travel_configured
            || player_action_dimension.as_deref() != Some("minecraft:the_end"))
    {
        return Err(format!(
            "the durable Fabric callback profile requires exact Overworld-to-Nether-to-End travel and an End action"
        ));
    }
    if durable_end_gold_recovery_profile
        && player_action_dimension.as_deref() != Some("minecraft:the_end")
    {
        return Err(format!(
            "the End Gold durable recovery profile requires {PLAYER_ACTION_DIMENSION_ENVIRONMENT}=minecraft:the_end"
        ));
    }
    if player_action_prepare_position_configured
        && player_action_dimension.as_deref() != Some("minecraft:the_end")
    {
        return Err(format!(
            "{PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT} requires {PLAYER_ACTION_DIMENSION_ENVIRONMENT}=minecraft:the_end"
        ));
    }
    if dimension_scoped_recovery_capture_configured
        && (!player_dimension_travel_configured
            || player_action_dimension.as_deref() != Some("minecraft:the_end")
            || !player_action_prepare_position_configured)
    {
        return Err(format!(
            "{DIMENSION_SCOPED_RECOVERY_CAPTURE_ENVIRONMENT} requires the exact first End action coordinates and travel profile"
        ));
    }
    if dimension_scoped_recovery_expectations_configured
        && player_action_dimension.as_deref() != Some("minecraft:the_end")
    {
        return Err(format!(
            "{DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENVIRONMENT} requires an End Gold recovery profile"
        ));
    }
    Ok(())
}

fn required_sessions_for_m3_player_session(
    mode: M3InstalledPlayerSessionMode,
    concurrent_action_start_overlap: bool,
) -> u64 {
    if matches!(
        mode,
        M3InstalledPlayerSessionMode::ConcurrentTransportOnly
            | M3InstalledPlayerSessionMode::GlassBreakThenReconnect
    ) || (concurrent_action_start_overlap
        && matches!(
            mode,
            M3InstalledPlayerSessionMode::GlassBreak
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
        ))
    {
        2
    } else {
        1
    }
}

fn max_active_sessions_for_m3_player_session(
    mode: M3InstalledPlayerSessionMode,
    concurrent_action_start_overlap: bool,
) -> usize {
    if matches!(mode, M3InstalledPlayerSessionMode::ConcurrentTransportOnly)
        || (concurrent_action_start_overlap
            && matches!(
                mode,
                M3InstalledPlayerSessionMode::GlassBreak
                    | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
            ))
    {
        2
    } else {
        1
    }
}

fn m3_installed_profile_uses_online_auth(mode: M3InstalledPlayerSessionMode) -> bool {
    matches!(
        mode,
        M3InstalledPlayerSessionMode::OnlineTransportOnly
            | M3InstalledPlayerSessionMode::OnlineGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
            | M3InstalledPlayerSessionMode::OnlineInventoryCallback
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAir { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. }
    )
}

fn m3_installed_profile_java_online_mode(mode: M3InstalledPlayerSessionMode) -> bool {
    m3_installed_profile_uses_online_auth(mode)
}

fn m3_installed_profile_requires_durable_player_action_startup_recovery(
    mode: M3InstalledPlayerSessionMode,
) -> bool {
    matches!(
        mode,
        M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly { .. }
            | M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { .. }
            | M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { .. }
    )
}

fn m3_installed_profile_offline_auth(
    mode: M3InstalledPlayerSessionMode,
    configured_offline_auth: Option<&str>,
) -> Result<bool, String> {
    if m3_installed_profile_uses_online_auth(mode) {
        if configured_offline_auth.is_some() {
            return Err(
                "online M3 player-session profiles reject any RS_FABRIC_OFFLINE_AUTH override"
                    .into(),
            );
        }
        return Ok(false);
    }
    if configured_offline_auth == Some("1") {
        return Ok(true);
    }
    Err(
        "installed M3 player-session profiles require RS_FABRIC_OFFLINE_AUTH=1 for the loopback-only bounded profile"
            .into(),
    )
}

fn m3_installed_profile_network_settings(
    mode: M3InstalledPlayerSessionMode,
    bind: &str,
    configured_offline_auth: Option<&str>,
) -> Result<NetworkSettings, String> {
    let offline_auth = m3_installed_profile_offline_auth(mode, configured_offline_auth)?;
    let mut network = make_network_settings(Some(bind), offline_auth)?;
    if !network.address.ip().is_loopback() {
        return Err(format!(
            "installed M3 player-session profiles require a loopback RS_FABRIC_BIND, got {}",
            network.address
        ));
    }
    if !offline_auth {
        network.connection_mode = ConnectionMode::Online {
            prevent_proxy_connections: false,
        };
    }
    Ok(network)
}

fn selected_runtime_command() -> Result<RuntimeCommand, String> {
    parse_runtime_command(env::args_os().skip(1))
}

fn parse_runtime_command(
    mut arguments: impl Iterator<Item = std::ffi::OsString>,
) -> Result<RuntimeCommand, String> {
    let Some(option) = arguments.next() else {
        return Ok(RuntimeCommand::Embedded);
    };
    match option.to_str() {
        Some("--select-launch") => {
            let config_path = arguments
                .next()
                .ok_or_else(|| {
                    "--select-launch requires a Fabric launch config or installed server directory"
                        .to_string()
                })?;
            if arguments.next().is_some() {
                return Err(
                    "--select-launch accepts exactly one Fabric launch input path".into(),
                );
            }
            if env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG").is_some()
                || env::var_os("RS_FABRIC_JVM_CALLBACK_JAR").is_some()
            {
                return Err(
                    "--select-launch cannot be combined with standalone embedded JVM callback settings"
                        .into(),
                );
            }
            Ok(RuntimeCommand::SelectLaunch(std::path::PathBuf::from(config_path)))
        }
        Some("--phase8-promotion-smoke") => {
            let config_path = arguments.next().ok_or_else(|| {
                "--phase8-promotion-smoke requires a Fabric launch config path".to_string()
            })?;
            if arguments.next().is_some() {
                return Err("--phase8-promotion-smoke accepts exactly one Fabric launch config path".into());
            }
            Ok(RuntimeCommand::Phase8PromotionSmoke(std::path::PathBuf::from(config_path)))
        }
        Some("--phase8-hybrid-worker") => {
            if arguments.next().is_some() {
                return Err("--phase8-hybrid-worker accepts no command-line arguments".into());
            }
            Ok(RuntimeCommand::Phase8HybridWorker)
        }
        Some("--m3-hybrid-server") => {
            let server_directory = arguments.next().ok_or_else(|| {
                "--m3-hybrid-server requires an installed Fabric server directory".to_string()
            })?;
            let max_active_sessions = arguments
                .next()
                .ok_or_else(|| {
                    "--m3-hybrid-server requires an explicit maximum active-session count (1-16)"
                        .to_string()
                })?
                .into_string()
                .map_err(|_| "M3 maximum active-session count must be UTF-8".to_string())?;
            let mut offline_loopback = false;
            let mut rust_player_action_once = false;
            let mut rust_player_action_repeat = false;
            let mut rust_player_action_repeat_with_fabric_after = false;
            let mut recover_missing_checkpoint_as_java = false;
            for argument in arguments {
                let argument = argument
                    .into_string()
                    .map_err(|_| "M3 Hybrid server options must be UTF-8".to_string())?;
                let enabled = match argument.as_str() {
                    "--offline-loopback" => &mut offline_loopback,
                    "--rust-player-action-once" => &mut rust_player_action_once,
                    "--rust-player-action-repeat" => &mut rust_player_action_repeat,
                    "--rust-player-action-repeat-with-fabric-after" => {
                        &mut rust_player_action_repeat_with_fabric_after
                    }
                    "--recover-missing-checkpoint-as-java" => {
                        &mut recover_missing_checkpoint_as_java
                    }
                    _ => {
                        return Err(format!(
                            "--m3-hybrid-server has an unsupported option {argument:?}"
                        ));
                    }
                };
                if std::mem::replace(enabled, true) {
                    return Err(format!("--m3-hybrid-server option {argument} was repeated"));
                }
            }
            if (rust_player_action_once as u8
                + rust_player_action_repeat as u8
                + rust_player_action_repeat_with_fabric_after as u8)
                > 1
            {
                return Err(
                    "--rust-player-action-once, --rust-player-action-repeat, and --rust-player-action-repeat-with-fabric-after are mutually exclusive"
                        .into(),
                );
            }
            if rust_player_action_repeat && !offline_loopback {
                return Err(
                    "--rust-player-action-repeat requires --offline-loopback".into(),
                );
            }
            if rust_player_action_repeat_with_fabric_after && !offline_loopback {
                return Err(
                    "--rust-player-action-repeat-with-fabric-after requires --offline-loopback"
                        .into(),
                );
            }
            if recover_missing_checkpoint_as_java
                && !(rust_player_action_repeat || rust_player_action_repeat_with_fabric_after)
            {
                return Err(
                    "--recover-missing-checkpoint-as-java requires an offline-loopback repeat action profile"
                        .into(),
                );
            }
            let max_active_sessions = max_active_sessions.parse::<usize>().map_err(|error| {
                format!("invalid M3 maximum active-session count: {error}")
            })?;
            if !(1..=16).contains(&max_active_sessions) {
                return Err("M3 maximum active-session count must be between 1 and 16".into());
            }
            reject_installed_m3_jvm_settings()?;
            Ok(RuntimeCommand::M3HybridServer {
                server_directory: std::path::PathBuf::from(server_directory),
                max_active_sessions,
                offline_loopback,
                rust_player_action_once,
                rust_player_action_repeat,
                rust_player_action_repeat_with_fabric_after,
                recover_missing_checkpoint_as_java,
            })
        }
        Some("--m3-player-session")
        | Some("--m3-player-session-concurrent")
        | Some("--m3-player-session-online")
        | Some("--m3-player-action-online-smoke")
        | Some("--m3-player-action-online-durable-smoke")
        | Some("--m3-player-action-online-durable-fabric-callback-smoke")
        | Some("--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke")
        | Some("--m3-player-action-offline-durable-fabric-callback-after-travel-smoke")
        | Some("--m3-player-action-online-durable-inventory-callback-smoke")
        | Some("--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke")
        | Some("--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke")
        | Some("--m3-player-action-offline-durable-inventory-callback-smoke")
        | Some("--m3-player-action-offline-durable-sequential-smoke")
        | Some("--m3-player-action-offline-durable-java-fallback-smoke")
        | Some("--m3-player-action-offline-durable-stone-placement-smoke")
        | Some("--m3-player-action-offline-durable-stone-placement-after-playerdata-force-crash-smoke")
        | Some("--m3-player-action-offline-stone-durable-recovery-smoke-reload")
        | Some("--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload")
        | Some("--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload")
        | Some("--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke")
        | Some("--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke")
        | Some("--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke")
        | Some("--m3-player-inventory-callback-online-smoke")
        | Some("--m3-player-action-online-smoke-reload")
        | Some("--m3-player-action-online-air-durable-recovery-smoke-reload")
        | Some("--m3-player-action-online-glass-smoke-reload")
        | Some("--m3-player-action-online-gold-smoke-reload")
        | Some("--m3-player-action-online-gold-durable-recovery-smoke-reload")
        | Some("--m3-player-action-offline-end-gold-durable-recovery-smoke-reload")
        | Some("--m3-player-inventory-callback-online-smoke-reload")
        | Some("--m3-player-inventory-callback-online-durable-recovery-smoke-reload")
        | Some("--m3-player-inventory-callback-offline-durable-recovery-smoke-reload")
        | Some("--m3-player-action-glass-durable-recovery-smoke-reload")
        | Some("--m3-player-action-java-owner-gold-durable-recovery-smoke-reload")
        | Some("--m3-player-action-smoke")
        | Some("--m3-player-action-reconnect-smoke")
        | Some("--m3-player-action-smoke-reload")
        | Some("--m3-player-action-smoke-reload-air-readback")
        | Some("--m3-player-action-smoke-reload-glass")
        | Some("--m3-player-action-smoke-reload-glass-readback")
        | Some("--m3-player-action-smoke-prepare-glass")
        | Some("--m3-player-inventory-callback-smoke")
        | Some("--m3-player-inventory-callback-off-thread-fault")
        | Some("--m3-player-inventory-callback-post-ack-replay-fault")
        | Some("--m3-player-inventory-callback-smoke-reload") => {
            let mode = match option.to_str() {
                Some("--m3-player-session") => M3InstalledPlayerSessionMode::TransportOnly,
                Some("--m3-player-session-concurrent") => {
                    M3InstalledPlayerSessionMode::ConcurrentTransportOnly
                }
                Some("--m3-player-session-online") => {
                    M3InstalledPlayerSessionMode::OnlineTransportOnly
                }
                Some("--m3-player-action-online-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineGlassBreak
                }
                Some("--m3-player-action-online-durable-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
                }
                Some("--m3-player-action-online-durable-fabric-callback-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
                }
                Some("--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
                }
                Some("--m3-player-action-offline-durable-fabric-callback-after-travel-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
                }
                Some("--m3-player-inventory-callback-online-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineInventoryCallback
                }
                Some("--m3-player-action-online-durable-inventory-callback-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
                }
                Some("--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
                }
                Some("--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke") => {
                    M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
                }
                Some("--m3-player-action-offline-durable-inventory-callback-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
                }
                Some("--m3-player-action-offline-durable-sequential-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
                }
                Some("--m3-player-action-offline-durable-java-fallback-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak
                }
                Some("--m3-player-action-offline-durable-stone-placement-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableStonePlacement {
                        support_position: (0, 0, 0),
                    }
                }
                Some("--m3-player-action-offline-durable-stone-placement-after-playerdata-force-crash-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash {
                        support_position: (0, 0, 0),
                    }
                }
                Some("--m3-player-action-offline-stone-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-stone-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-stone-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-offline-stone-durable-recovery-smoke-reload accepts one server directory and one saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload accepts one server directory and one saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure
                }
                Some("--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection
                }
                Some("--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke") => {
                    M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash
                }
                Some("--m3-player-action-online-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-online-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedAir {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-online-air-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-air-durable-recovery-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-air-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-online-air-durable-recovery-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-online-glass-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-glass-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-glass-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-online-glass-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedGlass {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-online-gold-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-gold-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-gold-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-online-gold-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedGold {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-online-gold-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-gold-durable-recovery-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-online-gold-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-online-gold-durable-recovery-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-inventory-callback-online-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-online-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-online-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-inventory-callback-online-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-inventory-callback-online-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-online-durable-recovery-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-online-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-inventory-callback-online-durable-recovery-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-inventory-callback-offline-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-glass-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-glass-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-glass-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-glass-durable-recovery-smoke-reload accepts one server directory and one saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-offline-end-gold-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload requires the saved End block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-offline-end-gold-durable-recovery-smoke-reload accepts one server directory and one saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-java-owner-gold-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-java-owner-gold-durable-recovery-smoke-reload accepts one server directory and one saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload requires the primary saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err("--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload accepts one server directory and one primary saved block position".into());
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-smoke") => M3InstalledPlayerSessionMode::GlassBreak,
                Some("--m3-player-action-reconnect-smoke") => {
                    M3InstalledPlayerSessionMode::GlassBreakThenReconnect
                }
                Some("--m3-player-action-smoke-prepare-glass") => {
                    M3InstalledPlayerSessionMode::PrepareSavedGlass
                }
                Some("--m3-player-inventory-callback-smoke") => {
                    M3InstalledPlayerSessionMode::InventoryCallback
                }
                Some("--m3-player-inventory-callback-off-thread-fault") => {
                    M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault
                }
                Some("--m3-player-inventory-callback-post-ack-replay-fault") => {
                    M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault
                }
                Some("--m3-player-action-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedAir {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-smoke-reload-air-readback") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-air-readback requires an installed Fabric server directory".to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-air-readback requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-smoke-reload-air-readback accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-smoke-reload-glass") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-glass requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-glass requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-smoke-reload-glass accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedGlass {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-action-smoke-reload-glass-readback") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-glass-readback requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-action-smoke-reload-glass-readback requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-action-smoke-reload-glass-readback accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                Some("--m3-player-inventory-callback-smoke-reload") => {
                    let server_directory = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-smoke-reload requires an installed Fabric server directory"
                            .to_string()
                    })?;
                    let position = arguments.next().ok_or_else(|| {
                        "--m3-player-inventory-callback-smoke-reload requires the saved block position x,y,z".to_string()
                    })?;
                    if arguments.next().is_some() {
                        return Err(
                            "--m3-player-inventory-callback-smoke-reload accepts one server directory and one saved block position".into(),
                        );
                    }
                    reject_installed_m3_jvm_settings()?;
                    return Ok(RuntimeCommand::M3InstalledPlayerSession {
                        server_directory: std::path::PathBuf::from(server_directory),
                        mode: M3InstalledPlayerSessionMode::VerifySavedAirAndInventory {
                            position: parse_m3_player_action_position(&position)?,
                        },
                    });
                }
                _ => unreachable!("the match arm lists every installed M3 profile command"),
            };
            let server_directory = arguments.next().ok_or_else(|| {
                "installed M3 player-session profiles require an installed Fabric server directory"
                    .to_string()
            })?;
            let mode = match mode {
                M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. }
                | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. } => {
                    let position = arguments.next().ok_or_else(|| {
                        "offline durable Stone placement requires the Glass support position x,y,z".to_string()
                    })?;
                    let support_position = parse_m3_player_action_position(&position)?;
                    match mode {
                        M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. } => {
                            M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { support_position }
                        }
                        M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. } => {
                            M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { support_position }
                        }
                        _ => unreachable!(),
                    }
                }
                mode => mode,
            };
            if arguments.next().is_some() {
                return Err(
                    "installed M3 player-session profiles accept exactly one installed Fabric server directory"
                        .into(),
                );
            }
            reject_installed_m3_jvm_settings()?;
            Ok(RuntimeCommand::M3InstalledPlayerSession {
                server_directory: std::path::PathBuf::from(server_directory),
                mode,
            })
        }
        _ => Err(format!(
            "unknown runtime argument {}; expected `--select-launch <launch config or server directory>`, `--m3-hybrid-server <installed Fabric server directory> <1-16 active sessions> [--offline-loopback] [--rust-player-action-once | --rust-player-action-repeat | --rust-player-action-repeat-with-fabric-after] [--recover-missing-checkpoint-as-java]`, `--m3-player-session <installed Fabric server directory>`, `--m3-player-session-online <installed Fabric server directory>`, `--m3-player-action-online-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-fabric-callback-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-inventory-callback-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke <isolated M3 smoke fixture>`, `--m3-player-action-offline-durable-inventory-callback-smoke <isolated M3 smoke fixture>`, `--m3-player-action-offline-durable-sequential-smoke <isolated M3 smoke fixture>`, `--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload <installed M3 smoke fixture> <primary x,y,z>`, `--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke <isolated M3 smoke fixture>`, `--m3-player-action-online-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-online-air-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-online-glass-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-online-gold-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-online-gold-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-offline-end-gold-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-inventory-callback-online-smoke <isolated M3 smoke fixture>`, `--m3-player-inventory-callback-online-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-inventory-callback-online-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-inventory-callback-offline-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-glass-durable-recovery-smoke-reload <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-smoke <isolated M3 smoke fixture>`, `--m3-player-action-reconnect-smoke <isolated M3 smoke fixture>`, `--m3-player-action-smoke-prepare-glass <isolated M3 smoke fixture>`, `--m3-player-action-smoke-reload <isolated M3 smoke fixture> <x,y,z>`, `--m3-player-action-smoke-reload-air-readback <installed M3 smoke fixture> <x,y,z>`, `--m3-player-action-smoke-reload-glass <isolated M3 smoke fixture> <x,y,z>`, `--m3-player-action-smoke-reload-glass-readback <installed M3 smoke fixture> <x,y,z>`, `--m3-player-inventory-callback-smoke <isolated M3 smoke fixture>`, `--m3-player-inventory-callback-off-thread-fault <isolated M3 smoke fixture>`, `--m3-player-inventory-callback-post-ack-replay-fault <isolated M3 smoke fixture>`, `--m3-player-inventory-callback-smoke-reload <isolated M3 smoke fixture> <x,y,z>`, `--phase8-promotion-smoke`, or the authenticated internal worker entry",
            option.to_string_lossy()
        )),
    }
}

fn reject_installed_m3_jvm_settings() -> Result<(), String> {
    if env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG").is_some()
        || env::var_os("RS_FABRIC_PHASE4_MODE").is_some()
        || env::var_os("RS_FABRIC_JVM_CALLBACK_JAR").is_some()
    {
        return Err(
            "installed M3 player-session profiles cannot be combined with Phase 4 or standalone JVM callback settings"
                .into(),
        );
    }
    Ok(())
}

fn parse_m3_player_action_position(argument: &std::ffi::OsStr) -> Result<(i32, i32, i32), String> {
    let position = argument
        .to_str()
        .ok_or_else(|| "M3 saved block position must be valid UTF-8".to_string())?;
    let coordinates = position
        .split(',')
        .map(str::parse::<i32>)
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| {
            "M3 saved block position must contain three signed integers x,y,z".to_string()
        })?;
    let [x, y, z] = coordinates.as_slice() else {
        return Err("M3 saved block position must contain exactly three coordinates x,y,z".into());
    };
    Ok((*x, *y, *z))
}

#[cfg(feature = "jvm-callback")]
fn require_m3_action_smoke_fixture(server_directory: &std::path::Path) -> Result<(), String> {
    let directory_metadata = std::fs::symlink_metadata(server_directory).map_err(|error| {
        format!("M3 world-action smoke requires its isolated fixture directory: {error}")
    })?;
    if directory_metadata.file_type().is_symlink() || !directory_metadata.is_dir() {
        return Err("M3 world-action smoke refuses a symlink or non-directory fixture".into());
    }
    let marker_path = server_directory.join(M3_ACTION_SMOKE_FIXTURE_MARKER);
    let marker_metadata = std::fs::symlink_metadata(&marker_path).map_err(|error| {
        format!(
            "M3 world-action smoke requires its owned-fixture marker {}: {error}",
            marker_path.display()
        )
    })?;
    if marker_metadata.file_type().is_symlink() || !marker_metadata.is_file() {
        return Err("M3 world-action smoke fixture marker is not a regular file".into());
    }
    let marker_content = std::fs::read_to_string(&marker_path)
        .map_err(|error| format!("cannot read M3 world-action fixture marker: {error}"))?;
    if marker_content != M3_ACTION_SMOKE_FIXTURE_MARKER_CONTENT {
        return Err(
            "M3 world-action smoke fixture marker is not an exact regular owned-fixture marker"
                .into(),
        );
    }
    Ok(())
}

#[cfg(feature = "jvm-callback")]
type OptionalJavaCallback = Option<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>;

#[cfg(feature = "jvm-callback")]
fn start_optional_java_runtime(
    command: &RuntimeCommand,
) -> Result<(OptionalJavaCallback, Option<Phase4SmokeHarness>), String> {
    if let RuntimeCommand::M3HybridServer {
        server_directory,
        rust_player_action_once,
        rust_player_action_repeat,
        rust_player_action_repeat_with_fabric_after,
        recover_missing_checkpoint_as_java,
        ..
    } = command
    {
        let rust_player_action_repeat_any =
            *rust_player_action_repeat || *rust_player_action_repeat_with_fabric_after;
        let runtime = rs_fabric_runtime::java_bridge::JavaCallbackRuntime::start_m3_player_session_installed_fabric(
            server_directory,
            true,
            *rust_player_action_once || rust_player_action_repeat_any,
            false,
            false,
            false,
            false,
            false,
            false,
            None,
            rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Air,
            false,
            *rust_player_action_once || rust_player_action_repeat_any,
            true,
            *rust_player_action_repeat_with_fabric_after,
            false,
            None,
            false,
            false,
            false,
            false,
            rust_player_action_repeat_any,
            *rust_player_action_repeat_with_fabric_after,
            *recover_missing_checkpoint_as_java,
        )?;
        return Ok((Some(runtime), None));
    }

    if let RuntimeCommand::M3InstalledPlayerSession {
        server_directory,
        mode,
    } = command
    {
        let player_action_transaction_probe = matches!(
            *mode,
            M3InstalledPlayerSessionMode::GlassBreak
                | M3InstalledPlayerSessionMode::OnlineGlassBreak
                | M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
                | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
                | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
                | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
                | M3InstalledPlayerSessionMode::OnlineInventoryCallback
                | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
                | M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
                | M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak
                | M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. }
                | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. }
                | M3InstalledPlayerSessionMode::GlassBreakThenReconnect
                | M3InstalledPlayerSessionMode::InventoryCallback
                | M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault
                | M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault
        );
        let player_inventory_callback_probe = matches!(
            *mode,
            M3InstalledPlayerSessionMode::InventoryCallback
                | M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault
                | M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault
                | M3InstalledPlayerSessionMode::OnlineInventoryCallback
                | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
                | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
                | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash
                | M3InstalledPlayerSessionMode::VerifySavedAirAndInventory { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery { .. }
        );
        let player_inventory_callback_off_thread_fault = matches!(
            *mode,
            M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault
                | M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault
        );
        let player_persistence_verify_empty = matches!(
            *mode,
            M3InstalledPlayerSessionMode::PrepareSavedGlass
                | M3InstalledPlayerSessionMode::VerifySavedGlass { .. }
                | M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { .. }
                | M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. }
        );
        let player_persistence_verify_stone = matches!(
            *mode,
            M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery { .. }
        );
        let player_action_target_prepare =
            matches!(*mode, M3InstalledPlayerSessionMode::PrepareSavedGlass);
        let player_inventory_callback_reload = matches!(
            *mode,
            M3InstalledPlayerSessionMode::VerifySavedAirAndInventory { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. }
                | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. }
                | M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery { .. }
        );
        let durable_player_action_startup_recovery =
            m3_installed_profile_requires_durable_player_action_startup_recovery(*mode);
        let player_action_reload_expectation = match *mode {
            M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Gold
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Gold
            }
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Gold
            }
            M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::GoldReadbackOnly
            }
            M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::AirReadbackOnly
            }
            M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::GlassReadbackOnly
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::GlassReadbackOnly
            }
            M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery {
                ..
            } => rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::AirReadbackOnly,
            M3InstalledPlayerSessionMode::VerifySavedGlass { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Glass
            }
            M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Glass
            }
            M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { .. } => {
                rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Stone
            }
            _ => rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Air,
        };
        let player_fabric_mod_mutation_probe = matches!(
            *mode,
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
                | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
                | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
        );
        let player_fabric_callback_after_write_crash = matches!(
            *mode,
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
        );
        let playerdata_after_force_before_region_crash = matches!(
            *mode,
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
                | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash
                | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. }
        );
        let playerdata_after_vanilla_backup_crash = matches!(
            *mode,
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
        );
        let java_online_mode = m3_installed_profile_java_online_mode(*mode);
        let reload_position = match *mode {
            M3InstalledPlayerSessionMode::VerifySavedAir { position }
            | M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly { position }
            | M3InstalledPlayerSessionMode::VerifySavedGlass { position }
            | M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { position }
            | M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { position }
            | M3InstalledPlayerSessionMode::VerifySavedAirAndInventory { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAir { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery {
                position,
            }
            | M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                position,
            }
            | M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery {
                position,
            }
            | M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { position }
            | M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { position }
            | M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { position }
            | M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGold { position }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { position } => {
                Some(position)
            }
            _ => None,
        };
        let player_action_seed_position = match *mode {
            M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { support_position }
            | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { support_position } => {
                Some(support_position)
            }
            _ => None,
        };
        let profile_name = match *mode {
            M3InstalledPlayerSessionMode::TransportOnly => "transport-only",
            M3InstalledPlayerSessionMode::ConcurrentTransportOnly => "concurrent-transport-only",
            M3InstalledPlayerSessionMode::OnlineTransportOnly => {
                "online-authenticated-transport-only"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAir { .. } => {
                "online-authenticated-transport-only"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. } => {
                "online-authenticated-air-durable-recovery"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. } => {
                "online-authenticated-transport-only"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. } => {
                "online-authenticated-gold-durable-recovery"
            }
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. } => {
                "offline-end-gold-durable-recovery"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. } => {
                "online-authenticated-saved-air-and-player-inventory-readback"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. } => {
                "online-authenticated-durable-callback-recovery"
            }
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback => {
                "offline-durable-fabric-inventory-callback-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak => {
                "offline-durable-sequential-two-cell-glass-break-with-rust-receipts"
            }
            M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak => {
                "offline-durable-glass-callback-java-gold-fallback-break-with-rust-receipts"
            }
            M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. } => {
                "offline-durable-single-stone-placement-with-rust-receipts"
            }
            M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. } => {
                "offline-durable-stone-placement-playerdata-force-before-region-crash"
            }
            M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery { .. } => {
                "offline-durable-stone-placement-pre-region-crash-recovery"
            }
            M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { .. } => {
                "offline-stone-placement-durable-recovery"
            }
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure => {
                "offline-playerdata-file-force-failure"
            }
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection => {
                "offline-playerdata-readback-receipt-rejection"
            }
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash => {
                "offline-playerdata-force-before-region-force-crash"
            }
            M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery { .. } => {
                "offline-durable-callback-recovery"
            }
            M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { .. } => {
                "offline-playerdata-force-durable-recovery"
            }
            M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { .. } => {
                "offline-java-owner-gold-durable-recovery"
            }
            M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { .. } => {
                "offline-sequential-two-cell-durable-recovery"
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. } => {
                "online-authenticated-transport-only"
            }
            M3InstalledPlayerSessionMode::OnlineGlassBreak => {
                "online-authenticated-one-glass-break-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OnlineDurableGlassBreak => {
                "online-authenticated-durable-one-glass-break-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak => {
                "online-authenticated-durable-fabric-callback-glass-break-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel => {
                "offline-durable-fabric-block-callback-after-dimension-travel-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash => {
                "online-authenticated-durable-fabric-callback-after-write-crash"
            }
            M3InstalledPlayerSessionMode::OnlineInventoryCallback => {
                "online-authenticated-fabric-inventory-callback-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback => {
                "online-authenticated-durable-fabric-inventory-callback-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash => {
                "online-authenticated-playerdata-force-before-region-force-crash"
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash => {
                "online-authenticated-vanilla-playerdata-backup-before-install-crash"
            }
            M3InstalledPlayerSessionMode::PrepareSavedGlass => {
                "prepare-saved-glass-and-empty-inventory"
            }
            M3InstalledPlayerSessionMode::GlassBreak => "one-glass-break-with-rust-receipt",
            M3InstalledPlayerSessionMode::GlassBreakThenReconnect => {
                "glass-break-then-same-player-reconnect"
            }
            M3InstalledPlayerSessionMode::InventoryCallback => {
                "one-fabric-inventory-callback-with-rust-receipt"
            }
            M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault => {
                "off-thread-fabric-inventory-callback-rejection"
            }
            M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault => {
                "post-ack-deferred-replay-fabric-inventory-callback-rejection"
            }
            M3InstalledPlayerSessionMode::VerifySavedAir { .. } => "saved-air-readback",
            M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly { .. } => {
                "saved-air-readback-only"
            }
            M3InstalledPlayerSessionMode::VerifySavedGlass { .. } => "saved-glass-readback",
            M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { .. } => {
                "saved-glass-readback-only"
            }
            M3InstalledPlayerSessionMode::VerifySavedAirAndInventory { .. } => {
                "saved-air-and-player-inventory-readback"
            }
        };
        let runtime = rs_fabric_runtime::java_bridge::JavaCallbackRuntime::
            start_m3_player_session_installed_fabric(
                server_directory,
                java_online_mode,
                player_action_transaction_probe,
                player_inventory_callback_probe,
                player_inventory_callback_off_thread_fault,
                *mode == M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault,
                player_persistence_verify_empty,
                player_persistence_verify_stone,
                player_action_target_prepare,
                reload_position,
                player_action_reload_expectation,
                player_inventory_callback_reload,
                m3_installed_profile_uses_durable_player_action_commit(*mode),
                false,
                player_fabric_mod_mutation_probe,
                matches!(
                    *mode,
                    M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. }
                        | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. }
                ),
                player_action_seed_position,
                player_fabric_callback_after_write_crash,
                playerdata_after_force_before_region_crash,
                playerdata_after_vanilla_backup_crash,
                durable_player_action_startup_recovery,
                false,
                false,
                false,
            )?;
        println!(
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller authority=one-leased-world owner=java transport=Rust profile={profile_name}"
        );
        return Ok((Some(runtime), None));
    }
    let phase8_promotion_worker =
        env::var("RS_FABRIC_PHASE8_PROMOTION_WORKER").as_deref() == Ok("1");
    let embedded_config = env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG");
    let callback_jar = env::var_os("RS_FABRIC_JVM_CALLBACK_JAR");
    if embedded_config.is_some() && callback_jar.is_some() {
        return Err(
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG and RS_FABRIC_JVM_CALLBACK_JAR are mutually exclusive"
                .into(),
        );
    }

    if let Some(config_path) = embedded_config {
        let mode = match env::var("RS_FABRIC_PHASE4_MODE").as_deref() {
            Ok("noop") => Phase4SmokeMode::Noop,
            Ok("tick") => Phase4SmokeMode::Tick,
            Ok("phase5") => Phase4SmokeMode::Phase5,
            Ok("phase6") => Phase4SmokeMode::Phase6,
            Ok("phase7") => Phase4SmokeMode::Phase7,
            Ok("phase10") => Phase4SmokeMode::Phase10,
            Ok("phase8-guard") => Phase4SmokeMode::Phase8RuntimeGuard,
            Ok("m3-tick-gate") => Phase4SmokeMode::M3TickGate,
            Ok("m3-tick-gate-deny") => Phase4SmokeMode::M3TickGateDeny,
            Ok("m3-startup-authority") => Phase4SmokeMode::M3StartupAuthority,
            Ok("m3-startup-authority-rejection") => Phase4SmokeMode::M3StartupAuthorityRejection,
            Ok("m3-rust-world-time") => Phase4SmokeMode::M3RustWorldTime,
            Ok("m3-rust-world-time-finish-failure") => {
                Phase4SmokeMode::M3RustWorldTimeFinishFailure
            }
            Ok("m3-rust-player-session") => Phase4SmokeMode::M3RustPlayerSession,
            Ok(mode) => {
                return Err(format!(
                    "unknown RS_FABRIC_PHASE4_MODE {mode:?}; expected `noop`, `tick`, `phase5`, `phase6`, `phase7`, `phase10`, `phase8-guard`, `m3-tick-gate`, `m3-tick-gate-deny`, `m3-startup-authority`, `m3-startup-authority-rejection`, or an M3 player/world-time mode"
                ));
            }
            Err(_) => {
                return Err("RS_FABRIC_PHASE4_MODE is required for an embedded Fabric run".into())
            }
        };
        if phase8_promotion_worker && mode != Phase4SmokeMode::Phase8RuntimeGuard {
            return Err("Phase 8 promotion worker requires the phase8-guard runtime mode".into());
        }
        let m3_java_world_authority = parse_m3_java_world_authority(
            env::var("RS_FABRIC_M3_JAVA_WORLD_AUTHORITY")
                .ok()
                .as_deref(),
            mode.is_m3_tick_gate(),
        )?;
        let m3_rust_world_time = parse_m3_rust_world_time(
            env::var("RS_FABRIC_M3_RUST_WORLD_TIME").ok().as_deref(),
            mode.is_m3_tick_gate(),
            m3_java_world_authority,
        )?;
        let m3_rust_world_time_state_divergence = parse_m3_rust_world_time_state_divergence(
            env::var(M3_WORLD_TIME_STATE_DIVERGENCE_ENV).ok().as_deref(),
            mode,
            m3_rust_world_time,
        )?;
        let game_directory = env::var_os("RS_FABRIC_GAME_DIRECTORY").map(std::path::PathBuf::from);
        let java_callback =
            rs_fabric_runtime::java_bridge::JavaCallbackRuntime::start_embedded_fabric(
                &std::path::PathBuf::from(config_path),
                game_directory.as_deref(),
                rs_fabric_runtime::java_bridge::EmbeddedFabricProbes {
                    tick_dispatch: mode.uses_tick_dispatch(),
                    phase5: matches!(
                        mode,
                        Phase4SmokeMode::Phase5 | Phase4SmokeMode::Phase6 | Phase4SmokeMode::Phase7
                    ),
                    phase6: mode == Phase4SmokeMode::Phase6,
                    phase7: mode == Phase4SmokeMode::Phase7,
                    phase10: mode == Phase4SmokeMode::Phase10,
                    phase8_world_state: mode == Phase4SmokeMode::Phase8RuntimeGuard,
                    phase8_runtime_requirement: mode == Phase4SmokeMode::Phase8RuntimeGuard,
                    phase8_promotion: mode == Phase4SmokeMode::Phase8RuntimeGuard
                        && phase8_promotion_worker,
                    m3_tick_gate: mode.is_m3_tick_gate(),
                    m3_startup_authority: mode.requires_m3_startup_authority(),
                    m3_java_world_authority,
                    m3_rust_world_time,
                    m3_persistent_server_rust_world_time: false,
                    m3_persistent_server_rust_world_time_requested: false,
                    m3_rust_world_time_state_divergence,
                    m3_rust_world_time_finish_failure: mode
                        == Phase4SmokeMode::M3RustWorldTimeFinishFailure,
                    m3_player_session_runtime: false,
                    m3_player_action_transaction_probe: false,
                    m3_player_inventory_callback_probe: false,
                    m3_player_inventory_callback_off_thread_fault: false,
                    m3_player_inventory_callback_post_ack_replay_fault: false,
                    m3_player_inventory_callback_reload: false,
                    m3_player_persistence_verify_empty: false,
                    m3_player_persistence_verify_stone: false,
                    m3_player_action_target_prepare: false,
                    m3_player_action_reload_expectation:
                        rs_fabric_runtime::java_bridge::M3PlayerActionReloadExpectation::Air,
                    m3_player_action_reload_position: None,
                    m3_player_action_durable_commit: false,
                    m3_player_action_durable_commit_recovery: false,
                    m3_player_action_repeat: false,
                    m3_player_action_repeat_known_fabric_after: false,
                    m3_recover_missing_checkpoint_as_java: false,
                    m3_region_write_delay_probe: false,
                    m3_rust_player_action_mutation: false,
                    m3_player_fabric_mod_mutation: false,
                },
            )?;
        println!("RS_FABRIC_PHASE4_JVM_STARTED mode={}", mode.as_str());
        return Ok((
            Some(java_callback),
            Some(Phase4SmokeHarness::new(
                mode,
                m3_java_world_authority,
                m3_rust_world_time_state_divergence,
            )),
        ));
    }

    let Some(callback_jar) = callback_jar else {
        return Ok((None, None));
    };

    let callback_jar = std::path::PathBuf::from(callback_jar);
    let payload = "from-rust-server-雪🚀";
    let runtime = rs_fabric_runtime::java_bridge::JavaCallbackRuntime::start(&callback_jar)?;
    let response = runtime.invoke_once(payload)?;
    let expected = format!("17|jvm-callback:{payload}");
    if response != expected {
        return Err(format!(
            "expected Java 17 callback response {expected:?}, received {response:?}"
        ));
    }
    println!("RS_FABRIC_PHASE3_JVM_CALLBACK_OK response={response}");
    Ok((Some(runtime), None))
}

#[cfg(not(feature = "jvm-callback"))]
fn reject_jvm_options_without_feature() -> Result<(), String> {
    if env::var_os("RS_FABRIC_JVM_CALLBACK_JAR").is_some()
        || env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG").is_some()
        || env::var_os("RS_FABRIC_M3_JAVA_WORLD_AUTHORITY").is_some()
        || env::var_os("RS_FABRIC_M3_RUST_WORLD_TIME").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_FINISH_FAILURE_SEQUENCE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_SCHEDULE_WORLD_TIME_FAILURE_EVENT_SEQUENCE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_DISCONNECT_SAVE_SEQUENCE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_VERIFY_FAILURE_BLOCK_AIR").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS").is_some()
        || env::var_os("RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT").is_some()
    {
        Err("JVM runtime variables require the `jvm-callback` Cargo feature".into())
    } else {
        Ok(())
    }
}

#[cfg(feature = "jvm-callback")]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase4SmokeMode {
    Noop,
    Tick,
    Phase5,
    Phase6,
    Phase7,
    Phase10,
    Phase8RuntimeGuard,
    M3TickGate,
    M3TickGateDeny,
    M3StartupAuthority,
    M3StartupAuthorityRejection,
    M3RustWorldTime,
    M3RustWorldTimeFinishFailure,
    M3RustPlayerSession,
}

#[cfg(feature = "jvm-callback")]
impl Phase4SmokeMode {
    fn as_str(self) -> &'static str {
        match self {
            Self::Noop => "noop",
            Self::Tick => "tick",
            Self::Phase5 => "phase5",
            Self::Phase6 => "phase6",
            Self::Phase7 => "phase7",
            Self::Phase10 => "phase10",
            Self::Phase8RuntimeGuard => "phase8-guard",
            Self::M3TickGate => "m3-tick-gate",
            Self::M3TickGateDeny => "m3-tick-gate-deny",
            Self::M3StartupAuthority => "m3-startup-authority",
            Self::M3StartupAuthorityRejection => "m3-startup-authority-rejection",
            Self::M3RustWorldTime => "m3-rust-world-time",
            Self::M3RustWorldTimeFinishFailure => "m3-rust-world-time-finish-failure",
            Self::M3RustPlayerSession => "m3-rust-player-session",
        }
    }

    fn uses_tick_dispatch(self) -> bool {
        matches!(
            self,
            Self::Tick
                | Self::Phase5
                | Self::Phase6
                | Self::Phase7
                | Self::Phase10
                | Self::Phase8RuntimeGuard
        )
    }

    fn is_m3_tick_gate(self) -> bool {
        matches!(
            self,
            Self::M3TickGate
                | Self::M3TickGateDeny
                | Self::M3RustWorldTime
                | Self::M3RustWorldTimeFinishFailure
                | Self::M3RustPlayerSession
        )
    }

    fn requires_m3_startup_authority(self) -> bool {
        self.is_m3_tick_gate()
            || matches!(
                self,
                Self::M3StartupAuthority | Self::M3StartupAuthorityRejection
            )
    }

    fn uses_bevy_tick_gate(self) -> bool {
        matches!(
            self,
            Self::M3TickGate
                | Self::M3TickGateDeny
                | Self::M3RustWorldTime
                | Self::M3RustWorldTimeFinishFailure
        )
    }
}

#[cfg(feature = "jvm-callback")]
fn m3_tick_gate_requires_world_commit_receipt(
    mode: Phase4SmokeMode,
    m3_java_world_authority: bool,
) -> bool {
    mode == Phase4SmokeMode::M3TickGate && !m3_java_world_authority
}

#[cfg(feature = "jvm-callback")]
#[derive(bevy_ecs::prelude::Resource)]
struct M3BevyTickGateHarness {
    mode: Phase4SmokeMode,
    m3_java_world_authority: bool,
    m3_rust_world_time_state_divergence: bool,
    started_at: Instant,
    rust_tick_clock: rs_fabric_runtime::tick_authority::RustTickPermitScheduler,
    protocol_gate: Option<PathBuf>,
    ready_reported: bool,
    stop_requested: bool,
    clock_pause: Option<(u64, u64, Instant)>,
    clock_pause_verified: bool,
    bevy_updates: u64,
    complete: bool,
}

#[cfg(feature = "jvm-callback")]
impl M3BevyTickGateHarness {
    fn new(
        mode: Phase4SmokeMode,
        m3_java_world_authority: bool,
        m3_rust_world_time_state_divergence: bool,
    ) -> Self {
        assert!(mode.uses_bevy_tick_gate());
        Self {
            mode,
            m3_java_world_authority,
            m3_rust_world_time_state_divergence,
            started_at: Instant::now(),
            rust_tick_clock: rs_fabric_runtime::tick_authority::RustTickPermitScheduler::default(),
            protocol_gate: env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE").map(PathBuf::from),
            ready_reported: false,
            stop_requested: false,
            clock_pause: None,
            clock_pause_verified: false,
            bevy_updates: 0,
            complete: false,
        }
    }
}

#[cfg(feature = "jvm-callback")]
fn drive_m3_bevy_tick_gate(
    _java_bridge_main_thread: bevy_ecs::prelude::NonSend<JavaBridgeMainThread>,
    runtime: bevy_ecs::prelude::Res<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>,
    mut harness: bevy_ecs::prelude::ResMut<M3BevyTickGateHarness>,
    mut app_exit: bevy_ecs::prelude::EventWriter<AppExit>,
) {
    const REQUIRED_ACKNOWLEDGED_TICKS: u64 = 40;
    const CLOCK_PAUSE_AFTER_ACKS: u64 = 10;
    const CLOCK_PAUSE_DURATION: Duration = Duration::from_millis(250);

    if harness.complete {
        return;
    }
    harness.bevy_updates = harness.bevy_updates.saturating_add(1);

    if let Some(failure) = runtime.phase4_failure() {
        if runtime.phase4_server_stop_pending() {
            return;
        }
        if !m3_tick_gate_failure_is_expected(
            harness.mode,
            &failure,
            harness.m3_rust_world_time_state_divergence,
        ) {
            phase4_smoke_failure(format!("M3 JNI callback failed: {failure}"));
        }
    }

    let deny_grant = harness.mode == Phase4SmokeMode::M3TickGateDeny;
    if runtime.phase4_server_started() && !deny_grant {
        let acknowledged = runtime
            .m3_tick_gate_acknowledged_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        let granted = runtime
            .m3_tick_gate_granted_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        if !harness.clock_pause_verified
            && harness.clock_pause.is_none()
            && granted >= CLOCK_PAUSE_AFTER_ACKS
            && granted == acknowledged
        {
            let clock_opportunities = harness.rust_tick_clock.issued_opportunities();
            if clock_opportunities != granted {
                phase4_smoke_failure(format!(
                    "Rust tick clock and permit grant counts diverged before pause: opportunities={clock_opportunities}, grants={granted}"
                ));
            }
            let deadline = Instant::now() + CLOCK_PAUSE_DURATION;
            harness.clock_pause = Some((granted, clock_opportunities, deadline));
            println!(
                "RS_FABRIC_M3_RUST_TICK_CLOCK_PAUSE_BEGIN boundary={granted} duration_ms={}",
                CLOCK_PAUSE_DURATION.as_millis()
            );
        }

        if let Some((boundary, opportunities_at_pause, deadline)) = harness.clock_pause {
            if Instant::now() < deadline {
                return;
            }
            let grants_during_pause = runtime
                .m3_tick_gate_granted_ticks()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            let acknowledgements_during_pause = runtime
                .m3_tick_gate_acknowledged_ticks()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            let opportunities_during_pause = harness.rust_tick_clock.issued_opportunities();
            if grants_during_pause != boundary
                || acknowledgements_during_pause != boundary
                || opportunities_during_pause != opportunities_at_pause
            {
                phase4_smoke_failure(format!(
                    "Minecraft tick clock or world advanced while Rust tick authority was paused: boundary={boundary}, grants={grants_during_pause}, acknowledgements={acknowledgements_during_pause}, opportunities_before={opportunities_at_pause}, opportunities_during={opportunities_during_pause}"
                ));
            }
            println!(
                "RS_FABRIC_M3_RUST_TICK_CLOCK_PAUSE_CONFIRMED boundary={boundary} grants={grants_during_pause} java_acks={acknowledgements_during_pause} clock_opportunities={opportunities_during_pause}"
            );
            let elapsed = harness.started_at.elapsed();
            harness.rust_tick_clock.resume_after_pause(elapsed);
            harness.clock_pause = None;
            harness.clock_pause_verified = true;
        } else {
            // A late Java request receives one current opportunity, never
            // accumulated pulses from while the server was not waiting.
            let has_pending_request = runtime
                .m3_tick_gate_has_pending_request()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            let elapsed = harness.started_at.elapsed();
            if has_pending_request {
                if let Some(opportunity) = harness.rust_tick_clock.poll(elapsed) {
                    if !runtime
                        .m3_tick_gate_service_pending()
                        .unwrap_or_else(|error| phase4_smoke_failure(error))
                    {
                        phase4_smoke_failure(
                            "Rust tick opportunity had no matching pending Java request".into(),
                        );
                    }
                    let grant_completed_at = harness.started_at.elapsed();
                    if !harness
                        .rust_tick_clock
                        .record_granted_opportunity(opportunity, grant_completed_at)
                    {
                        phase4_smoke_failure(format!(
                            "Rust tick clock rejected completed opportunity {opportunity}"
                        ));
                    }
                }
            }
        }

        let acknowledged = runtime
            .m3_tick_gate_acknowledged_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        let granted = runtime
            .m3_tick_gate_granted_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        if acknowledged >= REQUIRED_ACKNOWLEDGED_TICKS
            && granted == acknowledged
            && harness.rust_tick_clock.issued_opportunities() == granted
            && harness.clock_pause_verified
            && !harness.ready_reported
        {
            let gate_failure = runtime
                .m3_tick_gate_failure()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            if gate_failure.is_some() {
                phase4_smoke_failure(format!(
                    "M3 coordinator failed before the ready boundary: {gate_failure:?}"
                ));
            }
            println!(
                "RS_FABRIC_M3_TICK_GATE_READY rust_clock_opportunities={} rust_grants={granted} java_acks={acknowledged}",
                harness.rust_tick_clock.issued_opportunities()
            );
            harness.ready_reported = true;
        }
        let gate_released = harness
            .protocol_gate
            .as_ref()
            .is_none_or(|path| path.is_file());
        if harness.mode != Phase4SmokeMode::M3RustWorldTimeFinishFailure
            && harness.ready_reported
            && gate_released
            && !harness.stop_requested
        {
            runtime
                .request_fabric_server_stop()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            harness.stop_requested = true;
            println!("RS_FABRIC_M3_TICK_GATE_STOP_REQUESTED");
        }
    }

    if runtime.phase4_server_stopped() {
        let acknowledged = runtime
            .m3_tick_gate_acknowledged_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        let granted = runtime
            .m3_tick_gate_granted_ticks()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        let gate_failure = runtime
            .m3_tick_gate_failure()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        if deny_grant {
            if acknowledged != 0
                || granted != 0
                || harness.rust_tick_clock.issued_opportunities() != 0
                || gate_failure
                    != Some(rs_fabric_runtime::tick_authority::TickGateFault::PermitDeadlineExpired)
            {
                phase4_smoke_failure(format!(
                    "injected denial did not cancel before tick mutation: grants={granted}, acknowledgements={acknowledged}, failure={gate_failure:?}"
                ));
            }
        } else if harness.mode == Phase4SmokeMode::M3RustWorldTimeFinishFailure {
            let expected_failure = Some(if harness.m3_rust_world_time_state_divergence {
                rs_fabric_runtime::tick_authority::TickGateFault::WorldTimeStateDiverged
            } else {
                rs_fabric_runtime::tick_authority::TickGateFault::Cancelled
            });
            if acknowledged.saturating_add(1) != granted
                || granted < REQUIRED_ACKNOWLEDGED_TICKS
                || harness.rust_tick_clock.issued_opportunities() != granted
                || gate_failure != expected_failure
                || !harness.ready_reported
                || !harness.clock_pause_verified
                || harness.stop_requested
            {
                phase4_smoke_failure(format!(
                    "M3 injected world-time failure did not stop exactly one granted, unacknowledged tick: grants={granted}, acknowledgements={acknowledged}, opportunities={}, failure={gate_failure:?}, ready={}, clock_pause_verified={}, stop_requested={}",
                    harness.rust_tick_clock.issued_opportunities(),
                    harness.ready_reported,
                    harness.clock_pause_verified,
                    harness.stop_requested
                ));
            }
            println!(
                "RS_FABRIC_M3_RUST_WORLD_TIME_FAILURE_COMPLETE rust_grants={granted} java_acks={acknowledged} failure={gate_failure:?} unacknowledged_ticks=1"
            );
            println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSH_REQUESTED");
            runtime
                .flush_m3_tick_gate_observation()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED");
            harness.complete = true;
            app_exit.send(AppExit::Success);
            return;
        } else if acknowledged < REQUIRED_ACKNOWLEDGED_TICKS
            || granted != acknowledged
            || harness.rust_tick_clock.issued_opportunities() != granted
            || gate_failure.is_some()
            || !harness.stop_requested
            || !harness.clock_pause_verified
        {
            phase4_smoke_failure(format!(
                "M3 tick gate stopped outside its acknowledged boundary: grants={granted}, acknowledgements={acknowledged}, failure={gate_failure:?}, stop_requested={}, clock_pause_verified={}",
                harness.stop_requested,
                harness.clock_pause_verified
            ));
        }
        if m3_tick_gate_requires_world_commit_receipt(harness.mode, harness.m3_java_world_authority)
        {
            let receipt = runtime
                .m3_last_world_commit_receipt()
                .unwrap_or_else(|error| phase4_smoke_failure(error))
                .unwrap_or_else(|| {
                    phase4_smoke_failure("M3 marker run has no final world receipt".into())
                });
            let baseline_revision = runtime
                .m3_world_commit_baseline_revision()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            let durable_revision = runtime
                .m3_world_commit_durable_revision()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            let expected_revision = baseline_revision.checked_add(acknowledged);
            if receipt.sequence() != acknowledged
                || Some(receipt.revision()) != expected_revision
                || durable_revision > receipt.revision()
            {
                phase4_smoke_failure(format!(
                    "M3 final receipt does not extend the restored baseline or durable watermark: sequence={}, revision={}, baseline_revision={baseline_revision}, durable_revision={durable_revision}, acknowledged={acknowledged}",
                    receipt.sequence(),
                    receipt.revision()
                ));
            }
            let final_is_durable = receipt.revision() <= durable_revision;
            println!(
                "RS_FABRIC_M3_WORLD_COMMIT_FINAL sequence={} revision={} baseline_revision={} durable_revision={} dimension={} position={},{},{} before={} before_state_id={} after={} after_state_id={} live_applied=true physical_writer=java durable={}",
                receipt.sequence(),
                receipt.revision(),
                baseline_revision,
                durable_revision,
                receipt.dimension(),
                receipt.position().0,
                receipt.position().1,
                receipt.position().2,
                receipt.before_block().0,
                receipt.before_block().1,
                receipt.after_block().0,
                receipt.after_block().1,
                final_is_durable
            );
        }
        println!(
            "RS_FABRIC_M3_TICK_GATE_COMPLETE mode={} rust_grants={} java_acks={} failure={:?} rust_clock_opportunities={} driver=bevy-update bevy_updates={}",
            harness.mode.as_str(),
            granted,
            acknowledged,
            gate_failure,
            harness.rust_tick_clock.issued_opportunities(),
            harness.bevy_updates
        );
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSH_REQUESTED");
        runtime
            .flush_m3_tick_gate_observation()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        println!("RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED");
        harness.complete = true;
        app_exit.send(AppExit::Success);
        return;
    }

    if harness.started_at.elapsed() > Duration::from_secs(900) {
        phase4_smoke_failure(format!(
            "M3 tick-gate run exceeded 900 seconds: started={} stopped={} acknowledged={}",
            runtime.phase4_server_started(),
            runtime.phase4_server_stopped(),
            runtime
                .m3_tick_gate_acknowledged_ticks()
                .unwrap_or_default()
        ));
    }
}

#[cfg(feature = "jvm-callback")]
fn m3_tick_gate_failure_is_expected(
    mode: Phase4SmokeMode,
    failure: &str,
    m3_rust_world_time_state_divergence: bool,
) -> bool {
    (mode == Phase4SmokeMode::M3TickGateDeny
        && failure == "M3 tick request rejected: PermitDeadlineExpired")
        || (mode == Phase4SmokeMode::M3RustWorldTimeFinishFailure
            && failure
                == "M3 server stopped with an unanswered, unacknowledged, or failed tick permit")
        || (mode == Phase4SmokeMode::M3RustWorldTimeFinishFailure
            && m3_rust_world_time_state_divergence
            && failure == "M3 world-time state validation rejected: WorldTimeStateDiverged")
}

#[cfg(feature = "jvm-callback")]
fn m3_startup_authority_rejection_is_expected(
    mode: Phase4SmokeMode,
    failure: &str,
    server_stopped: bool,
    event_dispatches: u64,
    server_identity: Option<i32>,
) -> bool {
    mode == Phase4SmokeMode::M3StartupAuthorityRejection
        && failure == M3_STARTUP_REJECTION_FAILURE
        && server_stopped
        && event_dispatches == 0
        && server_identity.is_some()
}

#[cfg(feature = "jvm-callback")]
#[derive(bevy_ecs::prelude::Resource)]
struct Phase4SmokeHarness {
    mode: Phase4SmokeMode,
    m3_java_world_authority: bool,
    m3_rust_world_time_state_divergence: bool,
    started_at_tick: Option<u64>,
    stop_requested_at_tick: Option<u64>,
    protocol_gate: Option<PathBuf>,
    protocol_ready_at_tick: Option<u64>,
    last_protocol_gate_check_tick: Option<u64>,
    runtime_requirement_probe_at_tick: Option<u64>,
    runtime_requirement_probe_dispatches: Option<u64>,
    runtime_requirement_wait_started_at_tick: Option<u64>,
    stop_requested: bool,
    complete: bool,
}

#[cfg(feature = "jvm-callback")]
impl Phase4SmokeHarness {
    fn new(
        mode: Phase4SmokeMode,
        m3_java_world_authority: bool,
        m3_rust_world_time_state_divergence: bool,
    ) -> Self {
        Self {
            mode,
            m3_java_world_authority,
            m3_rust_world_time_state_divergence,
            started_at_tick: None,
            stop_requested_at_tick: None,
            protocol_gate: env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE").map(PathBuf::from),
            protocol_ready_at_tick: None,
            last_protocol_gate_check_tick: None,
            runtime_requirement_probe_at_tick: None,
            runtime_requirement_probe_dispatches: None,
            runtime_requirement_wait_started_at_tick: None,
            stop_requested: false,
            complete: false,
        }
    }

    fn wait_for_protocol_gate(&mut self, tick: u64) -> bool {
        let Some(gate) = self.protocol_gate.as_ref() else {
            return false;
        };
        let ready_at = *self.protocol_ready_at_tick.get_or_insert(tick);
        if tick.saturating_sub(ready_at) > 7200 {
            phase4_smoke_failure(
                "protocol smoke did not release the Phase 4 gate within 360 seconds".into(),
            );
        }
        if self
            .last_protocol_gate_check_tick
            .is_some_and(|last| tick.saturating_sub(last) < 20)
        {
            return true;
        }
        self.last_protocol_gate_check_tick = Some(tick);
        !gate.is_file()
    }
}

#[cfg(feature = "jvm-callback")]
fn update_guarded_event_dispatch(
    _java_bridge_main_thread: bevy_ecs::prelude::NonSend<JavaBridgeMainThread>,
    runtime: Option<bevy_ecs::prelude::Res<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>>,
    clock: bevy_ecs::prelude::Res<FixedTickClock>,
    mut dispatcher: bevy_ecs::prelude::ResMut<GuardedEventDispatcher>,
) {
    let current_tick = clock.tick();
    let last_tick = dispatcher.last_runtime_tick();
    if current_tick <= last_tick {
        return;
    }

    let listener_interest = runtime
        .as_ref()
        .map(|runtime| runtime.phase4_listener_interest())
        .unwrap_or(0);
    let mut dispatch_enabled = runtime
        .as_ref()
        .is_some_and(|runtime| runtime.is_fabric_server() && runtime.phase4_dispatch_enabled());

    for runtime_tick in (last_tick + 1)..=current_tick {
        if dispatch_enabled
            && runtime
                .as_ref()
                .is_some_and(|runtime| runtime.phase4_dispatch_enabled())
        {
            let runtime = runtime
                .as_ref()
                .expect("enabled dispatch has an embedded runtime");
            let sequence = runtime.phase4_event_dispatches() + 1;
            match runtime
                .dispatch_phase4_fabric_tick(sequence)
                .unwrap_or_else(|error| phase4_smoke_failure(error))
            {
                Some(_) => {
                    dispatcher.advance_to(runtime_tick);
                    dispatcher.observe_interest(listener_interest);
                }
                None => {
                    dispatch_enabled = false;
                    dispatcher.advance_to(runtime_tick);
                }
            }
        } else {
            dispatch_enabled = false;
            dispatcher.advance_to(runtime_tick);
        }
    }
}

#[cfg(feature = "jvm-callback")]
fn drive_phase4_harness(
    _java_bridge_main_thread: bevy_ecs::prelude::NonSend<JavaBridgeMainThread>,
    runtime: bevy_ecs::prelude::Res<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>,
    clock: bevy_ecs::prelude::Res<FixedTickClock>,
    dispatcher: bevy_ecs::prelude::Res<GuardedEventDispatcher>,
    mut harness: bevy_ecs::prelude::ResMut<Phase4SmokeHarness>,
    mut app_exit: bevy_ecs::prelude::EventWriter<AppExit>,
) {
    if harness.complete {
        return;
    }
    if let Some(failure) = runtime.phase4_failure() {
        if runtime.phase4_server_stop_pending() {
            if harness.mode == Phase4SmokeMode::M3StartupAuthorityRejection
                && harness.started_at_tick.is_some_and(|started| {
                    clock.tick().saturating_sub(started)
                        > EMBEDDED_FABRIC_SERVER_START_TIMEOUT_TICKS
                })
            {
                phase4_smoke_failure(
                    "M3 startup rejection did not finish shutdown callbacks within 600 seconds"
                        .into(),
                );
            }
            return;
        }
        let server_identity = runtime.phase4_server_identity();
        if m3_startup_authority_rejection_is_expected(
            harness.mode,
            &failure,
            runtime.phase4_server_stopped(),
            runtime.phase4_event_dispatches(),
            server_identity,
        ) {
            println!(
                "RS_FABRIC_M3_STARTUP_REJECTION_RUNTIME_COMPLETE server_stopped=true rust_event_dispatches=0 identity={}",
                server_identity.unwrap_or_default()
            );
            harness.complete = true;
            app_exit.send(AppExit::Success);
            return;
        }
        phase4_smoke_failure(format!("Rust Fabric event callback failed: {failure}"));
    }
    let started = runtime.phase4_server_started();
    let stopped = runtime.phase4_server_stopped();

    if harness.mode == Phase4SmokeMode::M3StartupAuthorityRejection
        && runtime.phase4_server_stop_pending()
    {
        if harness.started_at_tick.is_some_and(|started| {
            clock.tick().saturating_sub(started) > EMBEDDED_FABRIC_SERVER_START_TIMEOUT_TICKS
        }) {
            phase4_smoke_failure(
                "M3 startup rejection did not finish shutdown callbacks within 600 seconds".into(),
            );
        }
        return;
    }

    if started {
        let started_at_tick = *harness.started_at_tick.get_or_insert(clock.tick());
        if harness.mode == Phase4SmokeMode::M3StartupAuthorityRejection {
            if runtime.phase4_event_dispatches() != 0 || runtime.phase4_server_identity().is_none()
            {
                phase4_smoke_failure(format!(
                    "M3 startup rejection mode dispatched a Rust tick or lost its leased server identity: dispatches={} identity={:?}",
                    runtime.phase4_event_dispatches(),
                    runtime.phase4_server_identity()
                ));
            }
            if clock.tick().saturating_sub(started_at_tick)
                > EMBEDDED_FABRIC_SERVER_START_TIMEOUT_TICKS
            {
                phase4_smoke_failure(
                    "M3 startup rejection was not observed within 600 seconds of SERVER_STARTED"
                        .into(),
                );
            }
        } else if harness.mode == Phase4SmokeMode::M3StartupAuthority && !harness.stop_requested {
            if clock.tick().saturating_sub(started_at_tick) >= 60 {
                if runtime.phase4_event_dispatches() != 0
                    || runtime.phase4_server_identity().is_none()
                {
                    phase4_smoke_failure(format!(
                        "ungated M3 startup authority emitted a Rust tick callback or lost its leased server identity: dispatches={} identity={:?}",
                        runtime.phase4_event_dispatches(),
                        runtime.phase4_server_identity()
                    ));
                }
                if harness.protocol_gate.is_some() && harness.protocol_ready_at_tick.is_none() {
                    harness.protocol_ready_at_tick = Some(clock.tick());
                    println!(
                        "RS_FABRIC_M3_STARTUP_AUTHORITY_READY runtime_ticks={} rust_event_dispatches=0 identity={}",
                        clock.tick().saturating_sub(started_at_tick),
                        runtime.phase4_server_identity().unwrap_or_default()
                    );
                }
                if harness.wait_for_protocol_gate(clock.tick()) {
                    return;
                }
                runtime
                    .request_fabric_server_stop()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                harness.stop_requested = true;
                harness.stop_requested_at_tick = Some(clock.tick());
                println!("RS_FABRIC_M3_STARTUP_AUTHORITY_STOP_REQUESTED tick_gate=false");
            }
        } else if harness.mode == Phase4SmokeMode::Noop && !harness.stop_requested {
            if runtime.phase4_listener_interest() != 0 || runtime.phase4_event_dispatches() != 0 {
                phase4_smoke_failure("no-op Mod activated a Rust Fabric tick callback".into());
            }
            if clock.tick().saturating_sub(started_at_tick) >= 60 {
                if dispatcher.mode() != DispatchMode::Native
                    || dispatcher.generation() != 0
                    || dispatcher.native_ticks() == 0
                {
                    phase4_smoke_failure(format!(
                        "no-op Mod left the Rust fast path: mode={:?}, generation={}, native_ticks={}",
                        dispatcher.mode(),
                        dispatcher.generation(),
                        dispatcher.native_ticks()
                    ));
                }
                if harness.protocol_gate.is_some() && harness.protocol_ready_at_tick.is_none() {
                    harness.protocol_ready_at_tick = Some(clock.tick());
                    println!(
                        "RS_FABRIC_PHASE4_NOOP_PROTOCOL_READY runtime_tick={} native_ticks={}",
                        clock.tick(),
                        dispatcher.native_ticks()
                    );
                }
                if harness.wait_for_protocol_gate(clock.tick()) {
                    return;
                }
                runtime
                    .request_fabric_server_stop()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                harness.stop_requested = true;
                harness.stop_requested_at_tick = Some(clock.tick());
                println!("RS_FABRIC_PHASE4_NOOP_STOP_REQUESTED event_jni_entries=0");
            }
        } else if harness.mode.uses_tick_dispatch() && !harness.stop_requested {
            let dispatches = runtime.phase4_event_dispatches();
            if dispatches >= PHASE4_TICK_DISPATCH_READY_COUNT {
                if dispatcher.mode() != DispatchMode::Hybrid
                    || dispatcher.generation() != 1
                    || runtime.phase4_server_class().as_deref()
                        != Some("net.minecraft.server.dedicated.MinecraftDedicatedServer")
                    || runtime.phase4_server_identity().is_none()
                {
                    phase4_smoke_failure(format!(
                        "Rust-originated Fabric dispatch did not activate the guarded path: dispatches={dispatches}, mode={:?}, generation={}, class={:?}, identity={:?}",
                        dispatcher.mode(),
                        dispatcher.generation(),
                        runtime.phase4_server_class(),
                        runtime.phase4_server_identity()
                    ));
                }
                if harness.mode == Phase4SmokeMode::Phase8RuntimeGuard {
                    match harness.runtime_requirement_probe_at_tick {
                        None => {
                            let wait_started = *harness
                                .runtime_requirement_wait_started_at_tick
                                .get_or_insert(clock.tick());
                            if wait_started == clock.tick() {
                                println!(
                                    "RS_FABRIC_PHASE4_TICK_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} hybrid_ticks={}",
                                    clock.tick(),
                                    dispatches,
                                    dispatcher.hybrid_ticks()
                                );
                            }
                            if clock.tick().saturating_sub(wait_started) > 1_200 {
                                phase4_smoke_failure(
                                    "Phase 8 did not observe the generated LocalBooleanRef receipt within 60 seconds"
                                        .into(),
                                );
                            }
                            let Some(requirement) = runtime.phase8_runtime_requirement() else {
                                return;
                            };
                            if requirement.kind
                                != rs_fabric_runtime::runtime_guard::RuntimeRequirementKind::UnplannedClassDefinition
                                || !phase8_source_requirement_subject_matches(
                                    &requirement.subject,
                                    dispatches,
                                )
                                || runtime.phase4_dispatch_enabled()
                            {
                                phase4_smoke_failure(format!(
                                    "Phase 8 runtime requirement did not match the completed generated-class receipt and active Rust sequence: requirement={requirement:?}, dispatches={dispatches}, dispatch_enabled={}",
                                    runtime.phase4_dispatch_enabled()
                                ));
                            }
                            harness.runtime_requirement_probe_at_tick = Some(clock.tick());
                            harness.runtime_requirement_probe_dispatches = Some(dispatches);
                            println!(
                                "RS_FABRIC_PHASE8_RUNTIME_REQUIREMENT_LATCHED kind=unplanned-class-definition subject={} rust_event_dispatches={dispatches}",
                                requirement.subject
                            );
                        }
                        Some(invalidated_at_tick)
                            if clock.tick().saturating_sub(invalidated_at_tick) >= 20 =>
                        {
                            if runtime.phase4_dispatch_enabled()
                                || runtime.phase4_event_dispatches()
                                    != harness.runtime_requirement_probe_dispatches.unwrap_or(0)
                            {
                                phase4_smoke_failure(
                                    "Phase 8 runtime guard allowed a Fabric event after invalidation"
                                        .into(),
                                );
                            }
                            if harness.protocol_gate.is_some()
                                && harness.protocol_ready_at_tick.is_none()
                            {
                                harness.protocol_ready_at_tick = Some(clock.tick());
                                println!(
                                    "RS_FABRIC_PHASE8_PROMOTION_PLAYER_SETUP_READY runtime_tick={} rust_event_dispatches={dispatches}",
                                    clock.tick()
                                );
                            }
                            if harness.wait_for_protocol_gate(clock.tick()) {
                                return;
                            }
                            runtime
                                .request_fabric_server_stop()
                                .unwrap_or_else(|error| phase4_smoke_failure(error));
                            harness.stop_requested = true;
                            harness.stop_requested_at_tick = Some(clock.tick());
                            println!(
                                "RS_FABRIC_PHASE8_RUNTIME_GUARD_STOP_REQUESTED rust_event_dispatches={dispatches}"
                            );
                        }
                        Some(_) => {
                            if runtime.phase4_dispatch_enabled()
                                || runtime.phase4_event_dispatches()
                                    != harness.runtime_requirement_probe_dispatches.unwrap_or(0)
                            {
                                phase4_smoke_failure(
                                    "Phase 8 runtime guard allowed a Fabric event after invalidation"
                                        .into(),
                                );
                            }
                        }
                    }
                    return;
                }
                let phase5_status = if harness.mode == Phase4SmokeMode::Phase5 {
                    let status = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if status != (1, 1) {
                        phase4_smoke_failure(format!(
                            "Phase 5 requires exactly one declared type and one live Java instance observation, got {status:?}"
                        ));
                    }
                    Some(status)
                } else {
                    None
                };
                let phase6_status = if harness.mode == Phase4SmokeMode::Phase6 {
                    let ownership = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let status = runtime
                        .phase6_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if ownership != (1, 2)
                        || status.materializations != 2
                        || status.duplicate_requests != 1
                        || status.releases != 1
                        || status.stale_resolutions != 1
                        || status.slot_reuses != 1
                        || status.active_handles != 1
                        || status.objects_without_handles != 1
                        || status.closed
                    {
                        phase4_smoke_failure(format!(
                            "Phase 6 Java handle proof did not reach the expected live state: ownership={ownership:?}, handles={status:?}"
                        ));
                    }
                    Some(status)
                } else {
                    None
                };
                let phase7_status = if harness.mode == Phase4SmokeMode::Phase7 {
                    let ownership = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let handles = runtime
                        .phase6_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let contamination = runtime
                        .phase7_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if ownership != (1, 3)
                        || handles.materializations != 3
                        || handles.duplicate_requests != 0
                        || handles.releases != 3
                        || handles.stale_resolutions != 2
                        || handles.slot_reuses != 1
                        || handles.active_handles != 0
                        || handles.objects_without_handles != 3
                        || handles.closed
                        || contamination.checkpoints != 6
                        || contamination.active_objects != 0
                        || contamination.active_chunks != 0
                    {
                        phase4_smoke_failure(format!(
                            "Phase 7 contamination proof did not reach its clean terminal state: ownership={ownership:?}, handles={handles:?}, contamination={contamination:?}"
                        ));
                    }
                    Some((handles, contamination))
                } else {
                    None
                };
                if harness.protocol_gate.is_some() && harness.protocol_ready_at_tick.is_none() {
                    harness.protocol_ready_at_tick = Some(clock.tick());
                    if let Some((registrations, observations)) = phase5_status {
                        println!(
                            "RS_FABRIC_PHASE5_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} registered_types={} observed_live_instances={}",
                            clock.tick(), dispatches, registrations, observations
                        );
                    } else if let Some(status) = phase6_status {
                        println!(
                            "RS_FABRIC_PHASE6_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} materializations={} duplicate_requests={} releases={} stale_resolutions={} slot_reuses={} active_handles={}",
                            clock.tick(),
                            dispatches,
                            status.materializations,
                            status.duplicate_requests,
                            status.releases,
                            status.stale_resolutions,
                            status.slot_reuses,
                            status.active_handles
                        );
                    } else if let Some((handles, contamination)) = phase7_status {
                        println!(
                            "RS_FABRIC_PHASE7_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} checkpoints={} active_objects={} active_chunks={} materializations={} releases={} stale_resolutions={} slot_reuses={}",
                            clock.tick(),
                            dispatches,
                            contamination.checkpoints,
                            contamination.active_objects,
                            contamination.active_chunks,
                            handles.materializations,
                            handles.releases,
                            handles.stale_resolutions,
                            handles.slot_reuses
                        );
                    } else {
                        println!(
                            "RS_FABRIC_PHASE4_TICK_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} hybrid_ticks={}",
                            clock.tick(), dispatches, dispatcher.hybrid_ticks()
                        );
                    }
                }
                if harness.wait_for_protocol_gate(clock.tick()) {
                    return;
                }
                runtime
                    .request_fabric_server_stop()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                harness.stop_requested = true;
                harness.stop_requested_at_tick = Some(clock.tick());
                println!("RS_FABRIC_PHASE4_TICK_STOP_REQUESTED rust_event_dispatches={dispatches}");
            }
        }
    } else if harness.started_at_tick.is_none()
        && embedded_fabric_server_start_timed_out(clock.tick())
    {
        phase4_smoke_failure(
            "embedded Fabric server did not reach SERVER_STARTED within 600 seconds (12000 Rust ticks)"
                .into(),
        );
    }

    if !stopped {
        if let Some(stop_tick) = harness.stop_requested_at_tick {
            if embedded_fabric_server_stop_timed_out(clock.tick(), stop_tick) {
                phase4_smoke_failure(
                    "embedded Fabric server did not reach SERVER_STOPPED within 300 seconds (6000 Rust ticks)"
                        .into(),
                );
            }
        }
        return;
    }
    match harness.mode {
        Phase4SmokeMode::Noop => {
            if !harness.stop_requested
                || runtime.phase4_listener_interest() != 0
                || runtime.phase4_event_dispatches() != 0
            {
                phase4_smoke_failure(format!(
                    "no-op Fabric server stopped unexpectedly: stop_requested={}, interest={}, event_jni_entries={}",
                    harness.stop_requested,
                    runtime.phase4_listener_interest(),
                    runtime.phase4_event_dispatches()
                ));
            }
            if dispatcher.mode() != DispatchMode::Native || dispatcher.generation() != 0 {
                phase4_smoke_failure("no-op Mod changed the Rust dispatcher mode".into());
            }
            println!(
                "PHASE4_NOOP_GUARD_OK mode=native generation={} rust_event_dispatches=0 rust_to_java_event_calls=0 native_ticks={}",
                dispatcher.generation(),
                dispatcher.native_ticks()
            );
        }
        Phase4SmokeMode::Tick
        | Phase4SmokeMode::Phase5
        | Phase4SmokeMode::Phase6
        | Phase4SmokeMode::Phase7
        | Phase4SmokeMode::Phase10 => {
            let dispatches = runtime.phase4_event_dispatches();
            if !harness.stop_requested
                || dispatches < PHASE4_TICK_DISPATCH_READY_COUNT
                || dispatcher.mode() != DispatchMode::Hybrid
                || dispatcher.generation() != 1
                || dispatcher.hybrid_ticks() < dispatches.saturating_sub(1)
                || runtime.phase4_server_class().as_deref()
                    != Some("net.minecraft.server.dedicated.MinecraftDedicatedServer")
                || runtime.phase4_server_identity().is_none()
            {
                phase4_smoke_failure(format!(
                    "Rust-originated Fabric dispatch did not activate the guarded path: dispatches={dispatches}, mode={:?}, generation={}, hybrid_ticks={}, class={:?}, identity={:?}",
                    dispatcher.mode(),
                    dispatcher.generation(),
                    dispatcher.hybrid_ticks(),
                    runtime.phase4_server_class(),
                    runtime.phase4_server_identity()
                ));
            }
            if harness.mode == Phase4SmokeMode::Phase5 {
                let (registrations, observations) = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if registrations != 1 || observations != 1 {
                    phase4_smoke_failure(format!(
                        "Phase 5 ownership proof ended with registered_types={registrations}, observed_live_instances={observations}"
                    ));
                }
                println!(
                    "PHASE5_JAVA_OWNERSHIP_OK mode=hybrid generation={} registered_types={} observed_live_instances={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    registrations,
                    observations,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else if harness.mode == Phase4SmokeMode::Phase6 {
                let ownership = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let status = runtime
                    .phase6_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if ownership != (1, 2)
                    || status.materializations != 2
                    || status.duplicate_requests != 1
                    || status.releases != 1
                    || status.stale_resolutions != 1
                    || status.slot_reuses != 1
                    || status.active_handles != 0
                    || status.objects_without_handles != 2
                    || status.handles_released_on_server_stop != 1
                    || !status.closed
                {
                    phase4_smoke_failure(format!(
                        "Phase 6 server shutdown did not release every Java object reference: ownership={ownership:?}, handles={status:?}"
                    ));
                }
                println!(
                    "PHASE6_STABLE_HANDLE_OK mode=hybrid generation={} materializations={} duplicate_requests={} releases={} stale_resolutions={} slot_reuses={} active_handles={} server_stop_released={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    status.materializations,
                    status.duplicate_requests,
                    status.releases,
                    status.stale_resolutions,
                    status.slot_reuses,
                    status.active_handles,
                    status.handles_released_on_server_stop,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else if harness.mode == Phase4SmokeMode::Phase7 {
                let ownership = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let handles = runtime
                    .phase6_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let contamination = runtime
                    .phase7_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if ownership != (1, 3)
                    || handles.materializations != 3
                    || handles.duplicate_requests != 0
                    || handles.releases != 3
                    || handles.stale_resolutions != 2
                    || handles.slot_reuses != 1
                    || handles.active_handles != 0
                    || handles.objects_without_handles != 3
                    || handles.handles_released_on_server_stop != 0
                    || !handles.closed
                    || contamination.checkpoints != 6
                    || contamination.active_objects != 0
                    || contamination.active_chunks != 0
                {
                    phase4_smoke_failure(format!(
                        "Phase 7 cleanup did not preserve the validated empty contamination state: ownership={ownership:?}, handles={handles:?}, contamination={contamination:?}"
                    ));
                }
                println!(
                    "PHASE7_CONTAMINATION_OK mode=hybrid generation={} checkpoints={} materializations={} releases={} stale_resolutions={} slot_reuses={} active_objects={} active_chunks={} registered_types={} observed_live_instances={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    contamination.checkpoints,
                    handles.materializations,
                    handles.releases,
                    handles.stale_resolutions,
                    handles.slot_reuses,
                    contamination.active_objects,
                    contamination.active_chunks,
                    ownership.0,
                    ownership.1,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else if harness.mode == Phase4SmokeMode::Phase10 {
                let status = runtime
                    .phase10_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let expected_checkpoints = status.checkpoints;
                let expected_observations = match expected_checkpoints {
                    4 => 5,
                    2 => 1,
                    _ => 0,
                };
                if !harness.stop_requested
                    || expected_observations == 0
                    || status.observed_additions != expected_observations
                    || status.observed_removals != expected_observations
                    || status.active_objects != 0
                    || status.active_chunks != 0
                    || status.active_handles != 0
                    || status.handles_released_on_server_stop != 0
                    || !status.closed
                {
                    phase4_smoke_failure(format!(
                        "Phase 10 did not close its Create type/spatial observations cleanly: {status:?}"
                    ));
                }
                println!(
                    "PHASE10_CREATE_TYPE_SPATIAL_OK mode=hybrid generation={} checkpoints={} observed_additions={} observed_removals={} active_objects={} active_chunks={} active_handles={} server_stop_released={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    status.checkpoints,
                    status.observed_additions,
                    status.observed_removals,
                    status.active_objects,
                    status.active_chunks,
                    status.active_handles,
                    status.handles_released_on_server_stop,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else {
                println!(
                    "PHASE4_TICK_CALLBACK_OK mode=hybrid generation={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            }
        }
        Phase4SmokeMode::Phase8RuntimeGuard => {
            let dispatches_at_invalidation = harness
                .runtime_requirement_probe_dispatches
                .unwrap_or_default();
            let requirement = runtime.phase8_runtime_requirement();
            if !harness.stop_requested
                || harness.runtime_requirement_probe_at_tick.is_none()
                || dispatches_at_invalidation < PHASE4_TICK_DISPATCH_READY_COUNT
                || runtime.phase4_event_dispatches() != dispatches_at_invalidation
                || runtime.phase4_dispatch_enabled()
                || requirement.as_ref().is_none_or(|requirement| {
                    requirement.kind
                        != rs_fabric_runtime::runtime_guard::RuntimeRequirementKind::UnplannedClassDefinition
                        || !phase8_source_requirement_subject_matches(
                            &requirement.subject,
                            dispatches_at_invalidation,
                        )
                })
                || dispatcher.mode() != DispatchMode::Hybrid
                || dispatcher.generation() != 1
                || runtime.phase4_server_identity().is_none()
            {
                phase4_smoke_failure(format!(
                    "Phase 8 runtime invalidation did not remain closed through normal server stop: requirement={requirement:?}, dispatches_at_invalidation={dispatches_at_invalidation}, dispatches_after_stop={}, dispatch_enabled={}",
                    runtime.phase4_event_dispatches(),
                    runtime.phase4_dispatch_enabled()
                ));
            }
            println!(
                "PHASE8_RUNTIME_GUARD_OK mode=hybrid generation={} kind=unplanned-class-definition subject={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={} dispatch_closed_for_ticks=20 server_stopped=true",
                dispatcher.generation(),
                requirement.as_ref().map_or("missing", |requirement| requirement.subject.as_str()),
                dispatches_at_invalidation,
                dispatches_at_invalidation,
                runtime.phase4_server_identity().unwrap_or_default(),
                dispatcher.hybrid_ticks(),
                dispatcher.native_ticks()
            );
        }
        Phase4SmokeMode::M3TickGate
        | Phase4SmokeMode::M3TickGateDeny
        | Phase4SmokeMode::M3RustWorldTimeFinishFailure => {
            phase4_smoke_failure("M3 tick-gate modes must bypass the Valence app loop".into());
        }
        Phase4SmokeMode::M3RustWorldTime => {
            phase4_smoke_failure("M3 world-time mode must bypass the Valence app loop".into());
        }
        Phase4SmokeMode::M3RustPlayerSession => {
            phase4_smoke_failure(
                "M3 Rust player transport must use its isolated event-loop driver".into(),
            );
        }
        Phase4SmokeMode::M3StartupAuthority => {
            if !harness.stop_requested
                || runtime.phase4_event_dispatches() != 0
                || runtime.phase4_server_identity().is_none()
                || !runtime.phase4_server_stopped()
                || runtime.phase4_failure().is_some()
            {
                phase4_smoke_failure(format!(
                    "ungated M3 startup authority did not stop cleanly after startup reconciliation: stop_requested={} event_dispatches={} identity={:?} server_stopped={} failure={:?}",
                    harness.stop_requested,
                    runtime.phase4_event_dispatches(),
                    runtime.phase4_server_identity(),
                    runtime.phase4_server_stopped(),
                    runtime.phase4_failure()
                ));
            }
            println!("RS_FABRIC_M3_STARTUP_AUTHORITY_OBSERVATION_FLUSH_REQUESTED");
            runtime
                .flush_m3_startup_authority_observation()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            println!("RS_FABRIC_M3_STARTUP_AUTHORITY_OBSERVATION_FLUSHED");
            println!(
                "RS_FABRIC_M3_STARTUP_AUTHORITY_COMPLETE mode=ungated-java tick_gate=false server_stopped=true identity={}",
                runtime.phase4_server_identity().unwrap_or_default()
            );
            app_exit.send(AppExit::Success);
        }
        Phase4SmokeMode::M3StartupAuthorityRejection => {
            phase4_smoke_failure(
                "M3 startup rejection mode stopped without publishing its deferred startup failure"
                    .into(),
            );
        }
    }
    harness.complete = true;
    if env::var("RS_FABRIC_PHASE8_PROMOTION_WORKER").as_deref() == Ok("1") {
        runtime
            .publish_phase8_promotion_evidence()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        println!("RS_FABRIC_PHASE8_PROMOTION_WORKER_EVIDENCE_PUBLISHED");
        app_exit.send(AppExit::Success);
    }
}

#[cfg(feature = "jvm-callback")]
fn embedded_fabric_server_start_timed_out(current_tick: u64) -> bool {
    current_tick > EMBEDDED_FABRIC_SERVER_START_TIMEOUT_TICKS
}

#[cfg(feature = "jvm-callback")]
fn embedded_fabric_server_stop_timed_out(current_tick: u64, stop_tick: u64) -> bool {
    current_tick.saturating_sub(stop_tick) > EMBEDDED_FABRIC_SERVER_STOP_TIMEOUT_TICKS
}

#[cfg(feature = "jvm-callback")]
fn parse_m3_java_world_authority(
    value: Option<&str>,
    m3_tick_gate_enabled: bool,
) -> Result<bool, String> {
    let enabled = match value {
        None | Some("0") => false,
        Some("1") => true,
        Some(value) => {
            return Err(format!(
                "invalid RS_FABRIC_M3_JAVA_WORLD_AUTHORITY value {value:?}; expected `0` or `1`"
            ));
        }
    };
    if enabled && !m3_tick_gate_enabled {
        return Err("M3 Java world authority requires an M3 tick-gate runtime".into());
    }
    Ok(enabled)
}

#[cfg(feature = "jvm-callback")]
fn parse_m3_rust_world_time(
    value: Option<&str>,
    m3_tick_gate_enabled: bool,
    java_world_authority_enabled: bool,
) -> Result<bool, String> {
    let enabled = match value {
        None | Some("0") => false,
        Some("1") => true,
        Some(value) => {
            return Err(format!(
                "invalid RS_FABRIC_M3_RUST_WORLD_TIME value {value:?}; expected `0` or `1`"
            ));
        }
    };
    if enabled && (!m3_tick_gate_enabled || !java_world_authority_enabled) {
        return Err(
            "Rust-owned M3 world time requires both the M3 tick gate and Java-world authority"
                .into(),
        );
    }
    Ok(enabled)
}

#[cfg(feature = "jvm-callback")]
fn parse_m3_rust_world_time_state_divergence(
    value: Option<&str>,
    mode: Phase4SmokeMode,
    rust_world_time_enabled: bool,
) -> Result<bool, String> {
    let Some(sequence) = value else {
        return Ok(false);
    };
    let parsed = sequence.parse::<u64>().map_err(|error| {
        format!("invalid {M3_WORLD_TIME_STATE_DIVERGENCE_ENV} sequence: {error}")
    })?;
    if parsed == 0 || parsed.to_string() != sequence {
        return Err(format!(
            "{M3_WORLD_TIME_STATE_DIVERGENCE_ENV} sequence is not canonical"
        ));
    }
    if mode != Phase4SmokeMode::M3RustWorldTimeFinishFailure || !rust_world_time_enabled {
        return Err(format!(
            "{M3_WORLD_TIME_STATE_DIVERGENCE_ENV} requires the isolated Rust world-time failure probe"
        ));
    }
    Ok(true)
}

#[cfg(feature = "jvm-callback")]
fn phase8_source_requirement_subject_matches(subject: &str, expected_sequence: u64) -> bool {
    const EXPECTED_CLASS: &str =
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl";
    let Some((generated_class, sequence_and_digest)) = subject.split_once("@rust-sequence=") else {
        return false;
    };
    let Some((sequence, digest)) = sequence_and_digest.split_once("#sha256=") else {
        return false;
    };
    generated_class == EXPECTED_CLASS
        && sequence.parse::<u64>().ok() == Some(expected_sequence)
        && digest.len() == 64
        && digest
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}

/// Prefix of the stop marker printed when the captured server thread is not joined.
#[cfg(feature = "jvm-callback")]
const M3_SERVER_THREAD_JOIN_SKIPPED_MARKER: &str =
    "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOIN_SKIPPED";

/// Why the clean-stop attestation skips the captured server-thread join, or `None` when the
/// join must run. A skipped join is never silent: its reason is printed as a marker.
#[cfg(feature = "jvm-callback")]
fn m3_server_thread_join_skip_reason(
    tick_gate_fault: Option<rs_fabric_runtime::tick_authority::TickGateFault>,
    phase4_failure_recorded: bool,
) -> Option<String> {
    match (tick_gate_fault, phase4_failure_recorded) {
        (None, false) => None,
        (Some(fault), false) => Some(format!("tick_gate_fault={fault:?}")),
        (None, true) => Some("phase4_failure_recorded".to_owned()),
        (Some(fault), true) => Some(format!("tick_gate_fault={fault:?} phase4_failure_recorded")),
    }
}

#[cfg(feature = "jvm-callback")]
fn m3_server_thread_join_skipped_line(reason: &str) -> String {
    format!(
        "{M3_SERVER_THREAD_JOIN_SKIPPED_MARKER} reason={reason} \
         stop_proof=incomplete server_thread_joined=false"
    )
}

#[cfg(feature = "jvm-callback")]
fn attest_clean_m3_server_stop(runtime: &rs_fabric_runtime::java_bridge::JavaCallbackRuntime) {
    let fault = runtime
        .m3_tick_gate_failure()
        .unwrap_or_else(|error| phase4_smoke_failure(error));
    let phase4_failure_recorded = runtime.phase4_failure().is_some();
    match m3_server_thread_join_skip_reason(fault, phase4_failure_recorded) {
        None => runtime
            .join_stopped_m3_server_thread()
            .unwrap_or_else(|error| phase4_smoke_failure(error)),
        Some(reason) => println!("{}", m3_server_thread_join_skipped_line(&reason)),
    }
}

#[cfg(all(test, feature = "jvm-callback"))]
mod m3_server_thread_join_skip_tests {
    use rs_fabric_runtime::tick_authority::TickGateFault;

    use super::{
        m3_server_thread_join_skip_reason, m3_server_thread_join_skipped_line,
        M3_SERVER_THREAD_JOIN_SKIPPED_MARKER,
    };

    #[test]
    fn clean_stop_runs_the_join_and_skips_nothing() {
        assert_eq!(m3_server_thread_join_skip_reason(None, false), None);
    }

    #[test]
    fn fault_injected_stop_skips_the_join_with_the_gate_fault_as_reason() {
        let reason = m3_server_thread_join_skip_reason(
            Some(TickGateFault::InvalidWorldCommitReceipt),
            false,
        )
        .expect("a failed tick gate must skip the join");
        assert_eq!(reason, "tick_gate_fault=InvalidWorldCommitReceipt");
        let line = m3_server_thread_join_skipped_line(&reason);
        assert_eq!(
            line,
            "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOIN_SKIPPED reason=tick_gate_fault=InvalidWorldCommitReceipt stop_proof=incomplete server_thread_joined=false"
        );
    }

    #[test]
    fn recorded_phase4_failure_alone_skips_the_join_with_its_own_reason() {
        assert_eq!(
            m3_server_thread_join_skip_reason(None, true).as_deref(),
            Some("phase4_failure_recorded")
        );
        assert_eq!(
            m3_server_thread_join_skip_reason(Some(TickGateFault::InvalidWorldCommitReceipt), true)
                .as_deref(),
            Some("tick_gate_fault=InvalidWorldCommitReceipt phase4_failure_recorded")
        );
    }

    #[test]
    fn skip_marker_is_distinct_from_the_joined_marker_the_verifiers_order() {
        let line = m3_server_thread_join_skipped_line("phase4_failure_recorded");
        assert!(line.starts_with(M3_SERVER_THREAD_JOIN_SKIPPED_MARKER));
        assert!(!line.contains("RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOINED "));
    }
}

#[cfg(feature = "jvm-callback")]
fn phase4_smoke_failure(message: String) -> ! {
    rs_fabric_runtime::java_bridge::cleanup_m3_receipt_journal_global();
    eprintln!("PHASE4_SMOKE_FAILED {message}");
    std::process::exit(1)
}

#[cfg(feature = "jvm-callback")]
fn phase4_m3_player_session_failure(
    runtime: &rs_fabric_runtime::java_bridge::JavaCallbackRuntime,
    message: String,
) -> ! {
    const GRACEFUL_STOP_TIMEOUT: Duration =
        rs_fabric_runtime::m3_player_transport::M3_SERVER_STOP_TIMEOUT;
    use rs_fabric_runtime::{
        m3_receipt_journal::WORLD_SAVE_DEADLINE, tick_authority::TickGateFault,
    };
    let transaction_expired = matches!(
        runtime.m3_tick_gate_failure(),
        Ok(Some(
            TickGateFault::TransactionCallbackDeadlineExpired
                | TickGateFault::TransactionSaveDeadlineExpired
        ))
    );
    let stop_deadline = transaction_expired.then(|| Instant::now() + WORLD_SAVE_DEADLINE);
    let mut shutdown_detail = None;

    let shutdown = if runtime.phase4_server_stopped() {
        "already-stopped"
    } else {
        let mut stop_request_accepted = false;
        let mut waiting_notice_printed = false;
        let mut wait_notice_deadline = Instant::now() + GRACEFUL_STOP_TIMEOUT;
        loop {
            if runtime.phase4_server_stopped() {
                break "saved-and-stopped";
            }

            let startup_or_server_alive = match runtime.phase4_startup_or_server_alive() {
                Ok(alive) => alive,
                Err(error) => {
                    shutdown_detail = Some(error);
                    true
                }
            };
            match m3_failure_recovery_action(
                runtime.phase4_server_lifecycle_observed(),
                startup_or_server_alive,
                stop_request_accepted,
            ) {
                M3FailureRecoveryAction::RequestServerStop => {
                    if !stop_request_accepted {
                        match runtime.request_fabric_server_stop() {
                            Ok(()) => stop_request_accepted = true,
                            Err(error) => shutdown_detail = Some(error),
                        }
                    }
                }
                M3FailureRecoveryAction::AwaitServerOrLauncher => {
                    if !waiting_notice_printed {
                        println!("RS_FABRIC_M3_ERROR_WAITING_FOR_SERVER_START_OR_LAUNCH_FAILURE");
                        waiting_notice_printed = true;
                    }
                }
                M3FailureRecoveryAction::AwaitServerStop => {}
                M3FailureRecoveryAction::LauncherExitedBeforeServerStart => {
                    break if runtime.phase4_failure().is_some() {
                        "launch-failed-before-server-started"
                    } else {
                        "launcher-ended-before-server-started"
                    };
                }
                M3FailureRecoveryAction::LauncherExitedAfterServerCapture => {
                    break "launcher-ended-before-server-stop-callback";
                }
            }

            if runtime
                .m3_server_stop_deadline()
                .into_iter()
                .chain(stop_deadline)
                .any(|deadline| Instant::now() >= deadline)
            {
                break if transaction_expired {
                    "transaction-timeout-shutdown-incomplete"
                } else {
                    "server-stop-deadline-expired"
                };
            }

            if Instant::now() >= wait_notice_deadline {
                eprintln!(
                    "RS_FABRIC_M3_ERROR_SHUTDOWN_STILL_WAITING lifecycle_observed={} startup_or_server_alive={} stop_request_accepted={} detail={:?}",
                    runtime.phase4_server_lifecycle_observed(),
                    startup_or_server_alive,
                    stop_request_accepted,
                    shutdown_detail,
                );
                wait_notice_deadline = Instant::now() + GRACEFUL_STOP_TIMEOUT;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
    };

    let acknowledged_ticks = runtime.m3_tick_gate_acknowledged_ticks().ok();
    let observation_flush = if runtime.phase4_server_stopped() {
        runtime.flush_m3_tick_gate_observation().err()
    } else {
        None
    };
    eprintln!(
        "RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE server_stopped={} shutdown={} acknowledged_ticks={:?} stop_error={:?} observation_error={:?}",
        runtime.phase4_server_stopped(),
        shutdown,
        acknowledged_ticks,
        shutdown_detail,
        observation_flush,
    );
    runtime.cleanup_m3_receipt_journal();
    phase4_smoke_failure(format!(
        "{message}; M3 server shutdown={shutdown}, acknowledged_ticks={acknowledged_ticks:?}, stop_error={shutdown_detail:?}, observation_error={observation_flush:?}"
    ));
}

#[cfg(feature = "jvm-callback")]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum M3FailureRecoveryAction {
    RequestServerStop,
    AwaitServerOrLauncher,
    AwaitServerStop,
    LauncherExitedBeforeServerStart,
    LauncherExitedAfterServerCapture,
}

#[cfg(feature = "jvm-callback")]
fn m3_failure_recovery_action(
    server_lifecycle_observed: bool,
    launcher_alive: bool,
    stop_request_accepted: bool,
) -> M3FailureRecoveryAction {
    match (server_lifecycle_observed, launcher_alive) {
        (true, true) if stop_request_accepted => M3FailureRecoveryAction::AwaitServerStop,
        (true, true) => M3FailureRecoveryAction::RequestServerStop,
        (false, true) => M3FailureRecoveryAction::AwaitServerOrLauncher,
        (true, false) => M3FailureRecoveryAction::LauncherExitedAfterServerCapture,
        (false, false) => M3FailureRecoveryAction::LauncherExitedBeforeServerStart,
    }
}

#[cfg(feature = "jvm-callback")]
fn m3_hybrid_player_action_observation(
    rust_player_action_once: bool,
    rust_player_action_repeat: bool,
    rust_player_action_repeat_with_fabric_after: bool,
) -> Result<rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation, String> {
    if (rust_player_action_once as u8
        + rust_player_action_repeat as u8
        + rust_player_action_repeat_with_fabric_after as u8)
        > 1
    {
        return Err(
            "--rust-player-action-once, --rust-player-action-repeat, and --rust-player-action-repeat-with-fabric-after are mutually exclusive"
                .into(),
        );
    }
    if rust_player_action_repeat_with_fabric_after {
        return Ok(
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::repeated_known_fabric_after_receipts(),
        );
    }
    if rust_player_action_repeat {
        return Ok(
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::repeated_glass_break_receipts(),
        );
    }
    if rust_player_action_once {
        return rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_world_receipt_count(
            rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
            1,
        );
    }
    Ok(rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::disabled())
}

#[cfg(feature = "jvm-callback")]
fn preflight_m3_player_session(
    command: &RuntimeCommand,
    embedded_command_requested: bool,
) -> Result<Option<M3PlayerSessionConfig>, String> {
    if let RuntimeCommand::M3HybridServer {
        server_directory: _,
        max_active_sessions,
        offline_loopback,
        rust_player_action_once,
        rust_player_action_repeat,
        rust_player_action_repeat_with_fabric_after,
        ..
    } = command
    {
        reject_ambient_jvm_option_variables(|name| env::var_os(name).is_some())?;
        // Repeat admissions never receive the fault-injection switches that the
        // legacy one-shot profile may use.
        reject_m3_hybrid_test_environment(
            *offline_loopback,
            *rust_player_action_once
                && !*rust_player_action_repeat
                && !*rust_player_action_repeat_with_fabric_after,
        )?;
        let bind = env::var("RS_FABRIC_BIND").map_err(|_| {
            "--m3-hybrid-server requires an explicit RS_FABRIC_BIND listener address".to_string()
        })?;
        let network = m3_hybrid_network_settings(&bind, *offline_loopback)?;
        ensure_m3_hybrid_network_bind_available(network.address)?;
        println!(
            "RS_FABRIC_M3_HYBRID_PROFILE mode=online-fabric-world authority=single-per-domain rust-overworld-time=profile-gated java-other-domains=java-unless-admitted rust-transport=valence max_active_sessions={max_active_sessions} bind={}",
            network.address
        );
        if *offline_loopback {
            println!(
                "RS_FABRIC_M3_HYBRID_AUTH_PROFILE mode=offline-loopback-test bind={}",
                network.address
            );
        }
        if *rust_player_action_once {
            println!(
                "RS_FABRIC_M3_HYBRID_PLAYER_ACTION_PROFILE mode=glass-break-once auth={}",
                if *offline_loopback {
                    "offline-loopback-test"
                } else {
                    "online"
                }
            );
        }
        if *rust_player_action_repeat {
            println!(
                "RS_FABRIC_M3_HYBRID_PLAYER_ACTION_PROFILE mode=glass-break-repeat auth=offline-loopback-test"
            );
        }
        if *rust_player_action_repeat_with_fabric_after {
            println!(
                "RS_FABRIC_M3_HYBRID_PLAYER_ACTION_PROFILE mode=glass-break-repeat-known-fabric-after auth=offline-loopback-test"
            );
        }
        let action_observation = m3_hybrid_player_action_observation(
            *rust_player_action_once,
            *rust_player_action_repeat,
            *rust_player_action_repeat_with_fabric_after,
        )?;
        return Ok(Some(M3PlayerSessionConfig {
            network,
            failure_injection: rs_fabric_runtime::m3_player_transport::FailureInjection::None,
            session_limit: None,
            max_active_sessions: *max_active_sessions,
            pause_packet_drain_after_player_action: false,
            action_observation,
        }));
    }

    if let RuntimeCommand::M3InstalledPlayerSession {
        server_directory,
        mode,
    } = command
    {
        reject_ambient_jvm_option_variables(|name| env::var_os(name).is_some())?;
        if !matches!(
            mode,
            M3InstalledPlayerSessionMode::TransportOnly
                | M3InstalledPlayerSessionMode::ConcurrentTransportOnly
                | M3InstalledPlayerSessionMode::OnlineTransportOnly
        ) {
            require_m3_action_smoke_fixture(server_directory)?;
        }
        validate_m3_test_probe_environment(
            *mode,
            env::vars_os().map(|(name, value)| {
                (
                    name.to_string_lossy().into_owned(),
                    value.to_string_lossy().into_owned(),
                )
            }),
        )?;
        let concurrent_action_start_overlap =
            env::var(M3_TEST_CONCURRENT_ACTION_START_OVERLAP_ENV).as_deref() == Ok("1");
        let bind = env::var("RS_FABRIC_BIND").map_err(|_| {
            "installed M3 player-session profiles require an explicit loopback RS_FABRIC_BIND"
                .to_string()
        })?;
        let network = m3_installed_profile_network_settings(
            *mode,
            &bind,
            env::var("RS_FABRIC_OFFLINE_AUTH").ok().as_deref(),
        )?;
        let auth_profile = match mode {
            M3InstalledPlayerSessionMode::OnlineVerifySavedAir { .. } => {
                "OnlineVerifySavedAir".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. } => {
                "OnlineVerifySavedAirDurableRecovery".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. } => {
                "OnlineVerifySavedGlass".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. } => {
                "OnlineVerifySavedGold".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. } => {
                "OnlineVerifySavedGoldDurableRecovery".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. } => {
                "OnlineVerifySavedAirAndInventory".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. } => {
                "OnlineVerifySavedAirAndInventoryDurableRecovery".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineInventoryCallback => {
                "OnlineInventoryCallback".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback => {
                "OnlineDurableInventoryCallback".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash => {
                "OnlineDurableInventoryCallbackAfterPlayerDataForceCrash".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash => {
                "OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash".to_string()
            }
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash => {
                "OnlineDurableFabricCallbackAfterWriteCrash".to_string()
            }
            mode => format!("{mode:?}"),
        };
        println!(
            "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={} mode={} bind={} proxy_ip_validation={}",
            auth_profile,
            if matches!(&network.connection_mode, ConnectionMode::Online { .. }) {
                "ONLINE"
            } else {
                "OFFLINE"
            },
            network.address,
            matches!(
                &network.connection_mode,
                ConnectionMode::Online {
                    prevent_proxy_connections: true
                }
            )
        );
        let action_observation = match mode {
            M3InstalledPlayerSessionMode::TransportOnly
            | M3InstalledPlayerSessionMode::ConcurrentTransportOnly
            | M3InstalledPlayerSessionMode::OnlineTransportOnly
            | M3InstalledPlayerSessionMode::PrepareSavedGlass
            | M3InstalledPlayerSessionMode::VerifySavedAir { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly { .. }
            | M3InstalledPlayerSessionMode::VerifySavedGlass { .. }
            | M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly { .. }
            | M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirAndInventory { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAir { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGlass { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGold { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory { .. }
            | M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery { .. }
            | M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery { .. } => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::disabled()
            }
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_world_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    2,
                )?
            }
            M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_world_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    2,
                )?
            }
            M3InstalledPlayerSessionMode::OfflineDurableStonePlacement { .. }
            | M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash { .. } => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_single_stone_placement_receipt_count(1)?
            }
            M3InstalledPlayerSessionMode::GlassBreak
            | M3InstalledPlayerSessionMode::OnlineGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
            | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
            | M3InstalledPlayerSessionMode::GlassBreakThenReconnect => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_world_receipt_count(
                    if matches!(
                        *mode,
                        M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak
                            | M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash
                            | M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
                    ) {
                        rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::GoldBlock
                    } else {
                        rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air
                    },
                    1,
                )?
            }
            M3InstalledPlayerSessionMode::InventoryCallback => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    1,
                )?
            }
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback => {
                let observation = rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    1,
                )?;
                if concurrent_action_start_overlap {
                    observation.with_maximum_operation_count(2)?
                } else {
                    observation
                }
            }
            M3InstalledPlayerSessionMode::OnlineInventoryCallback
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash
            | M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection
            | M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    1,
                )?
            }
            M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    1,
                )?
            }
            M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault => {
                rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                    rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                    1,
                )?
            }
        };
        return Ok(Some(M3PlayerSessionConfig {
            network,
            failure_injection: rs_fabric_runtime::m3_player_transport::FailureInjection::None,
            session_limit: Some(required_sessions_for_m3_player_session(
                *mode,
                concurrent_action_start_overlap,
            )),
            max_active_sessions: max_active_sessions_for_m3_player_session(
                *mode,
                concurrent_action_start_overlap,
            ),
            pause_packet_drain_after_player_action: false,
            action_observation,
        }));
    }

    let embedded_runtime_requested = env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG").is_some();
    let player_session_mode =
        env::var("RS_FABRIC_PHASE4_MODE").as_deref() == Ok("m3-rust-player-session");
    if !embedded_command_requested || !embedded_runtime_requested || !player_session_mode {
        return Ok(None);
    }

    let network = try_network_settings()?;
    let failure_injection = rs_fabric_runtime::m3_player_transport::parse_failure_injection(
        env::var("RS_FABRIC_PHASE4_M3_INJECT_TRANSPORT_FAILURE_BEFORE_SERVER_START")
            .ok()
            .as_deref(),
        env::var("RS_FABRIC_PHASE4_M3_INJECT_TRANSPORT_FAILURE_AFTER_ACKS")
            .ok()
            .as_deref(),
    )?;
    let required_sessions = rs_fabric_runtime::m3_player_transport::parse_required_sessions(
        env::var("RS_FABRIC_PHASE4_M3_REQUIRED_SESSIONS")
            .ok()
            .as_deref(),
    )?;
    let max_active_sessions = rs_fabric_runtime::m3_player_transport::parse_max_active_sessions(
        env::var("RS_FABRIC_PHASE4_M3_MAX_ACTIVE_SESSIONS")
            .ok()
            .as_deref(),
        required_sessions,
    )?;
    println!(
        "RS_FABRIC_M3_PLAYER_SESSION_LIMITS source=phase4-environment required_sessions={required_sessions} max_active_sessions={max_active_sessions}"
    );
    let pause_packet_drain_after_player_action =
        rs_fabric_runtime::m3_player_transport::parse_queue_drain_pause(
            env::var("RS_FABRIC_PHASE4_M3_PAUSE_PACKET_DRAIN_AFTER_PLAYER_ACTION")
                .ok()
                .as_deref(),
        )?;
    let player_action_probe = env::var("RS_FABRIC_M3_PLAYER_ACTION_PROBE").as_deref() == Ok("1");
    let require_player_action_world_receipt =
        rs_fabric_runtime::m3_player_transport::require_player_action_world_receipt(
            player_action_probe,
            env::var("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_PROBE").as_deref() == Ok("1"),
        )?;
    let fabric_mod_mutation_probe =
        env::var("RS_FABRIC_M3_PLAYER_FABRIC_MOD_MUTATION").as_deref() == Ok("1");
    let expected_world_snapshot =
        rs_fabric_runtime::m3_player_transport::world_snapshot_expectation(
            player_action_probe,
            fabric_mod_mutation_probe,
        )?;
    let action_observation =
        rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::from_snapshot_probe(
            expected_world_snapshot,
            require_player_action_world_receipt,
        )?;
    Ok(Some(M3PlayerSessionConfig {
        network,
        failure_injection,
        session_limit: Some(required_sessions),
        max_active_sessions,
        pause_packet_drain_after_player_action,
        action_observation,
    }))
}

#[cfg(feature = "jvm-callback")]
fn reject_ambient_jvm_option_variables(mut is_set: impl FnMut(&str) -> bool) -> Result<(), String> {
    for name in ["JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"] {
        if is_set(name) {
            return Err(format!(
                "installed M3 server profiles reject ambient {name} because it can override the verified JVM launch"
            ));
        }
    }
    Ok(())
}

#[cfg(feature = "jvm-callback")]
fn reject_m3_hybrid_test_environment(
    offline_loopback: bool,
    rust_player_action_once: bool,
) -> Result<(), String> {
    validate_m3_hybrid_environment(
        env::vars_os().map(|(name, value)| {
            (
                name.to_string_lossy().into_owned(),
                value.to_string_lossy().into_owned(),
            )
        }),
        offline_loopback,
        rust_player_action_once,
    )
}

#[cfg(feature = "jvm-callback")]
fn ensure_m3_hybrid_network_bind_available(address: SocketAddr) -> Result<(), String> {
    if address.port() == 0 {
        return Err("--m3-hybrid-server requires a nonzero RS_FABRIC_BIND port".into());
    }
    std::net::TcpListener::bind(address)
        .map(drop)
        .map_err(|error| {
            format!(
                "--m3-hybrid-server cannot verify Rust listener {address} is available before JVM startup: {error}"
            )
        })
}

#[cfg(feature = "jvm-callback")]
fn m3_hybrid_network_settings(
    bind: &str,
    offline_loopback: bool,
) -> Result<NetworkSettings, String> {
    let mut network = make_network_settings(Some(bind), offline_loopback)?;
    if network.address.port() == 0 {
        return Err("--m3-hybrid-server requires a nonzero RS_FABRIC_BIND port".into());
    }
    if !offline_loopback {
        network.connection_mode = ConnectionMode::Online {
            prevent_proxy_connections: false,
        };
    }
    Ok(network)
}

#[cfg(feature = "jvm-callback")]
fn validate_m3_hybrid_environment(
    variables: impl IntoIterator<Item = (String, String)>,
    offline_loopback: bool,
    rust_player_action_once: bool,
) -> Result<(), String> {
    const ALLOWED_RS_FABRIC_VARIABLES: &[&str] = &[
        "RS_FABRIC_BIND",
        "RS_FABRIC_JDK17_HOME",
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR",
    ];
    const REGION_FORCE_FAILURE: &str = "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";
    const REGION_FORCE_FAILURE_BOUNDARIES: &[&str] = &["region-file", "region-directory"];
    const PARTICIPANT_FORCE_FAILURE: &str =
        "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE";
    const PARTICIPANT_FORCE_FAILURE_BOUNDARIES: &[&str] = &[
        "participant-file",
        "participant-directory",
        "participant-published-directory",
    ];
    // Live probe for the direct WorldChunk write guard. Admitted only with the offline loopback
    // once fixture; the Java probe is also inert unless the durable Rust-mutation fixture is active.
    const DIRECT_CHUNK_WRITE_PROBE: &str = "RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE";
    let variables = variables.into_iter().collect::<Vec<_>>();
    if variables
        .iter()
        .filter(|(name, _)| name == REGION_FORCE_FAILURE || name == PARTICIPANT_FORCE_FAILURE)
        .count()
        > 1
    {
        return Err(
            "--m3-hybrid-server accepts only one durability force failure boundary at a time"
                .into(),
        );
    }
    for (name, value) in variables {
        if name == REGION_FORCE_FAILURE {
            if offline_loopback
                && rust_player_action_once
                && REGION_FORCE_FAILURE_BOUNDARIES.contains(&value.as_str())
            {
                continue;
            }
            return Err(format!(
                "--m3-hybrid-server accepts {REGION_FORCE_FAILURE}=region-file or region-directory only with --offline-loopback --rust-player-action-once"
            ));
        }
        if name == PARTICIPANT_FORCE_FAILURE {
            if offline_loopback
                && rust_player_action_once
                && PARTICIPANT_FORCE_FAILURE_BOUNDARIES.contains(&value.as_str())
            {
                continue;
            }
            return Err(format!(
                "--m3-hybrid-server accepts {PARTICIPANT_FORCE_FAILURE}=participant-file, participant-directory, or participant-published-directory only with --offline-loopback --rust-player-action-once"
            ));
        }
        if name == DIRECT_CHUNK_WRITE_PROBE {
            if offline_loopback && rust_player_action_once && value == "1" {
                continue;
            }
            return Err(format!(
                "--m3-hybrid-server accepts {DIRECT_CHUNK_WRITE_PROBE}=1 only with --offline-loopback --rust-player-action-once"
            ));
        }
        if name.starts_with("RS_FABRIC_") && !ALLOWED_RS_FABRIC_VARIABLES.contains(&name.as_str()) {
            return Err(format!(
                "--m3-hybrid-server rejects unsupported profile, probe, and fault environment variable {name}; unset it before startup"
            ));
        }
    }
    Ok(())
}

fn network_settings() -> NetworkSettings {
    try_network_settings().unwrap_or_else(|error| panic!("invalid network configuration: {error}"))
}

fn try_network_settings() -> Result<NetworkSettings, String> {
    let bind = env::var("RS_FABRIC_BIND").ok();
    let offline_auth = env::var("RS_FABRIC_OFFLINE_AUTH").is_ok_and(|value| value == "1");
    make_network_settings(bind.as_deref(), offline_auth)
}

fn make_network_settings(
    bind: Option<&str>,
    offline_auth: bool,
) -> Result<NetworkSettings, String> {
    let mut settings = NetworkSettings::default();

    let address = match bind {
        Some(address) => SocketAddr::from_str(address)
            .map_err(|error| format!("invalid RS_FABRIC_BIND {address:?}: {error}"))?,
        None if offline_auth => SocketAddr::from(([127, 0, 0, 1], settings.address.port())),
        None => settings.address,
    };

    if offline_auth && !address.ip().is_loopback() {
        return Err(format!(
            "RS_FABRIC_OFFLINE_AUTH=1 requires a loopback RS_FABRIC_BIND address, got {address}"
        ));
    }
    if offline_auth {
        settings.connection_mode = ConnectionMode::Offline;
    }
    settings.address = address;

    Ok(settings)
}

#[cfg(test)]
mod tests {
    use std::{net::SocketAddr, path::Path};

    use valence::network::{ConnectionMode, NetworkSettings};

    use super::{
        m3_installed_profile_java_online_mode, m3_installed_profile_network_settings,
        m3_installed_profile_offline_auth, m3_installed_profile_uses_durable_player_action_commit,
        m3_installed_profile_uses_online_auth, make_network_settings, parse_runtime_command,
        validate_m3_test_probe_environment, M3InstalledPlayerSessionMode, RuntimeCommand,
    };

    #[cfg(feature = "jvm-callback")]
    use super::{
        embedded_fabric_server_start_timed_out, embedded_fabric_server_stop_timed_out,
        ensure_m3_hybrid_network_bind_available, m3_failure_recovery_action,
        m3_hybrid_network_settings, m3_hybrid_player_action_observation,
        m3_startup_authority_rejection_is_expected, m3_tick_gate_failure_is_expected,
        m3_tick_gate_requires_world_commit_receipt, max_active_sessions_for_m3_player_session,
        parse_m3_java_world_authority, parse_m3_rust_world_time,
        parse_m3_rust_world_time_state_divergence, reject_ambient_jvm_option_variables,
        require_m3_action_smoke_fixture, required_sessions_for_m3_player_session,
        validate_m3_hybrid_environment, M3FailureRecoveryAction, Phase4SmokeMode,
        M3_ACTION_SMOKE_FIXTURE_MARKER, M3_ACTION_SMOKE_FIXTURE_MARKER_CONTENT,
    };

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_command_requires_a_bounded_active_session_limit() {
        let command = parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "16".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3HybridServer {
                server_directory,
                max_active_sessions: 16,
                offline_loopback: false,
                rust_player_action_once: false,
                rust_player_action_repeat: false,
                rust_player_action_repeat_with_fabric_after: false,
                recover_missing_checkpoint_as_java: false,
            } if server_directory == Path::new("/srv/fabric")
        ));

        let action_command = parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--rust-player-action-once".into(),
                "--offline-loopback".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            action_command,
            RuntimeCommand::M3HybridServer {
                offline_loopback: true,
                rust_player_action_once: true,
                ..
            }
        ));

        for invalid_limit in ["0", "17", "many"] {
            assert!(parse_runtime_command(
                [
                    "--m3-hybrid-server".into(),
                    "/srv/fabric".into(),
                    invalid_limit.into(),
                ]
                .into_iter(),
            )
            .is_err());
        }
        assert!(parse_runtime_command(
            ["--m3-hybrid-server".into(), "/srv/fabric".into()].into_iter(),
        )
        .is_err());
        assert!(parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "unexpected".into(),
            ]
            .into_iter(),
        )
        .is_err());
        for duplicate_option in [
            "--offline-loopback",
            "--rust-player-action-once",
            "--rust-player-action-repeat",
            "--rust-player-action-repeat-with-fabric-after",
        ] {
            assert!(parse_runtime_command(
                [
                    "--m3-hybrid-server".into(),
                    "/srv/fabric".into(),
                    "1".into(),
                    duplicate_option.into(),
                    duplicate_option.into(),
                ]
                .into_iter(),
            )
            .is_err());
        }
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_repeat_is_offline_and_exclusive_with_once() {
        let repeat = parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--rust-player-action-repeat".into(),
                "--offline-loopback".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let RuntimeCommand::M3HybridServer {
            offline_loopback,
            rust_player_action_once,
            rust_player_action_repeat,
            ..
        } = repeat
        else {
            panic!("repeat profile did not parse as an M3 Hybrid server command");
        };
        assert!(offline_loopback);
        assert!(!rust_player_action_once);
        assert!(rust_player_action_repeat);

        assert!(parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--rust-player-action-repeat".into(),
            ]
            .into_iter(),
        )
        .unwrap_err()
        .contains("requires --offline-loopback"));

        assert!(parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--offline-loopback".into(),
                "--rust-player-action-once".into(),
                "--rust-player-action-repeat".into(),
            ]
            .into_iter(),
        )
        .unwrap_err()
        .contains("mutually exclusive"));

        for (name, value) in [
            (
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE",
                "region-file",
            ),
            (
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
                "participant-file",
            ),
        ] {
            assert!(validate_m3_hybrid_environment(
                [(name.to_string(), value.to_string())],
                true,
                false,
            )
            .unwrap_err()
            .contains("--rust-player-action-once"));
        }
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn direct_chunk_write_probe_is_admitted_only_by_the_offline_once_fixture() {
        let probe = "RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE";
        let variable = |value: &str| [(probe.to_string(), value.to_string())];

        assert!(validate_m3_hybrid_environment(variable("1"), true, true).is_ok());
        for (offline, once, value) in [
            (true, false, "1"),
            (false, true, "1"),
            (true, true, "0"),
            (true, true, ""),
        ] {
            let error = validate_m3_hybrid_environment(variable(value), offline, once).unwrap_err();
            assert!(error.contains(probe), "{error}");
        }
        // The one admitted name does not open the allowlist for other unknown RS_FABRIC_* variables.
        let unknown = [(
            "RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE_EXTRA".to_string(),
            "1".to_string(),
        )];
        assert!(validate_m3_hybrid_environment(unknown, true, true)
            .unwrap_err()
            .contains("unsupported profile, probe, and fault environment variable"));
        let other = [("RS_FABRIC_M3_UNREVIEWED_PROBE".to_string(), "1".to_string())];
        assert!(validate_m3_hybrid_environment(other, true, true)
            .unwrap_err()
            .contains("unsupported profile, probe, and fault environment variable"));
    }

    #[test]
    fn missing_checkpoint_java_recovery_requires_an_explicit_offline_repeat_profile() {
        let recover = "--recover-missing-checkpoint-as-java";
        let parse = |flags: &[&str]| {
            parse_runtime_command(
                ["--m3-hybrid-server", "/srv/fabric", "1"]
                    .into_iter()
                    .chain(flags.iter().copied())
                    .map(std::ffi::OsString::from),
            )
        };
        for repeat in [
            "--rust-player-action-repeat",
            "--rust-player-action-repeat-with-fabric-after",
        ] {
            assert!(matches!(
                parse(&[repeat, "--offline-loopback", recover]).unwrap(),
                RuntimeCommand::M3HybridServer {
                    recover_missing_checkpoint_as_java: true,
                    ..
                }
            ));
            assert!(parse(&[repeat, recover]).is_err());
            assert!(parse(&[repeat, "--offline-loopback", recover, recover]).is_err());
        }
        assert!(parse(&["--offline-loopback", recover]).is_err());
        assert!(parse(&["--offline-loopback", "--rust-player-action-once", recover]).is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_known_fabric_after_is_offline_and_exclusive() {
        let known = parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--rust-player-action-repeat-with-fabric-after".into(),
                "--offline-loopback".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let RuntimeCommand::M3HybridServer {
            offline_loopback,
            rust_player_action_once,
            rust_player_action_repeat,
            rust_player_action_repeat_with_fabric_after,
            ..
        } = known
        else {
            panic!("known Fabric AFTER profile did not parse as an M3 Hybrid server command");
        };
        assert!(offline_loopback);
        assert!(!rust_player_action_once);
        assert!(!rust_player_action_repeat);
        assert!(rust_player_action_repeat_with_fabric_after);

        assert!(parse_runtime_command(
            [
                "--m3-hybrid-server".into(),
                "/srv/fabric".into(),
                "1".into(),
                "--rust-player-action-repeat-with-fabric-after".into(),
            ]
            .into_iter(),
        )
        .unwrap_err()
        .contains("--offline-loopback"));

        for mixed in ["--rust-player-action-once", "--rust-player-action-repeat"] {
            assert!(parse_runtime_command(
                [
                    "--m3-hybrid-server".into(),
                    "/srv/fabric".into(),
                    "1".into(),
                    "--offline-loopback".into(),
                    "--rust-player-action-repeat-with-fabric-after".into(),
                    mixed.into(),
                ]
                .into_iter(),
            )
            .unwrap_err()
            .contains("mutually exclusive"));
        }

        for (name, value) in [
            (
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE",
                "region-file",
            ),
            (
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
                "participant-file",
            ),
        ] {
            assert!(validate_m3_hybrid_environment(
                [(name.to_string(), value.to_string())],
                true,
                false,
            )
            .unwrap_err()
            .contains("--rust-player-action-once"));
        }
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_hybrid_action_observation_distinguishes_repeat_from_once() {
        assert_eq!(
            m3_hybrid_player_action_observation(false, false, false).unwrap(),
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::disabled()
        );
        assert_eq!(
            m3_hybrid_player_action_observation(true, false, false).unwrap(),
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::with_exact_world_receipt_count(
                rs_fabric_runtime::m3_player_transport::M3WorldSnapshotExpectation::Air,
                1,
            )
            .unwrap()
        );
        assert_eq!(
            m3_hybrid_player_action_observation(false, true, false).unwrap(),
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::repeated_glass_break_receipts()
        );
        assert_eq!(
            m3_hybrid_player_action_observation(false, false, true).unwrap(),
            rs_fabric_runtime::m3_player_transport::M3PlayerActionObservation::repeated_known_fabric_after_receipts()
        );
        assert_ne!(
            m3_hybrid_player_action_observation(false, true, false).unwrap(),
            m3_hybrid_player_action_observation(false, false, true).unwrap()
        );
        assert_ne!(
            m3_hybrid_player_action_observation(false, false, true).unwrap(),
            m3_hybrid_player_action_observation(true, false, false).unwrap()
        );
        assert!(m3_hybrid_player_action_observation(true, true, false).is_err());
        assert!(m3_hybrid_player_action_observation(false, true, true).is_err());
        assert!(m3_hybrid_player_action_observation(true, false, true).is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_restricts_force_failure_to_offline_one_action_profile() {
        let base_variables = [
            ("RS_FABRIC_BIND".to_string(), "127.0.0.1:25565".to_string()),
            ("RS_FABRIC_JDK17_HOME".to_string(), "/jdk17".to_string()),
            (
                "RS_FABRIC_RUNTIME_ARTIFACTS_DIR".to_string(),
                "/artifacts".to_string(),
            ),
            (
                "TMPDIR".to_string(),
                "/home/nico/dev/rs-fabric-cache/tmp/task-owned".to_string(),
            ),
        ];
        assert!(validate_m3_hybrid_environment(base_variables.clone(), false, false).is_ok());

        for boundary in ["region-file", "region-directory"] {
            let region_force_failure = [(
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                boundary.to_string(),
            )];
            assert!(
                validate_m3_hybrid_environment(region_force_failure.clone(), true, true,).is_ok()
            );
            for (offline_loopback, rust_player_action_once) in
                [(false, false), (false, true), (true, false)]
            {
                assert!(validate_m3_hybrid_environment(
                    region_force_failure.clone(),
                    offline_loopback,
                    rust_player_action_once,
                )
                .is_err());
            }
        }

        let participant_force_failure = [(
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
            "participant-published-directory".to_string(),
        )];
        assert!(
            validate_m3_hybrid_environment(participant_force_failure.clone(), true, true).is_ok()
        );
        let participant_file_failure = [(
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
            "participant-file".to_string(),
        )];
        assert!(
            validate_m3_hybrid_environment(participant_file_failure.clone(), true, true).is_ok()
        );
        for (offline_loopback, rust_player_action_once) in
            [(false, false), (false, true), (true, false)]
        {
            assert!(validate_m3_hybrid_environment(
                participant_file_failure.clone(),
                offline_loopback,
                rust_player_action_once,
            )
            .is_err());
        }
        let participant_directory_failure = [(
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
            "participant-directory".to_string(),
        )];
        assert!(
            validate_m3_hybrid_environment(participant_directory_failure.clone(), true, true,)
                .is_ok()
        );
        for (offline_loopback, rust_player_action_once) in
            [(false, false), (false, true), (true, false)]
        {
            assert!(validate_m3_hybrid_environment(
                participant_directory_failure.clone(),
                offline_loopback,
                rust_player_action_once,
            )
            .is_err());
        }
        let ambiguous_force_failures = [
            (
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                "region-directory".to_string(),
            ),
            (
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
                "participant-published-directory".to_string(),
            ),
        ];
        assert!(
            validate_m3_hybrid_environment(ambiguous_force_failures.clone(), true, true)
                .unwrap_err()
                .contains("only one durability force failure boundary")
        );
        assert!(validate_m3_hybrid_environment(
            ambiguous_force_failures.into_iter().rev(),
            true,
            true,
        )
        .is_err());
        let mixed_participant_directory_failures = [
            (
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                "region-directory".to_string(),
            ),
            (
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
                "participant-directory".to_string(),
            ),
        ];
        assert!(validate_m3_hybrid_environment(
            mixed_participant_directory_failures.clone(),
            true,
            true,
        )
        .is_err());
        assert!(validate_m3_hybrid_environment(
            mixed_participant_directory_failures.into_iter().rev(),
            true,
            true,
        )
        .is_err());
        for (offline_loopback, rust_player_action_once) in
            [(false, false), (false, true), (true, false)]
        {
            assert!(validate_m3_hybrid_environment(
                participant_force_failure.clone(),
                offline_loopback,
                rust_player_action_once,
            )
            .is_err());
        }

        for invalid_value in ["playerdata-file", "region", "", "REGION-FILE"] {
            assert!(validate_m3_hybrid_environment(
                [(
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                    invalid_value.to_string(),
                )],
                true,
                true,
            )
            .is_err());
        }
        for invalid_value in ["staging-directory", "", "PUBLISHED-DIRECTORY"] {
            assert!(validate_m3_hybrid_environment(
                [(
                    "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE".to_string(),
                    invalid_value.to_string(),
                )],
                true,
                true,
            )
            .is_err());
        }

        for unsupported_name in [
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
            "RS_FABRIC_PHASE4_MODE",
            "RS_FABRIC_OFFLINE_AUTH",
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK",
            "RS_FABRIC_PHASE8_PROMOTION_FORCE_SAVE_FAILURE",
        ] {
            assert!(validate_m3_hybrid_environment(
                [(unsupported_name.to_string(), "1".to_string())],
                true,
                true,
            )
            .is_err());
        }
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_fails_before_jvm_start_when_rust_listener_is_occupied() {
        let occupied = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = occupied.local_addr().unwrap();
        assert!(ensure_m3_hybrid_network_bind_available(address)
            .unwrap_err()
            .contains("before JVM startup"));
        drop(occupied);
        assert!(ensure_m3_hybrid_network_bind_available(address).is_ok());
        assert!(
            ensure_m3_hybrid_network_bind_available("127.0.0.1:0".parse().unwrap())
                .unwrap_err()
                .contains("nonzero")
        );
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn persistent_m3_server_accepts_public_online_listener_and_rejects_ephemeral_port() {
        let network = m3_hybrid_network_settings("0.0.0.0:25566", false).unwrap();
        assert_eq!(network.address, "0.0.0.0:25566".parse().unwrap());
        assert!(matches!(
            network.connection_mode,
            ConnectionMode::Online { .. }
        ));
        assert!(m3_hybrid_network_settings("127.0.0.1:0", false).is_err());
        let loopback = m3_hybrid_network_settings("127.0.0.1:25566", true).unwrap();
        assert_eq!(loopback.address, "127.0.0.1:25566".parse().unwrap());
        assert!(matches!(loopback.connection_mode, ConnectionMode::Offline));
        assert!(m3_hybrid_network_settings("0.0.0.0:25566", true).is_err());
    }

    #[test]
    fn online_auth_preserves_valence_default_bind() {
        let settings = make_network_settings(None, false).unwrap();
        assert_eq!(settings.address, NetworkSettings::default().address);
    }

    #[test]
    fn installed_profile_durable_abort_ack_setting_matches_java_durable_action_policy() {
        assert!(m3_installed_profile_uses_durable_player_action_commit(
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback
        ));
        assert!(m3_installed_profile_uses_durable_player_action_commit(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak
        ));
        assert!(m3_installed_profile_uses_durable_player_action_commit(
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel
        ));
        assert!(!m3_installed_profile_uses_durable_player_action_commit(
            M3InstalledPlayerSessionMode::OnlineInventoryCallback
        ));
        assert!(!m3_installed_profile_uses_durable_player_action_commit(
            M3InstalledPlayerSessionMode::GlassBreak
        ));
    }

    #[test]
    fn offline_auth_defaults_to_loopback() {
        let settings = make_network_settings(None, true).unwrap();
        assert!(settings.address.ip().is_loopback());
        assert!(matches!(settings.connection_mode, ConnectionMode::Offline));
    }

    #[test]
    fn offline_auth_rejects_external_bind_addresses() {
        let error = make_network_settings(Some("0.0.0.0:25565"), true)
            .err()
            .expect("offline auth must reject non-loopback addresses");
        assert!(error.contains("requires a loopback"));
    }

    #[test]
    fn offline_auth_accepts_explicit_loopback_bind() {
        let settings = make_network_settings(Some("127.0.0.1:25566"), true).unwrap();
        assert_eq!(
            settings.address,
            "127.0.0.1:25566".parse::<SocketAddr>().unwrap()
        );
    }

    #[test]
    fn installed_m3_online_profile_uses_online_auth_on_loopback_only() {
        let settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineTransportOnly,
            "127.0.0.1:25567",
            None,
        )
        .unwrap();
        assert_eq!(
            settings.address,
            "127.0.0.1:25567".parse::<SocketAddr>().unwrap()
        );
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));

        let error = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineTransportOnly,
            "0.0.0.0:25567",
            None,
        )
        .err()
        .expect("online profile must reject a non-loopback bind");
        assert!(error.contains("require a loopback"));
    }

    #[test]
    fn installed_m3_java_listener_mode_matches_rust_session_auth_mode() {
        for mode in [
            M3InstalledPlayerSessionMode::OnlineTransportOnly,
            M3InstalledPlayerSessionMode::OnlineGlassBreak,
            M3InstalledPlayerSessionMode::OnlineDurableGlassBreak,
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak,
            M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash,
            M3InstalledPlayerSessionMode::OnlineInventoryCallback,
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback,
            M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash,
            M3InstalledPlayerSessionMode::OnlineVerifySavedAir {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::OnlineVerifySavedGlass {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::OnlineVerifySavedGold {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery {
                position: (1, 2, 3),
            },
        ] {
            assert!(m3_installed_profile_uses_online_auth(mode), "{mode:?}");
            assert!(m3_installed_profile_java_online_mode(mode), "{mode:?}");
            assert!(
                !m3_installed_profile_offline_auth(mode, None).unwrap(),
                "{mode:?}"
            );
        }

        for mode in [
            M3InstalledPlayerSessionMode::TransportOnly,
            M3InstalledPlayerSessionMode::ConcurrentTransportOnly,
            M3InstalledPlayerSessionMode::GlassBreak,
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak,
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection,
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash,
            M3InstalledPlayerSessionMode::PrepareSavedGlass,
            M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::VerifySavedGlass {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery {
                position: (1, 2, 3),
            },
            M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
                position: (1, 2, 3),
            },
        ] {
            assert!(!m3_installed_profile_uses_online_auth(mode), "{mode:?}");
            assert!(!m3_installed_profile_java_online_mode(mode), "{mode:?}");
            assert!(
                m3_installed_profile_offline_auth(mode, Some("1")).unwrap(),
                "{mode:?}"
            );
        }
    }

    #[test]
    fn installed_m3_playerdata_force_failure_probe_is_exactly_scoped() {
        let failure_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure;
        let force_failure_environment = vec![(
            "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
            "playerdata-file".to_string(),
        )];
        assert!(validate_m3_test_probe_environment(
            failure_mode,
            force_failure_environment.clone()
        )
        .is_ok());

        let missing_injection = validate_m3_test_probe_environment(failure_mode, []);
        assert!(missing_injection.unwrap_err().contains(
            "requires RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE=playerdata-file"
        ));

        let wrong_injection_value = validate_m3_test_probe_environment(
            failure_mode,
            vec![(
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                "region".to_string(),
            )],
        );
        assert!(wrong_injection_value.is_err());

        let extra_probe = validate_m3_test_probe_environment(
            failure_mode,
            [
                force_failure_environment[0].clone(),
                (
                    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT".to_string(),
                    "delay".to_string(),
                ),
            ],
        );
        assert!(extra_probe.is_err());

        let regular_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;
        assert!(validate_m3_test_probe_environment(
            regular_mode,
            [
                (
                    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT".to_string(),
                    "delay".to_string(),
                ),
                (
                    "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS".to_string(),
                    "52000".to_string(),
                ),
                (
                    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE".to_string(),
                    "/evidence/arm".to_string(),
                ),
                (
                    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE".to_string(),
                    "/evidence/active".to_string(),
                ),
            ]
        )
        .is_ok());
        assert!(
            validate_m3_test_probe_environment(regular_mode, force_failure_environment).is_err()
        );
        for boundary in ["region-file", "region-directory"] {
            assert!(validate_m3_test_probe_environment(
                regular_mode,
                [(
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                    boundary.to_string(),
                )]
            )
            .is_ok());
            assert!(validate_m3_test_probe_environment(
                failure_mode,
                [(
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE".to_string(),
                    boundary.to_string(),
                )]
            )
            .is_err());
        }
        assert!(validate_m3_test_probe_environment(
            failure_mode,
            [("RS_FABRIC_PHASE4_MODE".to_string(), "tick".to_string())]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_playerdata_receipt_rejection_probe_is_exactly_scoped() {
        const REJECTION_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT";
        let rejection_mode =
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection;
        let exact_probe = [(
            REJECTION_ENVIRONMENT.to_string(),
            "operation-sequence".to_string(),
        )];
        assert!(validate_m3_test_probe_environment(rejection_mode, exact_probe.clone()).is_ok());
        assert!(validate_m3_test_probe_environment(rejection_mode, [])
            .unwrap_err()
            .contains(
                "requires RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT=operation-sequence"
            ));
        assert!(validate_m3_test_probe_environment(
            rejection_mode,
            [(REJECTION_ENVIRONMENT.to_string(), "world-id".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            exact_probe
        )
        .is_err());
    }

    #[test]
    fn installed_m3_sequential_durable_probe_environment_is_exactly_scoped() {
        const CROSS_TARGET: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE";
        const CROSS_POSITION: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION";
        const ACTION_DIMENSION: &str = "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION";
        const ACTION_PREPARE_POSITION: &str = "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION";
        const SAME_CELL_FALLBACK: &str = "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE";
        let action = M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak;
        let fabric_callback_action =
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel;
        let java_fallback_action =
            M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak;
        let recovery = M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
            position: (4, 70, -8),
        };
        assert!(validate_m3_test_probe_environment(
            action,
            [(CROSS_TARGET.to_string(), "1".to_string())]
        )
        .is_ok());
        for dimension in ["minecraft:the_nether", "minecraft:the_end"] {
            assert!(validate_m3_test_probe_environment(
                action,
                [
                    (CROSS_TARGET.to_string(), "1".to_string()),
                    (ACTION_DIMENSION.to_string(), dimension.to_string()),
                ]
            )
            .is_ok());
            assert!(validate_m3_test_probe_environment(
                recovery,
                [
                    (CROSS_TARGET.to_string(), "1".to_string()),
                    (CROSS_POSITION.to_string(), "4,70,-8".to_string()),
                    (ACTION_DIMENSION.to_string(), dimension.to_string()),
                ]
            )
            .is_ok());
        }
        for dimension in [
            "minecraft:overworld",
            "modded:moon",
            "minecraft:the_nether/",
        ] {
            assert!(validate_m3_test_probe_environment(
                action,
                [
                    (CROSS_TARGET.to_string(), "1".to_string()),
                    (ACTION_DIMENSION.to_string(), dimension.to_string()),
                ]
            )
            .is_err());
        }
        let end_prepare_position = [
            (CROSS_TARGET.to_string(), "1".to_string()),
            (
                ACTION_DIMENSION.to_string(),
                "minecraft:the_end".to_string(),
            ),
            (ACTION_PREPARE_POSITION.to_string(), "100,200,0".to_string()),
        ];
        assert!(validate_m3_test_probe_environment(action, end_prepare_position.clone()).is_ok());
        assert!(validate_m3_test_probe_environment(
            fabric_callback_action,
            [
                (
                    "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL".to_string(),
                    "overworld-nether-end".to_string(),
                ),
                end_prepare_position[1].clone(),
                end_prepare_position[2].clone(),
            ],
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            fabric_callback_action,
            [
                (
                    "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL".to_string(),
                    "overworld-nether-end".to_string(),
                ),
                end_prepare_position[0].clone(),
                end_prepare_position[1].clone(),
            ],
        )
        .is_err());
        assert!(
            validate_m3_test_probe_environment(recovery, end_prepare_position.clone()).is_err()
        );
        assert!(validate_m3_test_probe_environment(
            fabric_callback_action,
            [
                (
                    "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL".to_string(),
                    "overworld-nether-end".to_string(),
                ),
                end_prepare_position[0].clone(),
                end_prepare_position[1].clone(),
                end_prepare_position[2].clone(),
            ],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_nether".to_string()
                ),
                (ACTION_PREPARE_POSITION.to_string(), "100,200,0".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string()
                ),
                (ACTION_PREPARE_POSITION.to_string(), "100,200,1".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            java_fallback_action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (SAME_CELL_FALLBACK.to_string(), "1".to_string()),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string(),
                ),
                (ACTION_PREPARE_POSITION.to_string(), "100,200,0".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(action, []).is_err());
        assert!(validate_m3_test_probe_environment(
            java_fallback_action,
            [(CROSS_TARGET.to_string(), "1".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            java_fallback_action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (SAME_CELL_FALLBACK.to_string(), "1".to_string()),
            ]
        )
        .is_ok());
        const JAVA_FALLBACK_CRASH: &str = "RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE";
        assert!(validate_m3_test_probe_environment(
            java_fallback_action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (SAME_CELL_FALLBACK.to_string(), "1".to_string()),
                (JAVA_FALLBACK_CRASH.to_string(), "1".to_string()),
            ]
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (JAVA_FALLBACK_CRASH.to_string(), "1".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            java_fallback_action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (SAME_CELL_FALLBACK.to_string(), "1".to_string()),
                (JAVA_FALLBACK_CRASH.to_string(), "true".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(java_fallback_action, []).is_err());
        assert!(validate_m3_test_probe_environment(
            action,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (CROSS_POSITION.to_string(), "4,70,-8".to_string()),
            ]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            recovery,
            [
                (CROSS_TARGET.to_string(), "1".to_string()),
                (CROSS_POSITION.to_string(), "4,70,-8".to_string()),
            ]
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            recovery,
            [(CROSS_TARGET.to_string(), "1".to_string())]
        )
        .is_err());
        for position in ["+4,70,-8", "04,70,-8", "4,320,-8", "4,70"] {
            assert!(validate_m3_test_probe_environment(
                recovery,
                [
                    (CROSS_TARGET.to_string(), "1".to_string()),
                    (CROSS_POSITION.to_string(), position.to_string()),
                ]
            )
            .is_err());
        }
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            [(CROSS_TARGET.to_string(), "1".to_string())]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_dimension_travel_probe_is_transport_only_or_exact_durable_end_action() {
        const DIMENSION_TRAVEL: &str = "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL";
        const ACTION_DIMENSION: &str = "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION";
        const CROSS_TARGET: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE";
        const REGION_CRASH: &str = "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH";
        const CAPTURE: &str = "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE";
        const EXPECTATIONS: &str = "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS";
        let exact = [(
            DIMENSION_TRAVEL.to_string(),
            "overworld-nether-end".to_string(),
        )];
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            exact.clone(),
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string()
                ),
                (CROSS_TARGET.to_string(), "1".to_string()),
            ],
        )
        .is_ok());
        let callback_region_crash = [
            (
                DIMENSION_TRAVEL.to_string(),
                "overworld-nether-end".to_string(),
            ),
            (
                ACTION_DIMENSION.to_string(),
                "minecraft:the_end".to_string(),
            ),
            (
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION".to_string(),
                "100,200,0".to_string(),
            ),
            (REGION_CRASH.to_string(), "1".to_string()),
        ];
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            callback_region_crash.clone(),
        )
        .is_ok());
        let capture_environment = callback_region_crash
            .iter()
            .cloned()
            .chain(std::iter::once((CAPTURE.to_string(), "1".to_string())))
            .collect::<Vec<_>>();
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            capture_environment.clone(),
        )
        .is_ok());
        let mut wrong_capture_value = capture_environment.clone();
        wrong_capture_value
            .iter_mut()
            .find(|(name, _)| name == CAPTURE)
            .unwrap()
            .1 = "true".to_string();
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            wrong_capture_value,
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            capture_environment.clone(),
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string(),
                ),
                (CAPTURE.to_string(), "1".to_string()),
            ],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            callback_region_crash,
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string()
                ),
            ],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_nether".to_string()
                ),
                (CROSS_TARGET.to_string(), "1".to_string()),
            ],
        )
        .is_err());
        let callback_mode = M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel;
        assert!(validate_m3_test_probe_environment(
            callback_mode,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string()
                ),
            ],
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(callback_mode, exact.clone()).is_err());
        assert!(validate_m3_test_probe_environment(
            callback_mode,
            [
                exact[0].clone(),
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_nether".to_string()
                ),
            ],
        )
        .is_err());
        let first_end_gold_recovery =
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                position: (100, 200, 0),
            };
        let exact_expectations =
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0";
        assert!(validate_m3_test_probe_environment(
            first_end_gold_recovery,
            [
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string(),
                ),
                (EXPECTATIONS.to_string(), exact_expectations.to_string()),
            ],
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                position: (101, 200, 0),
            },
            [
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string(),
                ),
                (EXPECTATIONS.to_string(), exact_expectations.to_string()),
            ],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                position: (100, 200, 0),
            },
            [(EXPECTATIONS.to_string(), exact_expectations.to_string())],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            first_end_gold_recovery,
            [
                (
                    ACTION_DIMENSION.to_string(),
                    "minecraft:the_end".to_string(),
                ),
                (EXPECTATIONS.to_string(), "".to_string()),
            ],
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            callback_mode,
            [(
                ACTION_DIMENSION.to_string(),
                "minecraft:the_end".to_string()
            )],
        )
        .is_err());
        for value in [
            "overworld-end-nether",
            "minecraft:overworld,minecraft:the_nether,minecraft:the_end,",
            "overworld-nether",
            "modded-dimension",
        ] {
            assert!(validate_m3_test_probe_environment(
                M3InstalledPlayerSessionMode::TransportOnly,
                [(DIMENSION_TRAVEL.to_string(), value.to_string())],
            )
            .is_err());
            assert!(validate_m3_test_probe_environment(
                M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
                [
                    (DIMENSION_TRAVEL.to_string(), value.to_string()),
                    (
                        ACTION_DIMENSION.to_string(),
                        "minecraft:the_end".to_string()
                    ),
                    (CROSS_TARGET.to_string(), "1".to_string()),
                ],
            )
            .is_err());
        }
    }

    #[test]
    fn installed_m3_save_timing_probe_requires_an_explicit_opt_in_value() {
        const SAVE_TIMING: &str = "RS_FABRIC_M3_SAVE_TIMING_PROBE";
        let placement = M3InstalledPlayerSessionMode::OfflineDurableStonePlacement {
            support_position: (4, 70, -8),
        };
        assert!(validate_m3_test_probe_environment(placement, []).is_ok());
        assert!(validate_m3_test_probe_environment(
            placement,
            [(SAVE_TIMING.to_string(), "1".to_string())]
        )
        .is_ok());
        for value in ["", "0", "true", "01"] {
            assert!(validate_m3_test_probe_environment(
                placement,
                [(SAVE_TIMING.to_string(), value.to_string())]
            )
            .is_err());
        }
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_concurrent_action_overlap_probe_is_exactly_scoped() {
        let environment = "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP";
        let action = M3InstalledPlayerSessionMode::GlassBreak;
        let exact_probe = [(environment.to_string(), "1".to_string())];

        assert!(validate_m3_test_probe_environment(action, exact_probe.clone()).is_ok());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            exact_probe.clone()
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(
            action,
            [(environment.to_string(), "true".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            exact_probe.clone()
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            exact_probe.clone()
        )
        .is_err());
        for mode in [
            M3InstalledPlayerSessionMode::GlassBreak,
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
        ] {
            assert_eq!(required_sessions_for_m3_player_session(mode, true), 2);
            assert_eq!(max_active_sessions_for_m3_player_session(mode, true), 2);
        }
    }

    #[cfg(not(feature = "jvm-callback"))]
    #[test]
    fn installed_m3_concurrent_action_overlap_probe_requires_jvm_callback_feature() {
        let error = validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::GlassBreak,
            [(
                "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP".to_string(),
                "1".to_string(),
            )],
        )
        .unwrap_err();

        assert!(error.contains("cannot be combined with Phase 4 or M3 test-probe"));
    }

    #[test]
    fn installed_m3_playerdata_force_delay_probe_is_bounded_and_exactly_scoped() {
        const DELAY_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS";
        let durable_inventory_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;

        for delay in ["1", "52000", "120000"] {
            assert!(validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())]
            )
            .is_ok());
        }
        for delay in ["", "0", "-1", "+1", "052000", "120001", " 10", "1s"] {
            let error = validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())],
            )
            .unwrap_err();
            assert!(error.contains("canonical millisecond value from 1 to 120000"));
        }

        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            [(DELAY_ENVIRONMENT.to_string(), "52000".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash,
            [(DELAY_ENVIRONMENT.to_string(), "52000".to_string())]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_region_durability_delay_probe_is_bounded_and_exactly_scoped() {
        const DELAY_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS";
        let durable_inventory_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;

        for delay in ["1", "5000", "120000"] {
            assert!(validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())]
            )
            .is_ok());
        }
        for delay in ["", "0", "-1", "+1", "05000", "120001", " 10", "1s"] {
            let error = validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())],
            )
            .unwrap_err();
            assert!(error.contains("canonical millisecond value from 1 to 120000"));
        }

        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            [(DELAY_ENVIRONMENT.to_string(), "5000".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
            [(DELAY_ENVIRONMENT.to_string(), "5000".to_string())]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_participant_durability_delay_probe_is_bounded_and_exactly_scoped() {
        const DELAY_ENVIRONMENT: &str = "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS";
        let durable_inventory_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;

        for delay in ["1", "5000", "120000"] {
            assert!(validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())]
            )
            .is_ok());
        }
        for delay in ["", "0", "-1", "+1", "05000", "120001", " 10", "1s"] {
            let error = validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(DELAY_ENVIRONMENT.to_string(), delay.to_string())],
            )
            .unwrap_err();
            assert!(error.contains("canonical millisecond value from 1 to 120000"));
        }

        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            [(DELAY_ENVIRONMENT.to_string(), "5000".to_string())]
        )
        .is_err());
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
            [(DELAY_ENVIRONMENT.to_string(), "5000".to_string())]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_inventory_lifecycle_probes_are_exactly_scoped() {
        for name in [
            "RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY",
            "RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD",
            "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF",
        ] {
            let probe = |value: &str| [(name.to_owned(), value.to_owned())];
            let inventory_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;
            assert!(validate_m3_test_probe_environment(inventory_mode, probe("1")).is_ok());
            assert!(validate_m3_test_probe_environment(inventory_mode, probe("true")).is_err());
            assert!(validate_m3_test_probe_environment(
                M3InstalledPlayerSessionMode::TransportOnly,
                probe("1"),
            )
            .is_err());
        }
    }

    #[test]
    fn installed_m3_participant_force_failure_probe_is_exactly_scoped() {
        const FAILURE_ENVIRONMENT: &str =
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE";
        let durable_inventory_mode = M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;

        for boundary in [
            "participant-file",
            "participant-directory",
            "participant-published-directory",
        ] {
            assert!(validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(FAILURE_ENVIRONMENT.to_string(), boundary.to_string())]
            )
            .is_ok());
        }
        for boundary in ["playerdata-file", "region-file", "participant", ""] {
            assert!(validate_m3_test_probe_environment(
                durable_inventory_mode,
                [(FAILURE_ENVIRONMENT.to_string(), boundary.to_string())]
            )
            .is_err());
        }
        assert!(validate_m3_test_probe_environment(
            M3InstalledPlayerSessionMode::TransportOnly,
            [(
                FAILURE_ENVIRONMENT.to_string(),
                "participant-file".to_string()
            )]
        )
        .is_err());
    }

    #[test]
    fn installed_m3_offline_profiles_remain_explicit_and_reject_auth_conflicts() {
        let settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::TransportOnly,
            "127.0.0.1:25568",
            Some("1"),
        )
        .unwrap();
        assert!(matches!(settings.connection_mode, ConnectionMode::Offline));
        let durable_inventory_settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            "127.0.0.1:25569",
            Some("1"),
        )
        .unwrap();
        assert!(matches!(
            durable_inventory_settings.connection_mode,
            ConnectionMode::Offline
        ));
        assert!(durable_inventory_settings.address.ip().is_loopback());
        let playerdata_failure_settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
            "127.0.0.1:25570",
            Some("1"),
        )
        .unwrap();
        assert!(matches!(
            playerdata_failure_settings.connection_mode,
            ConnectionMode::Offline
        ));
        assert!(playerdata_failure_settings.address.ip().is_loopback());
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            "0.0.0.0:25569",
            Some("1"),
        )
        .is_err());

        let missing_offline_opt_in = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::TransportOnly,
            "127.0.0.1:25568",
            None,
        )
        .err()
        .expect("offline profile must require its explicit opt-in");
        assert!(missing_offline_opt_in.contains("RS_FABRIC_OFFLINE_AUTH=1"));

        let online_offline_conflict = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineTransportOnly,
            "127.0.0.1:25568",
            Some("1"),
        )
        .err()
        .expect("online profile must reject an offline-auth override");
        assert!(online_offline_conflict.contains("reject any RS_FABRIC_OFFLINE_AUTH override"));
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineTransportOnly,
            "127.0.0.1:25568",
            Some("0"),
        )
        .is_err());
    }

    #[test]
    fn installed_m3_online_glass_break_requires_authenticated_loopback_profile() {
        let settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineGlassBreak,
            "127.0.0.1:25569",
            None,
        )
        .unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineGlassBreak,
            "127.0.0.1:25569",
            Some("1"),
        )
        .is_err());
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineGlassBreak,
            "0.0.0.0:25569",
            None,
        )
        .is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_profile_rejects_ambient_jvm_option_overrides() {
        assert!(reject_ambient_jvm_option_variables(|_| false).is_ok());
        for name in ["JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"] {
            let error =
                reject_ambient_jvm_option_variables(|candidate| candidate == name).unwrap_err();
            assert!(error.contains(name));
        }
    }

    #[test]
    fn installed_m3_player_session_command_requires_one_server_directory() {
        let missing = parse_runtime_command(["--m3-player-session".into()].into_iter())
            .expect_err("the installed server directory is required");
        assert!(missing.contains("require an installed Fabric server directory"));

        let extra = parse_runtime_command(
            [
                "--m3-player-session".into(),
                "/srv/fabric".into(),
                "unexpected".into(),
            ]
            .into_iter(),
        )
        .expect_err("the command accepts exactly one path");
        assert!(extra.contains("exactly one installed Fabric server directory"));
    }

    #[test]
    fn installed_m3_player_session_command_selects_only_its_explicit_profile() {
        let command =
            parse_runtime_command(["--m3-player-session".into(), "/srv/fabric".into()].into_iter())
                .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::TransportOnly,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[test]
    fn installed_m3_online_durable_glass_break_requires_authenticated_loopback_profile() {
        let settings = m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineDurableGlassBreak,
            "127.0.0.1:25570",
            None,
        )
        .unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineDurableGlassBreak,
            "127.0.0.1:25570",
            Some("1"),
        )
        .is_err());
        assert!(m3_installed_profile_network_settings(
            M3InstalledPlayerSessionMode::OnlineDurableGlassBreak,
            "0.0.0.0:25570",
            None,
        )
        .is_err());
    }

    #[test]
    fn installed_m3_online_durable_fabric_callback_requires_authenticated_loopback_profile() {
        let mode = M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak;
        let settings =
            m3_installed_profile_network_settings(mode, "127.0.0.1:25572", None).unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(
            m3_installed_profile_network_settings(mode, "127.0.0.1:25572", Some("1"),).is_err()
        );
        assert!(m3_installed_profile_network_settings(mode, "0.0.0.0:25572", None).is_err());
    }

    #[test]
    fn installed_m3_online_fabric_callback_after_write_crash_requires_authenticated_loopback_profile(
    ) {
        let mode = M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash;
        let settings =
            m3_installed_profile_network_settings(mode, "127.0.0.1:25574", None).unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(
            m3_installed_profile_network_settings(mode, "127.0.0.1:25574", Some("1"),).is_err()
        );
        assert!(m3_installed_profile_network_settings(mode, "0.0.0.0:25574", None).is_err());
    }

    #[test]
    fn installed_m3_online_saved_air_reload_requires_authenticated_loopback_profile() {
        let mode = M3InstalledPlayerSessionMode::OnlineVerifySavedAir {
            position: (1, 80, -2),
        };
        let settings =
            m3_installed_profile_network_settings(mode, "127.0.0.1:25571", None).unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(
            m3_installed_profile_network_settings(mode, "127.0.0.1:25571", Some("1"),).is_err()
        );
        assert!(m3_installed_profile_network_settings(mode, "0.0.0.0:25571", None,).is_err());
    }

    #[test]
    fn installed_m3_online_saved_gold_reload_requires_authenticated_loopback_profile() {
        let mode = M3InstalledPlayerSessionMode::OnlineVerifySavedGold {
            position: (1, 80, -2),
        };
        let settings =
            m3_installed_profile_network_settings(mode, "127.0.0.1:25573", None).unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(
            m3_installed_profile_network_settings(mode, "127.0.0.1:25573", Some("1"),).is_err()
        );
        assert!(m3_installed_profile_network_settings(mode, "0.0.0.0:25573", None).is_err());
    }

    #[test]
    fn only_explicit_durable_recovery_profiles_restore_a_persisted_receipt_baseline() {
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            !super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineVerifySavedGold {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                    position: (100, 200, 0),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            !super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineVerifySavedAir {
                    position: (1, 80, -2),
                }
            )
        );
        assert!(
            !super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                M3InstalledPlayerSessionMode::OnlineDurableGlassBreak
            )
        );
    }

    #[test]
    fn installed_m3_online_saved_glass_reload_requires_authenticated_loopback_profile() {
        let mode = M3InstalledPlayerSessionMode::OnlineVerifySavedGlass {
            position: (1, 80, -2),
        };
        let settings =
            m3_installed_profile_network_settings(mode, "127.0.0.1:25575", None).unwrap();
        assert!(matches!(
            settings.connection_mode,
            ConnectionMode::Online {
                prevent_proxy_connections: false
            }
        ));
        assert!(
            m3_installed_profile_network_settings(mode, "127.0.0.1:25575", Some("1"),).is_err()
        );
        assert!(m3_installed_profile_network_settings(mode, "0.0.0.0:25575", None).is_err());
    }

    #[test]
    fn installed_m3_online_player_session_command_selects_authenticated_transport_profile() {
        let command = parse_runtime_command(
            ["--m3-player-session-online".into(), "/srv/fabric".into()].into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineTransportOnly,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_player_action_command_selects_authenticated_mutation_profile() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineGlassBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_durable_player_action_command_selects_the_combined_profile() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-durable-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineDurableGlassBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_durable_fabric_callback_command_selects_the_callback_profile() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-durable-fabric-callback-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackGlassBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_offline_durable_fabric_callback_command_selects_the_travel_profile() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableFabricCallbackAfterTravel,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_callback_after_write_crash_command_selects_the_fault_profile() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineDurableFabricCallbackAfterWriteCrash,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_saved_air_reload_command_binds_exact_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedAir {
                    position: (-7, 100, -9),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_saved_air_durable_recovery_command_binds_exact_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-air-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirDurableRecovery {
                    position: (-7, 100, -9),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_saved_gold_reload_command_binds_exact_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-gold-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedGold {
                    position: (-7, 100, -9),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_saved_gold_durable_recovery_command_binds_exact_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-gold-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedGoldDurableRecovery {
                    position: (-7, 100, -9),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_online_saved_glass_reload_command_binds_exact_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-online-glass-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedGlass {
                    position: (-7, 100, -9),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(parse_runtime_command(
            [
                "--m3-player-action-online-glass-smoke-reload".into(),
                "/srv/fabric".into(),
                "-7,100,-9".into(),
                "unexpected".into(),
            ]
            .into_iter(),
        )
        .is_err());
    }

    #[test]
    fn installed_m3_action_profiles_are_explicit_and_saved_air_requires_a_position() {
        let action = parse_runtime_command(
            ["--m3-player-action-smoke".into(), "/srv/fabric".into()].into_iter(),
        )
        .unwrap();
        assert!(matches!(
            action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::GlassBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));

        let reconnect = parse_runtime_command(
            [
                "--m3-player-action-reconnect-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            reconnect,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::GlassBreakThenReconnect,
            } if server_directory == Path::new("/srv/fabric")
        ));
        let concurrent = parse_runtime_command(
            [
                "--m3-player-session-concurrent".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            concurrent,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::ConcurrentTransportOnly,
            } if server_directory == Path::new("/srv/fabric")
        ));

        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreak,
                false,
            ),
            1
        );
        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreak,
                true,
            ),
            2
        );
        assert_eq!(
            super::max_active_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreak,
                true,
            ),
            2
        );
        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreakThenReconnect,
                false,
            ),
            2
        );
        assert_eq!(
            super::max_active_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreakThenReconnect,
                false,
            ),
            1
        );
        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::ConcurrentTransportOnly,
                false,
            ),
            2
        );
        assert_eq!(
            super::max_active_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::ConcurrentTransportOnly,
                false,
            ),
            2
        );
        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::TransportOnly,
                false,
            ),
            1
        );
        assert_eq!(
            super::max_active_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::TransportOnly,
                false,
            ),
            1
        );
        assert_eq!(
            super::required_sessions_for_m3_player_session(
                super::M3InstalledPlayerSessionMode::GlassBreakThenReconnect,
                false,
            ),
            2
        );

        let reload = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedAir {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));

        let readback_only_reload = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload-air-readback".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            readback_only_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedAirReadbackOnly {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));

        let saved_glass_readback_only = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload-glass-readback".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            saved_glass_readback_only,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedGlassReadbackOnly {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));

        let missing_position = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .expect_err("saved-air verification must identify the exact persisted block");
        assert!(missing_position.contains("saved block position"));

        let malformed_position = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload".into(),
                "/srv/fabric".into(),
                "1,2,nope".into(),
            ]
            .into_iter(),
        )
        .expect_err("saved-air verification must reject malformed coordinates");
        assert!(malformed_position.contains("three signed integers"));
    }

    #[test]
    fn installed_m3_inventory_callback_profiles_are_explicit_and_bind_saved_air_position() {
        let action = parse_runtime_command(
            [
                "--m3-player-inventory-callback-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::InventoryCallback,
            } if server_directory == Path::new("/srv/fabric")
        ));

        let online_action = parse_runtime_command(
            [
                "--m3-player-inventory-callback-online-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            online_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineInventoryCallback,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(super::m3_installed_profile_uses_online_auth(
            super::M3InstalledPlayerSessionMode::OnlineInventoryCallback
        ));
        assert!(super::m3_installed_profile_java_online_mode(
            super::M3InstalledPlayerSessionMode::OnlineInventoryCallback
        ));

        for (option, expected_mode) in [
            (
                "--m3-player-action-online-durable-inventory-callback-smoke",
                super::M3InstalledPlayerSessionMode::OnlineDurableInventoryCallback,
            ),
            (
                "--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke",
                super::M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash,
            ),
            (
                "--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke",
                super::M3InstalledPlayerSessionMode::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash,
            ),
        ] {
            let command = parse_runtime_command(
                [option.into(), "/srv/fabric".into()].into_iter(),
            )
            .unwrap();
            assert!(matches!(
                command,
                RuntimeCommand::M3InstalledPlayerSession {
                    server_directory,
                    mode,
                } if server_directory == Path::new("/srv/fabric") && mode == expected_mode
            ));
            assert!(super::m3_installed_profile_uses_online_auth(expected_mode));
            assert!(super::m3_installed_profile_java_online_mode(expected_mode));
        }

        let offline_durable_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-inventory-callback-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let offline_durable_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback;
        assert!(matches!(
            offline_durable_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallback,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            offline_durable_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            offline_durable_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(offline_durable_mode, Some("1")).unwrap());

        let sequential_durable_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-sequential-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let sequential_durable_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak;
        assert!(matches!(
            sequential_durable_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableSequentialBlockBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            sequential_durable_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            sequential_durable_mode
        ));
        assert!(
            super::m3_installed_profile_offline_auth(sequential_durable_mode, Some("1")).unwrap()
        );

        let java_fallback_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-java-fallback-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let java_fallback_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak;
        assert!(matches!(
            java_fallback_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableJavaFallbackBlockBreak,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            java_fallback_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            java_fallback_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(java_fallback_mode, Some("1")).unwrap());

        let stone_placement_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-stone-placement-smoke".into(),
                "/srv/fabric".into(),
                "4,70,-8".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let stone_placement_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableStonePlacement {
                support_position: (4, 70, -8),
            };
        assert!(matches!(
            stone_placement_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableStonePlacement {
                    support_position: (4, 70, -8),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            stone_placement_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            stone_placement_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(stone_placement_mode, Some("1")).unwrap());

        let stone_placement_crash_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-stone-placement-after-playerdata-force-crash-smoke".into(),
                "/srv/fabric".into(),
                "4,70,-8".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let stone_placement_crash_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash {
                support_position: (4, 70, -8),
            };
        assert!(matches!(
            stone_placement_crash_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableStonePlacementAfterPlayerDataForceCrash {
                    support_position: (4, 70, -8),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            stone_placement_crash_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            stone_placement_crash_mode
        ));
        assert!(
            super::m3_installed_profile_offline_auth(stone_placement_crash_mode, Some("1"))
                .unwrap()
        );

        let playerdata_file_force_failure_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let playerdata_file_force_failure_mode = super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure;
        assert!(matches!(
            playerdata_file_force_failure_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            playerdata_file_force_failure_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            playerdata_file_force_failure_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(
            playerdata_file_force_failure_mode,
            Some("1")
        )
        .unwrap());

        let playerdata_receipt_rejection_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let playerdata_receipt_rejection_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection;
        assert!(matches!(
            playerdata_receipt_rejection_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            playerdata_receipt_rejection_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            playerdata_receipt_rejection_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(
            playerdata_receipt_rejection_mode,
            Some("1")
        )
        .unwrap());

        let offline_playerdata_force_crash_action = parse_runtime_command(
            [
                "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let offline_playerdata_force_crash_mode =
            super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash;
        assert!(matches!(
            offline_playerdata_force_crash_action,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash,
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            offline_playerdata_force_crash_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            offline_playerdata_force_crash_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(
            offline_playerdata_force_crash_mode,
            Some("1")
        )
        .unwrap());
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                super::M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                    position: (-12, 64, 17),
                }
            )
        );

        let reload = parse_runtime_command(
            [
                "--m3-player-inventory-callback-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedAirAndInventory {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));

        let online_reload = parse_runtime_command(
            [
                "--m3-player-inventory-callback-online-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            online_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(super::m3_installed_profile_uses_online_auth(
            super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory {
                position: (-12, 64, 17),
            }
        ));
        assert!(super::m3_installed_profile_java_online_mode(
            super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventory {
                position: (-12, 64, 17),
            }
        ));

        let durable_recovery_reload = parse_runtime_command(
            [
                "--m3-player-inventory-callback-online-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let durable_recovery_mode =
            super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery {
                position: (-12, 64, 17),
            };
        assert!(matches!(
            durable_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::OnlineVerifySavedAirAndInventoryDurableRecovery {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(super::m3_installed_profile_uses_online_auth(
            durable_recovery_mode
        ));
        assert!(super::m3_installed_profile_java_online_mode(
            durable_recovery_mode
        ));

        let offline_durable_recovery_reload = parse_runtime_command(
            [
                "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            offline_durable_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            super::M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                position: (-12, 64, 17),
            }
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            super::M3InstalledPlayerSessionMode::VerifySavedAirAndInventoryDurableRecovery {
                position: (-12, 64, 17),
            }
        ));

        let glass_durable_recovery_reload = parse_runtime_command(
            [
                "--m3-player-action-glass-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let glass_durable_recovery_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery {
                position: (-12, 64, 17),
            };
        assert!(matches!(
            glass_durable_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedGlassDurableRecovery {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            glass_durable_recovery_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            glass_durable_recovery_mode
        ));
        assert!(
            super::m3_installed_profile_offline_auth(glass_durable_recovery_mode, Some("1"))
                .unwrap()
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                glass_durable_recovery_mode
            )
        );

        let java_owner_gold_reload = parse_runtime_command(
            [
                "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let java_owner_gold_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery {
                position: (-12, 64, 17),
            };
        assert!(matches!(
            java_owner_gold_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedJavaOwnerGoldDurableRecovery {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            java_owner_gold_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            java_owner_gold_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(java_owner_gold_mode, Some("1")).unwrap());
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                java_owner_gold_mode
            )
        );

        let end_gold_reload = parse_runtime_command(
            [
                "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "100,200,0".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let end_gold_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                position: (100, 200, 0),
            };
        assert!(matches!(
            end_gold_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedEndGoldDurableRecovery {
                    position: (100, 200, 0),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(end_gold_mode));
        assert!(!super::m3_installed_profile_java_online_mode(end_gold_mode));
        assert!(super::m3_installed_profile_offline_auth(end_gold_mode, Some("1")).unwrap());
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                end_gold_mode
            )
        );
        assert!(validate_m3_test_probe_environment(
            end_gold_mode,
            [(
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION".to_string(),
                "minecraft:the_end".to_string(),
            )]
        )
        .is_ok());
        assert!(validate_m3_test_probe_environment(end_gold_mode, []).is_err());
        assert!(validate_m3_test_probe_environment(
            end_gold_mode,
            [(
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION".to_string(),
                "minecraft:the_nether".to_string(),
            )]
        )
        .is_err());

        let sequential_recovery_reload = parse_runtime_command(
            [
                "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "4,70,-8".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let sequential_recovery_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
                position: (4, 70, -8),
            };
        assert!(matches!(
            sequential_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedSequentialAirDurableRecovery {
                    position: (4, 70, -8),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            sequential_recovery_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            sequential_recovery_mode
        ));
        assert!(
            super::m3_installed_profile_offline_auth(sequential_recovery_mode, Some("1")).unwrap()
        );
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                sequential_recovery_mode
            )
        );

        let stone_recovery_reload = parse_runtime_command(
            [
                "--m3-player-action-offline-stone-durable-recovery-smoke-reload".into(),
                "/srv/fabric".into(),
                "4,71,-8".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let stone_recovery_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery {
                position: (4, 71, -8),
            };
        assert!(matches!(
            stone_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedStoneDurableRecovery {
                    position: (4, 71, -8),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            stone_recovery_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            stone_recovery_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(stone_recovery_mode, Some("1")).unwrap());
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                stone_recovery_mode
            )
        );

        let air_stone_inventory_recovery_reload = parse_runtime_command(
            [
                "--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload"
                    .into(),
                "/srv/fabric".into(),
                "4,71,-8".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        let air_stone_inventory_recovery_mode =
            super::M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery {
                position: (4, 71, -8),
            };
        assert!(matches!(
            air_stone_inventory_recovery_reload,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedAirWithStoneInventoryDurableRecovery {
                    position: (4, 71, -8),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
        assert!(!super::m3_installed_profile_uses_online_auth(
            air_stone_inventory_recovery_mode
        ));
        assert!(!super::m3_installed_profile_java_online_mode(
            air_stone_inventory_recovery_mode
        ));
        assert!(super::m3_installed_profile_offline_auth(
            air_stone_inventory_recovery_mode,
            Some("1")
        )
        .unwrap());
        assert!(
            super::m3_installed_profile_requires_durable_player_action_startup_recovery(
                air_stone_inventory_recovery_mode
            )
        );

        let missing_position = parse_runtime_command(
            [
                "--m3-player-inventory-callback-smoke-reload".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .expect_err("inventory reload must identify the exact same-world block");
        assert!(missing_position.contains("saved block position"));

        let off_thread_fault = parse_runtime_command(
            [
                "--m3-player-inventory-callback-off-thread-fault".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            off_thread_fault,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::InventoryCallbackOffThreadFault,
            } if server_directory == Path::new("/srv/fabric")
        ));

        let post_ack_replay_fault = parse_runtime_command(
            [
                "--m3-player-inventory-callback-post-ack-replay-fault".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            post_ack_replay_fault,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::InventoryCallbackPostAckReplayFault,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[test]
    fn installed_m3_prepare_glass_profile_is_explicit() {
        let prepare = parse_runtime_command(
            [
                "--m3-player-action-smoke-prepare-glass".into(),
                "/srv/fabric".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            prepare,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::PrepareSavedGlass,
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[test]
    fn installed_m3_saved_glass_readback_binds_the_exact_world_position() {
        let command = parse_runtime_command(
            [
                "--m3-player-action-smoke-reload-glass".into(),
                "/srv/fabric".into(),
                "-12,64,17".into(),
            ]
            .into_iter(),
        )
        .unwrap();
        assert!(matches!(
            command,
            RuntimeCommand::M3InstalledPlayerSession {
                server_directory,
                mode: super::M3InstalledPlayerSessionMode::VerifySavedGlass {
                    position: (-12, 64, 17),
                },
            } if server_directory == Path::new("/srv/fabric")
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_m3_action_smoke_requires_its_exact_owned_fixture_marker() {
        let fixture = std::env::temp_dir().join(format!(
            "rs-fabric-m3-action-fixture-test-{}",
            uuid::Uuid::new_v4()
        ));
        std::fs::create_dir(&fixture).unwrap();
        let marker = fixture.join(M3_ACTION_SMOKE_FIXTURE_MARKER);
        assert!(require_m3_action_smoke_fixture(&fixture).is_err());
        std::fs::write(&marker, "not an owned fixture\n").unwrap();
        assert!(require_m3_action_smoke_fixture(&fixture).is_err());
        std::fs::write(&marker, M3_ACTION_SMOKE_FIXTURE_MARKER_CONTENT).unwrap();
        assert!(require_m3_action_smoke_fixture(&fixture).is_ok());
        std::fs::remove_dir_all(fixture).unwrap();
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn embedded_server_start_timeout_allows_a_slow_mixin_startup_window() {
        assert!(!embedded_fabric_server_start_timed_out(12_000));
        assert!(embedded_fabric_server_start_timed_out(12_001));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn embedded_server_stop_timeout_is_bounded_to_five_minutes() {
        assert!(!embedded_fabric_server_stop_timed_out(6_000, 0));
        assert!(embedded_fabric_server_stop_timed_out(6_001, 0));
        assert!(!embedded_fabric_server_stop_timed_out(3, 4));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_failure_recovery_waits_for_start_or_launcher_exit_then_stops_captured_server() {
        assert_eq!(
            m3_failure_recovery_action(false, true, false),
            M3FailureRecoveryAction::AwaitServerOrLauncher
        );
        assert_eq!(
            m3_failure_recovery_action(true, true, false),
            M3FailureRecoveryAction::RequestServerStop
        );
        assert_eq!(
            m3_failure_recovery_action(true, true, true),
            M3FailureRecoveryAction::AwaitServerStop
        );
        assert_eq!(
            m3_failure_recovery_action(false, false, false),
            M3FailureRecoveryAction::LauncherExitedBeforeServerStart
        );
        assert_eq!(
            m3_failure_recovery_action(true, false, true),
            M3FailureRecoveryAction::LauncherExitedAfterServerCapture
        );
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_tick_gate_clock_fixture_and_player_transport_use_separate_rust_authority_drivers() {
        assert!(Phase4SmokeMode::M3TickGate.uses_bevy_tick_gate());
        assert!(Phase4SmokeMode::M3TickGateDeny.uses_bevy_tick_gate());
        assert!(Phase4SmokeMode::M3RustWorldTime.uses_bevy_tick_gate());
        assert!(Phase4SmokeMode::M3RustWorldTimeFinishFailure.uses_bevy_tick_gate());
        assert!(!Phase4SmokeMode::M3RustPlayerSession.uses_bevy_tick_gate());
        assert!(!Phase4SmokeMode::M3StartupAuthority.is_m3_tick_gate());
        assert!(!Phase4SmokeMode::M3StartupAuthority.uses_bevy_tick_gate());
        assert!(Phase4SmokeMode::M3StartupAuthority.requires_m3_startup_authority());
        assert!(!Phase4SmokeMode::M3StartupAuthorityRejection.is_m3_tick_gate());
        assert!(!Phase4SmokeMode::M3StartupAuthorityRejection.uses_bevy_tick_gate());
        assert!(Phase4SmokeMode::M3StartupAuthorityRejection.requires_m3_startup_authority());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn startup_rejection_mode_accepts_only_a_finalized_no_tick_startup_rejection() {
        let failure =
            "M3 persisted startup identity or live-world authority reconciliation failed before the first tick";
        assert!(m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthorityRejection,
            failure,
            true,
            0,
            Some(248_193_875)
        ));
        assert!(!m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthority,
            failure,
            true,
            0,
            Some(248_193_875)
        ));
        assert!(!m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthorityRejection,
            "unrelated server failure",
            true,
            0,
            Some(248_193_875)
        ));
        assert!(!m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthorityRejection,
            failure,
            false,
            0,
            Some(248_193_875)
        ));
        assert!(!m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthorityRejection,
            failure,
            true,
            1,
            Some(248_193_875)
        ));
        assert!(!m3_startup_authority_rejection_is_expected(
            Phase4SmokeMode::M3StartupAuthorityRejection,
            failure,
            true,
            0,
            None
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn java_owned_m3_tick_gate_does_not_require_a_rust_world_commit_receipt() {
        assert!(m3_tick_gate_requires_world_commit_receipt(
            Phase4SmokeMode::M3TickGate,
            false
        ));
        assert!(!m3_tick_gate_requires_world_commit_receipt(
            Phase4SmokeMode::M3TickGate,
            true
        ));
        assert!(!m3_tick_gate_requires_world_commit_receipt(
            Phase4SmokeMode::M3RustWorldTime,
            false
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_permit_deadline_is_expected_only_in_the_explicit_deny_fixture() {
        let expected = "M3 tick request rejected: PermitDeadlineExpired";
        assert!(m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3TickGateDeny,
            expected,
            false
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3TickGate,
            expected,
            false
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3TickGateDeny,
            "M3 tick request rejected: InvalidWorldCommitReceipt",
            false
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_unacknowledged_time_tick_is_expected_only_in_the_failure_injection_fixture() {
        let expected =
            "M3 server stopped with an unanswered, unacknowledged, or failed tick permit";
        assert!(m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3RustWorldTimeFinishFailure,
            expected,
            false
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3RustWorldTime,
            expected,
            false
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3TickGate,
            expected,
            false
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn world_time_state_divergence_failure_is_expected_only_when_explicitly_injected() {
        let expected = "M3 world-time state validation rejected: WorldTimeStateDiverged";
        assert!(m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3RustWorldTimeFinishFailure,
            expected,
            true,
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3RustWorldTimeFinishFailure,
            expected,
            false,
        ));
        assert!(!m3_tick_gate_failure_is_expected(
            Phase4SmokeMode::M3RustWorldTime,
            expected,
            true,
        ));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn world_time_state_divergence_sequence_is_canonical_and_probe_scoped() {
        let mode = Phase4SmokeMode::M3RustWorldTimeFinishFailure;
        assert!(!parse_m3_rust_world_time_state_divergence(None, mode, true).unwrap());
        assert!(parse_m3_rust_world_time_state_divergence(Some("320"), mode, true).unwrap());
        for invalid in ["", "0", "0320", "+320", "320 "] {
            assert!(parse_m3_rust_world_time_state_divergence(Some(invalid), mode, true).is_err());
        }
        assert!(parse_m3_rust_world_time_state_divergence(Some("320"), mode, false).is_err());
        assert!(parse_m3_rust_world_time_state_divergence(
            Some("320"),
            Phase4SmokeMode::M3RustWorldTime,
            true,
        )
        .is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_java_world_authority_is_opt_in_and_requires_the_m3_gate() {
        assert!(!parse_m3_java_world_authority(None, true).unwrap());
        assert!(!parse_m3_java_world_authority(Some("0"), true).unwrap());
        assert!(parse_m3_java_world_authority(Some("1"), true).unwrap());
        assert!(parse_m3_java_world_authority(Some("2"), true).is_err());
        assert!(parse_m3_java_world_authority(Some("1"), false).is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_rust_world_time_is_opt_in_and_requires_the_java_world_gate() {
        assert!(!parse_m3_rust_world_time(None, true, false).unwrap());
        assert!(!parse_m3_rust_world_time(Some("0"), true, true).unwrap());
        assert!(parse_m3_rust_world_time(Some("1"), true, true).unwrap());
        assert!(parse_m3_rust_world_time(Some("2"), true, true).is_err());
        assert!(parse_m3_rust_world_time(Some("1"), false, true).is_err());
        assert!(parse_m3_rust_world_time(Some("1"), true, false).is_err());
    }
}
