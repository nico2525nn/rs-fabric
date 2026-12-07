#[cfg(target_os = "linux")]
use std::os::fd::RawFd;
use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock,
    },
    thread,
    time::Instant,
};

#[cfg(target_os = "linux")]
use std::os::unix::fs::PermissionsExt;

use crate::create_kinetics::{
    calculate_stress as calculate_create_kinetic_stress, MAX_STRESS_CONTRIBUTIONS,
};
use crate::object_handles::{HandleError, ObjectHandle, StableHandleTable};
#[cfg(target_os = "linux")]
use crate::phase8_lifecycle_evidence::{encode_worker_save, WorkerSaveEvidence};
use crate::{
    contamination::{
        JavaContaminationMap, JavaContaminationSnapshot, CREATE_BLOCK_ENTITY_MASK,
        JAVA_BLOCK_ENTITY_MASK,
    },
    m3_tick_gate::{M3PlayerActionRegistration, M3RepeatActionRoute, M3TickGate},
    m3_world_time::{M3WorldTimeCallbackTransaction, M3WorldTimeField, M3WorldTimePhase},
    runtime_guard::{RuntimeGuard, RuntimeRequirement, RuntimeRequirementKind},
    tick_authority::TickGateFault,
    type_ownership::OwnershipDecision,
    world_authority::WorldAuthorityLease,
};
use jni::{
    errors::ThrowRuntimeExAndDefault,
    jni_sig, jni_str,
    objects::{Global, JByteArray, JClass, JFloatArray, JObject, JString, JValue, ReleaseMode},
    strings::JNIString,
    sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE},
    EnvUnowned, InitArgsBuilder, JNIVersion, JavaVM, NativeMethod,
};
#[cfg(target_os = "linux")]
use sha2::{Digest, Sha256};
use uuid::Uuid;

const EXPECTED_FABRIC_SERVER_CLASS: &str =
    "net.minecraft.server.dedicated.MinecraftDedicatedServer";
// Fabric Installer runs Minecraft 1.20.1 in its intermediary namespace. Yarn's
// pinned build.10 mappings map this exact class_3176 name to the named class
// above; the Loom development launcher uses the named namespace directly.
const EXPECTED_INTERMEDIARY_FABRIC_SERVER_CLASS: &str = "net.minecraft.class_3176";
const M3_RUST_TIME_TRANSFORM_EVIDENCE_SHA256: &str =
    "abb53ac3b24cb8fffc3cf091bea2f1c0149b54f5fc7fcd0ba5f6892fb02ab9c0";
const PHASE5_BLOCK_ENTITY_REGISTRY: &str = "minecraft:block_entity_type";
const PHASE5_BLOCK_ENTITY_TYPE: &str = "rsfabric:ownership_probe";
const PHASE6_SECOND_RUST_OBJECT_ID: u64 = 2;
const PHASE7_THIRD_RUST_OBJECT_ID: u64 = 3;
const M3_PLAYER_PERSISTENCE_MODE_ENV: &str = "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE";
const M3_PLAYER_PERSISTENCE_POSITION_ENV: &str = "RS_FABRIC_M3_PLAYER_PERSISTENCE_POSITION";
const M3_PLAYER_ACTION_PROBE_ENV: &str = "RS_FABRIC_M3_PLAYER_ACTION_PROBE";
const M3_SAVE_TIMING_PROBE_ENV: &str = "RS_FABRIC_M3_SAVE_TIMING_PROBE";
const M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY_ENV: &str =
    "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY";
const M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_JVM_PROPERTY: &str =
    "-Drsfabric.m3.playerActionDurableCommitRecovery=true";
// 0 means a valid non-durable action; positive values are reserved revisions.
const M3_PLAYER_ACTION_WORLD_COMMIT_ERROR: jlong = -1;
const M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV: &str = "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_PROBE";
const M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV: &str =
    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_POSITION";
const M3_TEST_PLAYER_ACTION_DIMENSION_ENV: &str = "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION";
const M3_TEST_PLAYER_DIMENSION_TRAVEL_ENV: &str = "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL";
const M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV: &str =
    "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION";
const M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE_ENV: &str =
    "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE";
const M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV: &str =
    "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS";
const M3_PLAYER_ACTION_CROSS_TARGET_PROBE_ENV: &str =
    "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE";
const M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_ENV: &str =
    "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE";
const M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_ENV: &str =
    "RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE";
const M3_CHUNK_SERIALIZER_FAILURE_ENV: &str = "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE";
const M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV: &str =
    "RS_FABRIC_M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE";
const M3_CHUNK_SERIALIZER_QUEUED_CRASH_ENV: &str = "RS_FABRIC_M3_CHUNK_SERIALIZER_QUEUED_CRASH";
const M3_CHUNK_REGION_WRITE_CRASH_ENV: &str = "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH";
const M3_WORLD_TIME_FINISH_FAILURE_ENV: &str =
    "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_FINISH_FAILURE_SEQUENCE";
const M3_WORLD_TIME_FAILURE_EVENT_ENV: &str =
    "RS_FABRIC_M3_TEST_SCHEDULE_WORLD_TIME_FAILURE_EVENT_SEQUENCE";
const M3_WORLD_TIME_STATE_DIVERGENCE_ENV: &str =
    "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE";
const M3_WORLD_TIME_DISCONNECT_SAVE_ENV: &str =
    "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_DISCONNECT_SAVE_SEQUENCE";
const M3_WORLD_TIME_CALLBACK_WRITE_ENV: &str =
    "RS_FABRIC_M3_TEST_SCHEDULE_WORLD_TIME_CALLBACK_WRITE_SEQUENCE";
const M3_WORLD_TIME_UNKNOWN_CALLBACK_WRITE_ENV: &str =
    "RS_FABRIC_M3_TEST_SCHEDULE_UNKNOWN_CALLBACK_WORLD_TIME_WRITE_SEQUENCE";
const M3_WORLD_TIME_FAILURE_RELOAD_VERIFY_ENV: &str = "RS_FABRIC_M3_TEST_VERIFY_FAILURE_BLOCK_AIR";

fn m3_player_action_durable_commit_capability_enabled(
    durable_commit_enabled: bool,
    durable_commit_capability_requested: bool,
) -> bool {
    durable_commit_enabled || durable_commit_capability_requested
}

fn m3_repeat_known_fabric_after_allowed(
    repeat: bool,
    known_fabric_after: bool,
    persistent_server_rust_player_action: bool,
    explicit_callback_probe: bool,
) -> bool {
    !known_fabric_after
        || (repeat && persistent_server_rust_player_action && explicit_callback_probe)
}

fn m3_player_session_rust_world_time_allowed(
    player_session_runtime: bool,
    rust_world_time: bool,
    player_action_transaction: bool,
    durable_commit_capability: bool,
    durable_commit_policy: bool,
    rust_player_action_mutation: bool,
    durable_startup_recovery: bool,
    persistent_server_rust_world_time: bool,
    persistent_server_rust_player_action: bool,
) -> bool {
    !player_session_runtime
        || (!rust_world_time
            && !persistent_server_rust_world_time
            && !persistent_server_rust_player_action)
        || (player_action_transaction
            && !persistent_server_rust_world_time
            && !persistent_server_rust_player_action
            && rust_player_action_mutation
            && durable_commit_capability
            && durable_commit_policy)
        || (durable_startup_recovery
            && !persistent_server_rust_world_time
            && !persistent_server_rust_player_action
            && !player_action_transaction
            && !rust_player_action_mutation
            && durable_commit_capability
            && !durable_commit_policy)
        || (persistent_server_rust_world_time
            && rust_world_time
            && !player_action_transaction
            && !durable_commit_capability
            && !durable_commit_policy
            && !rust_player_action_mutation
            && !durable_startup_recovery)
        || (persistent_server_rust_player_action
            && persistent_server_rust_world_time
            && rust_world_time
            && player_action_transaction
            && durable_commit_capability
            && durable_commit_policy
            && rust_player_action_mutation
            && !durable_startup_recovery)
}

#[cfg(test)]
mod m3_player_action_durable_commit_capability_tests {
    use super::{
        m3_player_action_durable_commit_capability_enabled,
        m3_player_action_durable_commit_recovery_jvm_option,
        m3_player_session_rust_world_time_allowed, m3_repeat_known_fabric_after_allowed,
        M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_JVM_PROPERTY,
    };

    #[test]
    fn startup_recovery_can_keep_receipt_support_while_java_policy_is_disabled() {
        let java_policy_enabled = false;
        let recovery_capability_requested = true;

        assert!(!java_policy_enabled);
        assert!(m3_player_action_durable_commit_capability_enabled(
            java_policy_enabled,
            recovery_capability_requested,
        ));
        assert!(m3_player_action_durable_commit_capability_enabled(
            true, false
        ));
        assert!(!m3_player_action_durable_commit_capability_enabled(
            false, false
        ));
        assert!(m3_player_action_durable_commit_capability_enabled(
            false, true
        ));
        assert_eq!(
            m3_player_action_durable_commit_recovery_jvm_option(true, false),
            Some(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_JVM_PROPERTY)
        );
        assert_eq!(
            m3_player_action_durable_commit_recovery_jvm_option(true, true),
            None
        );
        assert_eq!(
            m3_player_action_durable_commit_recovery_jvm_option(false, false),
            None
        );
    }

    #[test]
    fn known_fabric_after_requires_repeat_exact_persistent_action_and_explicit_callback() {
        assert!(m3_repeat_known_fabric_after_allowed(
            false, false, false, false
        ));
        assert!(m3_repeat_known_fabric_after_allowed(true, true, true, true));
        assert!(!m3_repeat_known_fabric_after_allowed(
            false, true, true, true
        ));
        assert!(!m3_repeat_known_fabric_after_allowed(
            true, true, false, true
        ));
        assert!(!m3_repeat_known_fabric_after_allowed(
            true, true, true, false
        ));
    }

    #[test]
    fn installed_player_session_rust_time_requires_an_explicit_isolated_profile() {
        assert!(m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, true, false, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, false, true, false, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, true, true, true, false, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, false, true, true, false, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, false, false, false, false
        ));
        assert!(m3_player_session_rust_world_time_allowed(
            true, false, false, false, false, false, false, false, false
        ));
        assert!(m3_player_session_rust_world_time_allowed(
            true, true, false, true, false, false, true, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, false, false, true, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, false, false, false, true, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, true, true, false, true, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, true, false, true, true, false, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, true, true, false, false, false, false
        ));
        assert!(m3_player_session_rust_world_time_allowed(
            true, true, false, false, false, false, false, true, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, false, false, false, false, true, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, true, false, false, false, true, false
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, false, false, false, true, false, true, false
        ));

        assert!(m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, true, false, true, true
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, true, false, false, true
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, false, true, false, true, true
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, true, true, true, true
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, false, true, true, true, true, false, true, true
        ));
        assert!(!m3_player_session_rust_world_time_allowed(
            true, true, true, true, true, true, false, false, true
        ));
    }
}

fn m3_player_action_durable_commit_recovery_jvm_option(
    durable_commit_capability_enabled: bool,
    durable_commit_policy_enabled: bool,
) -> Option<&'static str> {
    (durable_commit_capability_enabled && !durable_commit_policy_enabled)
        .then_some(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_JVM_PROPERTY)
}

fn m3_world_time_test_injection_jvm_options(
    m3_rust_world_time_probe: bool,
    finish_failure_sequence: Option<&str>,
    failure_event_sequence: Option<&str>,
    state_divergence_sequence: Option<&str>,
    disconnect_save_sequence: Option<&str>,
    verify_failure_reload_block_air: Option<&str>,
) -> Result<Vec<String>, String> {
    let finish_failure_sequence = finish_failure_sequence
        .map(|sequence| -> Result<u64, String> {
            if !m3_rust_world_time_probe {
                return Err(
                    "world-time finish failure injection requires the Rust-world-time probe".into(),
                );
            }
            let parsed = sequence.parse::<u64>().map_err(|error| {
                format!("world-time finish failure injection sequence is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != sequence {
                return Err("world-time finish failure injection sequence is not canonical".into());
            }
            Ok(parsed)
        })
        .transpose()?;
    let failure_event_sequence = failure_event_sequence
        .map(|sequence| -> Result<u64, String> {
            if !m3_rust_world_time_probe {
                return Err("world-time failure event requires the Rust-world-time probe".into());
            }
            let parsed = sequence.parse::<u64>().map_err(|error| {
                format!("world-time failure event sequence is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != sequence {
                return Err("world-time failure event sequence is not canonical".into());
            }
            Ok(parsed)
        })
        .transpose()?;
    let state_divergence_sequence = state_divergence_sequence
        .map(|sequence| -> Result<u64, String> {
            if !m3_rust_world_time_probe {
                return Err(
                    "world-time state divergence requires the Rust-world-time probe".into(),
                );
            }
            let parsed = sequence.parse::<u64>().map_err(|error| {
                format!("world-time state divergence sequence is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != sequence {
                return Err("world-time state divergence sequence is not canonical".into());
            }
            Ok(parsed)
        })
        .transpose()?;
    let disconnect_save_sequence = disconnect_save_sequence
        .map(|sequence| -> Result<u64, String> {
            if !m3_rust_world_time_probe {
                return Err(
                    "world-time disconnect-save injection requires the Rust-world-time probe"
                        .into(),
                );
            }
            let parsed = sequence.parse::<u64>().map_err(|error| {
                format!("world-time disconnect-save injection sequence is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != sequence {
                return Err(
                    "world-time disconnect-save injection sequence is not canonical".into(),
                );
            }
            Ok(parsed)
        })
        .transpose()?;
    if finish_failure_sequence.is_some()
        && disconnect_save_sequence.is_some()
        && finish_failure_sequence != disconnect_save_sequence
    {
        return Err(
            "world-time disconnect-save and finish-failure injections must target the same tick"
                .into(),
        );
    }
    if let Some(state_divergence_sequence) = state_divergence_sequence {
        if finish_failure_sequence.is_some() {
            return Err(
                "world-time finish failure and state divergence are mutually exclusive".into(),
            );
        }
        if failure_event_sequence != Some(state_divergence_sequence) {
            return Err("world-time state divergence requires its same-tick failure event".into());
        }
    }

    let verify_failure_reload_block_air = match verify_failure_reload_block_air {
        None | Some("0") => false,
        Some("1") if m3_rust_world_time_probe => true,
        Some("1") => {
            return Err(
                "world-time failure reload verification requires the Rust-world-time probe".into(),
            )
        }
        Some(_) => {
            return Err(format!(
                "{M3_WORLD_TIME_FAILURE_RELOAD_VERIFY_ENV} must be 0 or 1"
            ))
        }
    };

    let mut options = Vec::new();
    if let Some(sequence) = finish_failure_sequence {
        options.push(format!(
            "-Drsfabric.m3.testInjectWorldTimeFinishFailureSequence={sequence}"
        ));
    }
    if let Some(sequence) = failure_event_sequence {
        options.push(format!(
            "-Drsfabric.m3.testScheduleWorldTimeFailureEventSequence={sequence}"
        ));
    }
    if let Some(sequence) = state_divergence_sequence {
        options.push(format!(
            "-Drsfabric.m3.testInjectWorldTimeStateDivergenceSequence={sequence}"
        ));
    }
    if let Some(sequence) = disconnect_save_sequence {
        options.push(format!(
            "-Drsfabric.m3.testInjectWorldTimeDisconnectSaveSequence={sequence}"
        ));
    }
    if verify_failure_reload_block_air {
        options.push("-Drsfabric.m3.testVerifyWorldTimeFailureReloadBlockAir=true".into());
    }
    Ok(options)
}

fn m3_world_time_callback_write_jvm_options(
    m3_rust_world_time_probe: bool,
    scheduled_callback_write_sequence: Option<&str>,
) -> Result<Vec<String>, String> {
    let Some(sequence) = scheduled_callback_write_sequence else {
        return Ok(Vec::new());
    };
    if !m3_rust_world_time_probe {
        return Err(format!(
            "{M3_WORLD_TIME_CALLBACK_WRITE_ENV} requires the Rust-world-time probe"
        ));
    }
    let parsed = sequence.parse::<u64>().map_err(|error| {
        format!("scheduled world-time callback-write sequence is invalid: {error}")
    })?;
    if parsed == 0 || parsed.to_string() != sequence {
        return Err("scheduled world-time callback-write sequence is not canonical".into());
    }
    Ok(vec![format!(
        "-Drsfabric.m3.testScheduleWorldTimeCallbackWriteSequence={parsed}"
    )])
}

fn m3_world_time_unknown_callback_write_jvm_options(
    m3_rust_world_time_probe: bool,
    scheduled_callback_write_sequence: Option<&str>,
) -> Result<Vec<String>, String> {
    let Some(sequence) = scheduled_callback_write_sequence else {
        return Ok(Vec::new());
    };
    if !m3_rust_world_time_probe {
        return Err(format!(
            "{M3_WORLD_TIME_UNKNOWN_CALLBACK_WRITE_ENV} requires the Rust-world-time probe"
        ));
    }
    let parsed = sequence.parse::<u64>().map_err(|error| {
        format!("unknown scheduled world-time callback-write sequence is invalid: {error}")
    })?;
    if parsed == 0 || parsed.to_string() != sequence {
        return Err("unknown scheduled world-time callback-write sequence is not canonical".into());
    }
    Ok(vec![format!(
        "-Drsfabric.m3.testScheduleUnknownCallbackWorldTimeWriteSequence={parsed}"
    )])
}

fn m3_chunk_serializer_failure_jvm_options(
    enabled: Option<&str>,
    crash_after_failure: Option<&str>,
    m3_tick_gate: bool,
) -> Result<Vec<String>, String> {
    let enabled = match enabled {
        None | Some("0") => false,
        Some("1") => true,
        Some(_) => return Err(format!("{M3_CHUNK_SERIALIZER_FAILURE_ENV} must be 0 or 1")),
    };
    let crash_after_failure = match crash_after_failure {
        None | Some("0") => false,
        Some("1") => true,
        Some(_) => {
            return Err(format!(
                "{M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV} must be 0 or 1"
            ));
        }
    };
    if crash_after_failure && !enabled {
        return Err(format!(
            "{M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV} requires {M3_CHUNK_SERIALIZER_FAILURE_ENV}"
        ));
    }
    if (enabled || crash_after_failure) && !m3_tick_gate {
        return Err(format!(
            "{M3_CHUNK_SERIALIZER_FAILURE_ENV} and {M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV} require the M3 tick gate"
        ));
    }

    let mut options = Vec::new();
    if enabled {
        options.push("-Drsfabric.m3.injectChunkSerializerFailureOnce=true".into());
    }
    if crash_after_failure {
        options.push("-Drsfabric.m3.crashAfterChunkSerializerFailure=true".into());
    }
    Ok(options)
}

fn m3_chunk_serializer_queued_crash_jvm_options(
    enabled: Option<&str>,
    m3_tick_gate: bool,
) -> Result<Vec<String>, String> {
    match enabled {
        None | Some("0") => Ok(Vec::new()),
        Some("1") if m3_tick_gate => Ok(vec![
            "-Drsfabric.m3.crashWithQueuedMarkerChunkWrite=true".into()
        ]),
        Some("1") => Err(format!(
            "{M3_CHUNK_SERIALIZER_QUEUED_CRASH_ENV} requires the M3 tick gate"
        )),
        Some(_) => Err(format!(
            "{M3_CHUNK_SERIALIZER_QUEUED_CRASH_ENV} must be 0 or 1"
        )),
    }
}

fn m3_chunk_region_write_crash_jvm_options(
    enabled: Option<&str>,
    m3_tick_gate: bool,
) -> Result<Vec<String>, String> {
    match enabled {
        None | Some("0") => Ok(Vec::new()),
        Some("1") if m3_tick_gate => {
            Ok(vec!["-Drsfabric.m3.crashAfterMarkerRegionWrite=true".into()])
        }
        Some("1") => Err(format!(
            "{M3_CHUNK_REGION_WRITE_CRASH_ENV} requires the M3 tick gate"
        )),
        Some(_) => Err(format!("{M3_CHUNK_REGION_WRITE_CRASH_ENV} must be 0 or 1")),
    }
}

fn m3_region_write_delay_probe_jvm_options(
    isolated_offline_durable_inventory_action: bool,
    fault_mode: Option<&str>,
    delay_ms: Option<&str>,
    arm_file: Option<&str>,
    active_file: Option<&str>,
) -> Result<Vec<String>, String> {
    let configured = [fault_mode, delay_ms, arm_file, active_file]
        .iter()
        .any(Option::is_some);
    if !configured {
        return Ok(Vec::new());
    }
    if !isolated_offline_durable_inventory_action {
        return Err(
            "M3 region-write delay probe requires the isolated offline durable inventory action"
                .into(),
        );
    }
    if fault_mode != Some("delay") {
        return Err("M3 region-write delay probe requires fault mode `delay`".into());
    }
    // The short delay exercises a successful transaction. The long delay
    // exercises expiration of the production transaction save deadline.
    if !matches!(delay_ms, Some("7000" | "52000")) {
        return Err("M3 region-write delay probe requires 7000 or 52000 ms".into());
    }
    let arm_file =
        arm_file.ok_or_else(|| "M3 region-write delay probe has no arm-file path".to_string())?;
    let active_file = active_file
        .ok_or_else(|| "M3 region-write delay probe has no active-file path".to_string())?;
    let arm_path = Path::new(arm_file);
    let active_path = Path::new(active_file);
    if !arm_path.is_absolute()
        || !active_path.is_absolute()
        || arm_path == active_path
        || arm_file.bytes().any(|byte| byte == b'\n' || byte == b'\r')
        || active_file
            .bytes()
            .any(|byte| byte == b'\n' || byte == b'\r')
        || arm_path.parent().is_none()
        || arm_path.parent() != active_path.parent()
        || !arm_path.parent().is_some_and(Path::is_dir)
    {
        return Err("M3 region-write delay arm paths must be distinct absolute files in one existing directory".into());
    }
    Ok(vec!["-Drsfabric.m3.regionWriteFaultProbe=true".into()])
}

fn m3_player_persistence_jvm_options(
    mode: Option<&str>,
    position: Option<&str>,
) -> Result<Vec<String>, String> {
    match mode {
        None if position.is_none() => Ok(Vec::new()),
        None => Err(format!(
            "{M3_PLAYER_PERSISTENCE_POSITION_ENV} requires {M3_PLAYER_PERSISTENCE_MODE_ENV}"
        )),
        Some("seed") if position.is_none() => {
            Ok(vec!["-Drsfabric.m3.playerPersistenceProbe=seed".into()])
        }
        Some("seed") => Err(format!(
            "{M3_PLAYER_PERSISTENCE_POSITION_ENV} must be omitted during seed"
        )),
        Some("verify-empty") if position.is_none() => Ok(vec![
            "-Drsfabric.m3.playerPersistenceProbe=verify-empty".into(),
        ]),
        Some("verify-empty") => Err(format!(
            "{M3_PLAYER_PERSISTENCE_POSITION_ENV} must be omitted during verify-empty"
        )),
        Some("verify-stone") if position.is_none() => Ok(vec![
            "-Drsfabric.m3.playerPersistenceProbe=verify-stone".into(),
        ]),
        Some("verify-stone") => Err(format!(
            "{M3_PLAYER_PERSISTENCE_POSITION_ENV} must be omitted during verify-stone"
        )),
        Some("reload") => {
            let position = position.ok_or_else(|| {
                format!("{M3_PLAYER_PERSISTENCE_POSITION_ENV} is required during reload")
            })?;
            let coordinates = position
                .split(',')
                .map(str::parse::<i32>)
                .collect::<Result<Vec<_>, _>>()
                .map_err(|_| {
                    format!("{M3_PLAYER_PERSISTENCE_POSITION_ENV} must be x,y,z integers")
                })?;
            if coordinates.len() != 3
                || !(-30_000_000..=30_000_000).contains(&coordinates[0])
                || !(-64..=319).contains(&coordinates[1])
                || !(-30_000_000..=30_000_000).contains(&coordinates[2])
            {
                return Err(format!(
                    "{M3_PLAYER_PERSISTENCE_POSITION_ENV} is outside the Minecraft 1.20.1 world bounds"
                ));
            }
            Ok(vec![
                "-Drsfabric.m3.playerPersistenceProbe=reload".into(),
                format!(
                    "-Drsfabric.m3.playerPersistencePosition={},{},{}",
                    coordinates[0], coordinates[1], coordinates[2]
                ),
            ])
        }
        Some(_) => Err(format!(
            "{M3_PLAYER_PERSISTENCE_MODE_ENV} must be `seed`, `verify-empty`, `verify-stone`, or `reload`"
        )),
    }
}

fn m3_player_action_persistence_jvm_options(
    interaction_probe_enabled: bool,
    mode: Option<&str>,
    position: Option<&str>,
) -> Result<Vec<String>, String> {
    match (mode, position) {
        (None, None) => Ok(Vec::new()),
        (None, Some(_)) => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} requires {M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV}"
        )),
        (Some("prepare"), None) => Ok(vec![
            "-Drsfabric.m3.playerActionPersistenceProbe=prepare".into(),
        ]),
        (Some("prepare"), Some(_)) => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} must be omitted during prepare"
        )),
        (Some("seed"), _) if !interaction_probe_enabled => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV} requires {M3_PLAYER_ACTION_PROBE_ENV}=1"
        )),
        (Some("seed"), Some(position)) => {
            let coordinates = position
                .split(',')
                .map(str::parse::<i32>)
                .collect::<Result<Vec<_>, _>>()
                .map_err(|_| {
                    format!("{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} must be x,y,z integers")
                })?;
            if coordinates.len() != 3
                || !(-30_000_000..=30_000_000).contains(&coordinates[0])
                || !(-64..=319).contains(&coordinates[1])
                || !(-30_000_000..=30_000_000).contains(&coordinates[2])
            {
                return Err(format!(
                    "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} is outside the Minecraft 1.20.1 world bounds"
                ));
            }
            Ok(vec![
                "-Drsfabric.m3.playerActionPersistenceProbe=seed".into(),
                format!(
                    "-Drsfabric.m3.playerActionPersistencePosition={},{},{}",
                    coordinates[0], coordinates[1], coordinates[2]
                ),
            ])
        }
        (Some("seed"), None) => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} is required during seed"
        )),
        (
            Some(phase @ (
                "reload"
                    | "reload-air"
                    | "reload-air-readback"
                    | "reload-glass"
                    | "reload-glass-readback"
                    | "reload-gold"
                    | "reload-gold-readback"
                    | "reload-stone"
                    | "reload-next-rust"
                    | "reload-java-fallback-write"
                    | "reload-java-fallback"
                    | "reload-java-fallback-final"
            )),
            Some(position),
        ) => {
            let coordinates = position
                .split(',')
                .map(str::parse::<i32>)
                .collect::<Result<Vec<_>, _>>()
                .map_err(|_| {
                    format!("{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} must be x,y,z integers")
                })?;
            if coordinates.len() != 3
                || !(-30_000_000..=30_000_000).contains(&coordinates[0])
                || !(-64..=319).contains(&coordinates[1])
                || !(-30_000_000..=30_000_000).contains(&coordinates[2])
            {
                return Err(format!(
                    "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} is outside the Minecraft 1.20.1 world bounds"
                ));
            }
            Ok(vec![
                format!("-Drsfabric.m3.playerActionPersistenceProbe={phase}"),
                format!(
                    "-Drsfabric.m3.playerActionPersistencePosition={},{},{}",
                    coordinates[0], coordinates[1], coordinates[2]
                ),
            ])
        }
        (Some(
            "reload"
                | "reload-air"
                | "reload-air-readback"
                | "reload-glass"
                | "reload-glass-readback"
                | "reload-gold"
                | "reload-gold-readback"
                | "reload-stone"
                | "reload-next-rust"
                | "reload-java-fallback-write"
                | "reload-java-fallback"
                | "reload-java-fallback-final"
        ), None) => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} is required during reload"
        )),
        (Some(_), _) => Err(format!(
            "{M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV} must be `prepare`, `seed`, `reload`, `reload-air`, `reload-air-readback`, `reload-glass`, `reload-glass-readback`, `reload-gold`, `reload-gold-readback`, `reload-stone`, `reload-next-rust`, `reload-java-fallback-write`, `reload-java-fallback`, or `reload-java-fallback-final`"
        )),
    }
}

fn m3_player_action_dimension_jvm_options(dimension: Option<&str>) -> Result<Vec<String>, String> {
    match dimension {
        None => Ok(Vec::new()),
        Some("minecraft:the_nether" | "minecraft:the_end") => Ok(vec![format!(
            "-Drsfabric.m3.playerActionDimension={}",
            dimension.expect("matched Some")
        )]),
        Some(_) => Err(format!(
            "{M3_TEST_PLAYER_ACTION_DIMENSION_ENV} is restricted to minecraft:the_nether or minecraft:the_end"
        )),
    }
}

fn m3_player_dimension_travel_jvm_options(sequence: Option<&str>) -> Result<Vec<String>, String> {
    match sequence {
        None => Ok(Vec::new()),
        Some("overworld-nether-end") => Ok(vec![
            "-Drsfabric.m3.testDimensionTravelSequence=minecraft:overworld,minecraft:the_nether,minecraft:the_end"
                .into(),
        ]),
        Some(_) => Err(format!(
            "{M3_TEST_PLAYER_DIMENSION_TRAVEL_ENV} is restricted to `overworld-nether-end`"
        )),
    }
}

fn m3_player_action_prepare_position_jvm_options(
    dimension: Option<&str>,
    position: Option<&str>,
) -> Result<Vec<String>, String> {
    let Some(position) = position else {
        return Ok(Vec::new());
    };
    if dimension != Some("minecraft:the_end") {
        return Err(format!(
            "{M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV} is restricted to the vanilla End durable action fixture"
        ));
    }

    let coordinates = position
        .split(',')
        .map(str::parse::<i32>)
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| {
            format!("{M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV} must be x,y,z integers")
        })?;
    if coordinates.len() != 3
        || !(-29_999_984..=29_999_984).contains(&coordinates[0])
        || !(-64..=319).contains(&coordinates[1])
        || !(-29_999_984..=29_999_984).contains(&coordinates[2])
        || format!("{},{},{}", coordinates[0], coordinates[1], coordinates[2]) != position
    {
        return Err(format!(
            "{M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV} must be a canonical in-bounds x,y,z position"
        ));
    }
    Ok(vec![format!(
        "-Drsfabric.m3.playerActionPersistencePreparePosition={position}"
    )])
}

fn m3_dimension_scoped_recovery_capture_jvm_options(
    enabled: Option<&str>,
    exact_end_travel_profile: bool,
    action_dimension: Option<&str>,
    dimension_travel: Option<&str>,
    prepare_position: Option<&str>,
) -> Result<Vec<String>, String> {
    match enabled {
        None => Ok(Vec::new()),
        Some("1")
            if exact_end_travel_profile
                && action_dimension == Some("minecraft:the_end")
                && dimension_travel == Some("overworld-nether-end")
                && prepare_position.is_some()
                && m3_player_action_prepare_position_jvm_options(
                    action_dimension,
                    prepare_position,
                )
                .is_ok() =>
        {
            Ok(vec!["-Drsfabric.m3.testDimensionScopedRecovery=true".into()])
        }
        Some(_) => Err(format!(
            "{M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE_ENV} requires the exact dimension-travel End action profile"
        )),
    }
}

fn m3_dimension_scoped_recovery_expectations_jvm_options(
    expectations: Option<&str>,
    exact_end_gold_recovery_profile: bool,
    action_dimension: Option<&str>,
) -> Result<Vec<String>, String> {
    let Some(expectations) = expectations else {
        return Ok(Vec::new());
    };
    if !exact_end_gold_recovery_profile
        || action_dimension != Some("minecraft:the_end")
        || expectations.len() > 512
    {
        return Err(format!(
            "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} requires a bounded End recovery profile"
        ));
    }
    let mut entries = expectations.split(',');
    for dimension in ["minecraft:overworld", "minecraft:the_nether"] {
        let entry = entries.next().ok_or_else(|| {
            format!("{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} is incomplete")
        })?;
        let (received_dimension, cell) = entry.split_once('=').ok_or_else(|| {
            format!("{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} is malformed")
        })?;
        if received_dimension != dimension {
            return Err(format!(
                "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} must use canonical dimension order"
            ));
        }
        let (block, state_id) = cell.split_once('|').ok_or_else(|| {
            format!("{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has a malformed cell")
        })?;
        let Some((namespace, path)) = block.split_once(':') else {
            return Err(format!(
                "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has an invalid block ID"
            ));
        };
        if namespace.is_empty()
            || path.is_empty()
            || !namespace.bytes().all(|byte| {
                byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_.-".contains(&byte)
            })
            || !path.bytes().all(|byte| {
                byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_./-".contains(&byte)
            })
        {
            return Err(format!(
                "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has a noncanonical block ID"
            ));
        }
        let parsed_state_id = state_id.parse::<u32>().map_err(|_| {
            format!("{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has an invalid state ID")
        })?;
        if parsed_state_id.to_string() != state_id {
            return Err(format!(
                "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has a noncanonical state ID"
            ));
        }
        if parsed_state_id > i32::MAX as u32 {
            return Err(format!(
                "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} state ID exceeds Java's bound"
            ));
        }
    }
    if entries.next().is_some() {
        return Err(format!(
            "{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} has extra dimensions"
        ));
    }
    Ok(vec![format!(
        "-Drsfabric.m3.dimensionScopedRecoveryExpectations={expectations}"
    )])
}

fn m3_save_timing_probe_jvm_options(
    enabled: Option<&str>,
    allowed_runtime: bool,
) -> Result<Vec<String>, String> {
    match (enabled, allowed_runtime) {
        (None, _) => Ok(Vec::new()),
        (Some("1"), true) => Ok(vec!["-Drsfabric.m3.saveTimingProbe=true".into()]),
        (Some("1"), false) => Err(format!(
            "{M3_SAVE_TIMING_PROBE_ENV} is restricted to an isolated M3 player-session runtime"
        )),
        (Some(_), _) => Err(format!("{M3_SAVE_TIMING_PROBE_ENV} must be 1 when enabled")),
    }
}

fn m3_save_timing_probe_runtime_allowed(
    installed_m3_player_session_runtime: bool,
    phase4_runtime_mode: Option<&str>,
    m3_tick_gate: bool,
    m3_java_world_authority: bool,
    m3_rust_world_time: bool,
    player_action_probe: bool,
    player_action_transaction_probe: bool,
    durable_player_action: bool,
) -> bool {
    installed_m3_player_session_runtime
        || (phase4_runtime_mode == Some("m3-rust-player-session")
            && m3_tick_gate
            && m3_java_world_authority
            && m3_rust_world_time
            && player_action_probe
            && player_action_transaction_probe
            && durable_player_action)
}

fn m3_player_action_cross_target_jvm_options(
    enabled: bool,
    position: Option<&str>,
    same_cell_java_fallback: bool,
) -> Result<Vec<String>, String> {
    const ENABLED_ENV: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE";
    const POSITION_ENV: &str = "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION";
    if !enabled {
        return if position.is_none() && !same_cell_java_fallback {
            Ok(Vec::new())
        } else {
            Err(format!(
                "{POSITION_ENV} and same-cell fallback require {ENABLED_ENV}=1"
            ))
        };
    }
    let mut options = vec!["-Drsfabric.m3.playerActionCrossTargetProbe=true".into()];
    if same_cell_java_fallback {
        if position.is_some() {
            return Err(format!(
                "same-cell fallback cannot be combined with {POSITION_ENV}"
            ));
        }
        options.push("-Drsfabric.m3.playerActionSameCellJavaFallbackProbe=true".into());
    }
    if let Some(position) = position {
        let coordinates = position
            .split(',')
            .map(str::parse::<i32>)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| format!("{POSITION_ENV} must contain canonical x,y,z integers"))?;
        if coordinates.len() != 3
            || !(-29_999_984..=29_999_984).contains(&coordinates[0])
            || !(-64..=319).contains(&coordinates[1])
            || !(-29_999_984..=29_999_984).contains(&coordinates[2])
            || format!("{},{},{}", coordinates[0], coordinates[1], coordinates[2]) != position
        {
            return Err(format!(
                "{POSITION_ENV} is not a canonical in-bounds position"
            ));
        }
        options.push(format!(
            "-Drsfabric.m3.playerActionCrossTargetPosition={position}"
        ));
        options.push("-Drsfabric.m3.playerActionCrossTargetFixtureProbe=true".into());
    }
    Ok(options)
}

fn m3_java_fallback_after_write_crash_jvm_options(
    same_cell_java_fallback: bool,
    crash_after_write: bool,
) -> Result<Vec<String>, String> {
    if crash_after_write && !same_cell_java_fallback {
        return Err(format!(
            "{M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_ENV} requires the same-cell Java-fallback profile"
        ));
    }
    Ok(if crash_after_write {
        vec!["-Drsfabric.m3.crashAfterJavaFallbackBreakWrite=true".into()]
    } else {
        Vec::new()
    })
}

static PHASE4_CALLBACK_STATE: OnceLock<Arc<Phase4CallbackState>> = OnceLock::new();
static EMBEDDED_WORLD_AUTHORITY: OnceLock<WorldAuthorityLease> = OnceLock::new();

/// Best-effort cleanup of M3 receipt journal backing files before early smoke failure exits.
pub fn cleanup_m3_receipt_journal_global() {
    if let Some(callbacks) = PHASE4_CALLBACK_STATE.get() {
        if let Some(gate) = callbacks.m3_tick_gate.as_ref() {
            gate.cleanup_receipt_journal_files();
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Phase8PromotionSavedState {
    pub rust_event_sequence: u64,
    pub mod_state: String,
    pub player_uuid: String,
    pub diamond_count: i32,
}

#[cfg(target_os = "linux")]
struct Phase8PromotionContext {
    evidence_fd: libc::c_int,
    world_id: Uuid,
    profile_sha256: String,
    token: String,
    player_uuid: Uuid,
    expected_diamonds: i32,
}

#[cfg(not(target_os = "linux"))]
struct Phase8PromotionContext;

#[cfg(target_os = "linux")]
struct PromotionWorkerConfig {
    world_root: PathBuf,
    world_name: String,
    world_id: Uuid,
    authority_fd: RawFd,
    readiness_fd: RawFd,
    evidence_fd: RawFd,
    dli_config_fd: RawFd,
    server_properties_fd: RawFd,
    snapshot_lock_fd: RawFd,
    classpath: String,
    observer_agent: PathBuf,
    native_agent: PathBuf,
    raw_properties_sha256: String,
    profile_sha256: String,
    launch_identity_sha256: String,
    token: String,
    player_uuid: Uuid,
    expected_diamonds: i32,
}

#[cfg(target_os = "linux")]
impl PromotionWorkerConfig {
    fn from_environment() -> Result<Self, String> {
        fn required(name: &str) -> Result<String, String> {
            std::env::var(name).map_err(|_| format!("{name} is required for Phase 8 promotion"))
        }

        fn descriptor(name: &str) -> Result<RawFd, String> {
            let value = required(name)?;
            let descriptor = value
                .parse::<RawFd>()
                .map_err(|_| format!("{name} must be an open descriptor number"))?;
            if descriptor < 3 || unsafe { libc::fcntl(descriptor, libc::F_GETFD) } == -1 {
                return Err(format!("{name} does not identify an open descriptor"));
            }
            Ok(descriptor)
        }

        fn validate_sha256(name: &str, value: String) -> Result<String, String> {
            if value.len() != 64
                || !value
                    .bytes()
                    .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
            {
                return Err(format!("{name} must be lowercase SHA-256 hex"));
            }
            Ok(value)
        }

        let authority_fd = descriptor("RS_FABRIC_WORLD_AUTHORITY_FD")?;
        let readiness_fd = descriptor("RS_FABRIC_WORLD_AUTHORITY_READINESS_FD")?;
        let evidence_fd = descriptor("RS_FABRIC_PHASE8_LIFECYCLE_EVIDENCE_FD")?;
        let dli_config_fd = descriptor("RS_FABRIC_DLI_CONFIG_FD")?;
        let server_properties_fd = descriptor("RS_FABRIC_SERVER_PROPERTIES_FD")?;
        let classpath_fd = descriptor("RS_FABRIC_LAUNCH_CLASSPATH_FD")?;
        let snapshot_lock_fd = descriptor("RS_FABRIC_LAUNCH_SNAPSHOT_LOCK_FD")?;
        let mut descriptors = [
            authority_fd,
            readiness_fd,
            evidence_fd,
            dli_config_fd,
            server_properties_fd,
            classpath_fd,
            snapshot_lock_fd,
        ];
        descriptors.sort_unstable();
        if descriptors.windows(2).any(|pair| pair[0] == pair[1]) {
            return Err("Phase 8 promotion descriptors must be distinct".into());
        }
        // SAFETY: fstat/fcntl only inspect the inherited descriptors before JNI
        // starts. Their ownership remains with this supervisor process.
        let mut authority_metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe { libc::fstat(authority_fd, authority_metadata.as_mut_ptr()) } == -1 {
            return Err("inherited world authority descriptor is not a directory".into());
        }
        let authority_metadata = unsafe { authority_metadata.assume_init() };
        if authority_metadata.st_mode & libc::S_IFMT != libc::S_IFDIR {
            return Err("inherited world authority descriptor is not a directory".into());
        }
        for (fd, name) in [
            (readiness_fd, "authority readiness"),
            (evidence_fd, "lifecycle evidence"),
        ] {
            let mut metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
            if unsafe { libc::fstat(fd, metadata.as_mut_ptr()) } == -1
                || unsafe { metadata.assume_init() }.st_mode & libc::S_IFMT != libc::S_IFIFO
                || unsafe { libc::fcntl(fd, libc::F_GETFL) } & libc::O_ACCMODE != libc::O_WRONLY
            {
                return Err(format!(
                    "inherited {name} descriptor is not a write-only pipe"
                ));
            }
        }
        let mut dli_metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe { libc::fstat(dli_config_fd, dli_metadata.as_mut_ptr()) } == -1
            || unsafe { dli_metadata.assume_init() }.st_mode & libc::S_IFMT != libc::S_IFREG
        {
            return Err("inherited Loom config descriptor is not a regular file".into());
        }
        let required_seals =
            libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
        let seals = unsafe { libc::fcntl(dli_config_fd, libc::F_GET_SEALS) };
        if seals == -1 || seals & required_seals != required_seals {
            return Err("inherited Loom config descriptor is not immutably sealed".into());
        }
        let mut properties_metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe { libc::fstat(server_properties_fd, properties_metadata.as_mut_ptr()) } == -1
            || unsafe { properties_metadata.assume_init() }.st_mode & libc::S_IFMT != libc::S_IFREG
        {
            return Err("inherited server.properties descriptor is not a regular file".into());
        }
        let properties_seals = unsafe { libc::fcntl(server_properties_fd, libc::F_GET_SEALS) };
        if properties_seals == -1 || properties_seals & required_seals != required_seals {
            return Err("inherited server.properties descriptor is not immutably sealed".into());
        }
        let classpath_bytes = read_bounded_snapshot_descriptor_with_limit(
            classpath_fd,
            16 * 1024 * 1024,
            "launch classpath",
        )?;
        let classpath = String::from_utf8(classpath_bytes)
            .map_err(|_| "inherited launch classpath is not valid UTF-8".to_string())?;
        if classpath.is_empty() {
            return Err("inherited launch classpath is empty".into());
        }
        let snapshot_root = PathBuf::from(required("RS_FABRIC_LAUNCH_SNAPSHOT_ROOT")?)
            .canonicalize()
            .map_err(|error| format!("cannot resolve launch snapshot root: {error}"))?;
        if !snapshot_root.is_absolute()
            || snapshot_root.starts_with("/tmp")
            || snapshot_root.starts_with("/var/tmp")
        {
            return Err(
                "launch snapshot root must be persistent and outside system temporary storage"
                    .into(),
            );
        }
        let lock_path = PathBuf::from(format!("/proc/self/fd/{snapshot_lock_fd}"))
            .canonicalize()
            .map_err(|error| format!("cannot resolve launch snapshot lock: {error}"))?;
        if lock_path != snapshot_root.join(".lifetime-lock") {
            return Err(
                "launch snapshot lock descriptor does not belong to the pinned snapshot root"
                    .into(),
            );
        }
        let root_metadata = std::fs::symlink_metadata(&snapshot_root)
            .map_err(|error| format!("cannot inspect launch snapshot root: {error}"))?;
        if !root_metadata.is_dir() || root_metadata.permissions().mode() & 0o222 != 0 {
            return Err("launch snapshot root is not a read-only directory".into());
        }
        let observer_agent = PathBuf::from(required("RS_FABRIC_LAUNCH_OBSERVER_AGENT")?)
            .canonicalize()
            .map_err(|error| format!("cannot resolve snapshot observer agent: {error}"))?;
        let evidence_descriptor_flags = unsafe { libc::fcntl(evidence_fd, libc::F_GETFD) };
        if evidence_descriptor_flags == -1
            || unsafe {
                libc::fcntl(
                    evidence_fd,
                    libc::F_SETFD,
                    evidence_descriptor_flags | libc::FD_CLOEXEC,
                )
            } == -1
            || unsafe { libc::fcntl(evidence_fd, libc::F_GETFD) } & libc::FD_CLOEXEC == 0
        {
            return Err("cannot prevent lifecycle evidence descriptor inheritance".into());
        }
        for (fd, name) in [
            (classpath_fd, "launch classpath snapshot"),
            (snapshot_lock_fd, "launch snapshot lifetime lock"),
        ] {
            let flags = unsafe { libc::fcntl(fd, libc::F_GETFD) };
            if flags == -1
                || unsafe { libc::fcntl(fd, libc::F_SETFD, flags | libc::FD_CLOEXEC) } == -1
                || unsafe { libc::fcntl(fd, libc::F_GETFD) } & libc::FD_CLOEXEC == 0
            {
                return Err(format!("cannot prevent {name} descriptor inheritance"));
            }
        }

        let world_root = PathBuf::from(required("RS_FABRIC_WORLD_ROOT")?);
        if !world_root.is_absolute()
            || world_root
                .canonicalize()
                .map_err(|error| format!("cannot resolve inherited world root: {error}"))?
                != world_root
        {
            return Err("inherited world root must be its canonical absolute path".into());
        }
        let world_name = required("RS_FABRIC_RESOLVED_WORLD_NAME")?;
        let world_id_text = required("RS_FABRIC_WORLD_ID")?;
        let world_id = Uuid::parse_str(&world_id_text)
            .map_err(|error| format!("invalid inherited world UUID: {error}"))?;
        if world_id.is_nil() || world_id.to_string() != world_id_text {
            return Err("inherited world UUID must be canonical and non-nil".into());
        }
        let token = required("RS_FABRIC_PHASE8_PROMOTION_TOKEN")?;
        if token.is_empty()
            || token.len() > 64
            || !token
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
        {
            return Err("Phase 8 promotion token is invalid".into());
        }
        let player_uuid_text = required("RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID")?;
        let player_uuid = Uuid::parse_str(&player_uuid_text)
            .map_err(|error| format!("invalid promotion player UUID: {error}"))?;
        if player_uuid.is_nil() || player_uuid.to_string() != player_uuid_text {
            return Err("promotion player UUID must be canonical and non-nil".into());
        }
        let native_agent = PathBuf::from(required("RS_FABRIC_WORLD_AUTHORITY_AGENT")?)
            .canonicalize()
            .map_err(|error| format!("cannot resolve inherited native agent: {error}"))?;
        if !native_agent.is_file()
            || native_agent.to_string_lossy().contains('=')
            || !native_agent.starts_with(snapshot_root.join("agents"))
            || !observer_agent.is_file()
            || !observer_agent.starts_with(snapshot_root.join("agents"))
        {
            return Err("inherited native agent path is invalid for JVM option encoding".into());
        }
        for entry in std::env::split_paths(std::ffi::OsStr::new(&classpath)) {
            if !entry.is_absolute()
                || entry.canonicalize().map_err(|error| {
                    format!(
                        "cannot resolve launch snapshot classpath entry {}: {error}",
                        entry.display()
                    )
                })? != entry
                || !entry.starts_with(&snapshot_root)
            {
                return Err(format!(
                    "launch classpath entry does not identify an artifact under the pinned snapshot root: {}",
                    entry.display()
                ));
            }
        }
        let raw_properties_sha256 = validate_sha256(
            "RS_FABRIC_READINESS_RAW_PROPERTIES_SHA256",
            required("RS_FABRIC_READINESS_RAW_PROPERTIES_SHA256")?,
        )?;
        let properties_bytes = read_bounded_snapshot_descriptor(server_properties_fd)?;
        if format!("{:x}", Sha256::digest(&properties_bytes)) != raw_properties_sha256 {
            return Err(
                "inherited server.properties descriptor differs from its authorized digest".into(),
            );
        }
        let config = Self {
            world_root,
            world_name,
            world_id,
            authority_fd,
            readiness_fd,
            evidence_fd,
            dli_config_fd,
            server_properties_fd,
            snapshot_lock_fd,
            classpath,
            observer_agent,
            native_agent,
            raw_properties_sha256,
            profile_sha256: validate_sha256(
                "RS_FABRIC_PHASE8_PROMOTION_PROFILE_SHA256",
                required("RS_FABRIC_PHASE8_PROMOTION_PROFILE_SHA256")?,
            )?,
            launch_identity_sha256: validate_sha256(
                "RS_FABRIC_PHASE8_LAUNCH_IDENTITY_SHA256",
                required("RS_FABRIC_PHASE8_LAUNCH_IDENTITY_SHA256")?,
            )?,
            token,
            player_uuid,
            expected_diamonds: 3,
        };
        for name in [
            "RS_FABRIC_WORLD_AUTHORITY_FD",
            "RS_FABRIC_WORLD_AUTHORITY_READINESS_FD",
            "RS_FABRIC_PHASE8_LIFECYCLE_EVIDENCE_FD",
            "RS_FABRIC_DLI_CONFIG_FD",
            "RS_FABRIC_SERVER_PROPERTIES_FD",
            "RS_FABRIC_LAUNCH_CLASSPATH_FD",
            "RS_FABRIC_LAUNCH_SNAPSHOT_LOCK_FD",
            "RS_FABRIC_LAUNCH_SNAPSHOT_ROOT",
            "RS_FABRIC_LAUNCH_CLASSPATH_SHA256",
            "RS_FABRIC_LAUNCH_OBSERVER_AGENT",
            "RS_FABRIC_LAUNCH_NATIVE_AGENT",
        ] {
            std::env::remove_var(name);
        }
        Ok(config)
    }
}

#[cfg(target_os = "linux")]
fn read_bounded_snapshot_descriptor(descriptor: RawFd) -> Result<Vec<u8>, String> {
    use crate::java_properties::MAX_PROPERTIES_BYTES;

    read_bounded_snapshot_descriptor_with_limit(
        descriptor,
        MAX_PROPERTIES_BYTES,
        "server.properties",
    )
}

#[cfg(target_os = "linux")]
fn read_bounded_snapshot_descriptor_with_limit(
    descriptor: RawFd,
    maximum_bytes: u64,
    description: &str,
) -> Result<Vec<u8>, String> {
    const REQUIRED_SEALS: libc::c_int =
        libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
    let mut metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
    // SAFETY: fstat initializes metadata for the descriptor being read.
    if unsafe { libc::fstat(descriptor, metadata.as_mut_ptr()) } == -1 {
        return Err(format!(
            "cannot inspect immutable {description} descriptor: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: successful fstat initialized the complete metadata structure.
    let metadata = unsafe { metadata.assume_init() };
    if metadata.st_mode & libc::S_IFMT != libc::S_IFREG {
        return Err(format!(
            "inherited {description} descriptor is not a regular file"
        ));
    }
    if metadata.st_size < 0 || metadata.st_size as u64 > maximum_bytes {
        return Err(format!(
            "{description} snapshot exceeds the {maximum_bytes}-byte bound"
        ));
    }
    // SAFETY: F_GET_SEALS reads immutability seals for this valid descriptor.
    let seals = unsafe { libc::fcntl(descriptor, libc::F_GET_SEALS) };
    if seals == -1 || seals & REQUIRED_SEALS != REQUIRED_SEALS {
        return Err(format!(
            "inherited {description} descriptor is not immutably sealed"
        ));
    }
    let mut bytes = Vec::new();
    let mut buffer = [0_u8; 8192];
    loop {
        let offset = libc::off_t::try_from(bytes.len())
            .map_err(|_| "server.properties snapshot offset exceeds the platform limit")?;
        // SAFETY: descriptor is a previously validated sealed regular file,
        // buffer is writable for its full length, and pread does not mutate the
        // shared file offset.
        let count =
            unsafe { libc::pread(descriptor, buffer.as_mut_ptr().cast(), buffer.len(), offset) };
        if count == -1 {
            let error = std::io::Error::last_os_error();
            if error.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(format!(
                "cannot read immutable {description} descriptor: {error}"
            ));
        }
        if count == 0 {
            return Ok(bytes);
        }
        let count = count as usize;
        if bytes.len().saturating_add(count) as u64 > maximum_bytes {
            return Err(format!(
                "{description} snapshot exceeds the {maximum_bytes}-byte bound"
            ));
        }
        bytes.extend_from_slice(&buffer[..count]);
    }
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
    server_lifecycle_observed: AtomicBool,
    server_stopped: AtomicBool,
    server_stop_callback_complete: AtomicBool,
    server_stop_event_verified: AtomicBool,
    server_stop_callback_verified: AtomicBool,
    server_stop_requested: AtomicBool,
    m3_server_stopping_seen: AtomicBool,
    m3_stop_started_at: OnceLock<Instant>,
    m3_stopped_inventory_receipt: OnceLock<crate::m3_world_commit::M3WorldCommitReceipt>,
    listener_interest: AtomicU64,
    event_dispatches: AtomicU64,
    server_identity: Mutex<Option<i32>>,
    server_class: Mutex<Option<String>>,
    contamination: Mutex<JavaContaminationMap>,
    phase6_handles: Mutex<Phase6JavaObjectHandles>,
    phase7_probe: bool,
    phase10_probe: bool,
    phase8_world_state_probe: bool,
    m3_rust_world_time_state_divergence_probe: bool,
    m3_rust_world_time_finish_failure_probe: bool,
    m3_tick_gate: Option<M3TickGate<'static>>,
    phase8_promotion_context: Option<Phase8PromotionContext>,
    phase8_promotion_saved_state: Mutex<Option<Phase8PromotionSavedState>>,
    phase8_promotion_save_failure: Mutex<Option<String>>,
    #[cfg(target_os = "linux")]
    phase8_promotion_evidence_published: AtomicBool,
    phase7_checkpoints: AtomicU64,
    phase10_checkpoints: AtomicU64,
    phase10_observed_additions: AtomicU64,
    phase10_observed_removals: AtomicU64,
    phase10_handles_released_on_server_stop: AtomicUsize,
    runtime_guard: RuntimeGuard,
    failure: Mutex<Option<String>>,
    deferred_startup_rejection: Mutex<Option<String>>,
}

impl Phase4CallbackState {
    fn new(
        phase7_probe: bool,
        phase10_probe: bool,
        phase8_world_state_probe: bool,
        m3_rust_world_time_state_divergence_probe: bool,
        m3_rust_world_time_finish_failure_probe: bool,
        phase8_promotion_context: Option<Phase8PromotionContext>,
        m3_tick_gate: Option<M3TickGate<'static>>,
    ) -> Self {
        Self {
            server_started: AtomicBool::new(false),
            server_lifecycle_observed: AtomicBool::new(false),
            server_stopped: AtomicBool::new(false),
            server_stop_callback_complete: AtomicBool::new(false),
            server_stop_event_verified: AtomicBool::new(false),
            server_stop_callback_verified: AtomicBool::new(false),
            server_stop_requested: AtomicBool::new(false),
            m3_server_stopping_seen: AtomicBool::new(false),
            m3_stop_started_at: OnceLock::new(),
            m3_stopped_inventory_receipt: OnceLock::new(),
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
            m3_rust_world_time_state_divergence_probe,
            m3_rust_world_time_finish_failure_probe,
            m3_tick_gate,
            phase8_promotion_context,
            phase8_promotion_saved_state: Mutex::new(None),
            phase8_promotion_save_failure: Mutex::new(None),
            #[cfg(target_os = "linux")]
            phase8_promotion_evidence_published: AtomicBool::new(false),
            phase7_checkpoints: AtomicU64::new(0),
            phase10_checkpoints: AtomicU64::new(0),
            phase10_observed_additions: AtomicU64::new(0),
            phase10_observed_removals: AtomicU64::new(0),
            phase10_handles_released_on_server_stop: AtomicUsize::new(0),
            runtime_guard: RuntimeGuard::default(),
            failure: Mutex::new(None),
            deferred_startup_rejection: Mutex::new(None),
        }
    }

    fn record_server(&self, class_name: String, identity: i32) -> Result<(), String> {
        if !is_expected_fabric_server_class(&class_name) {
            return Err(format!(
                "server lifecycle callback received {}, expected {} or {}",
                class_name, EXPECTED_FABRIC_SERVER_CLASS, EXPECTED_INTERMEDIARY_FABRIC_SERVER_CLASS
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

    fn defer_startup_rejection(&self, message: String) -> bool {
        let Ok(mut deferred) = self.deferred_startup_rejection.lock() else {
            return false;
        };
        if deferred.is_some() {
            return false;
        }
        *deferred = Some(message);
        true
    }

    fn finalize_deferred_startup_rejection(&self) -> bool {
        let Ok(mut deferred) = self.deferred_startup_rejection.lock() else {
            return false;
        };
        let Some(failure) = deferred.as_ref().cloned() else {
            return false;
        };
        self.fail(failure);
        *deferred = None;
        true
    }

    fn failure(&self) -> Option<String> {
        self.failure.lock().ok().and_then(|failure| failure.clone())
    }

    fn start_m3_stop_budget(&self) {
        if self.m3_tick_gate.is_some() {
            self.m3_stop_started_at.get_or_init(Instant::now);
        }
    }

    fn server_stop_pending(&self) -> bool {
        if !self.server_stopped.load(Ordering::Acquire) {
            return false;
        }
        if !self.server_stop_callback_complete.load(Ordering::Acquire) {
            return true;
        }
        self.deferred_startup_rejection
            .lock()
            .map(|deferred| deferred.is_some())
            .unwrap_or(true)
    }

    fn invalidate_runtime_requirement(&self, kind: &str, subject: &str) -> bool {
        self.runtime_guard
            .invalidate(RuntimeRequirementKind::parse(kind), subject)
    }

    fn runtime_requirement(&self) -> Option<RuntimeRequirement> {
        self.runtime_guard.requirement()
    }

    fn phase8_promotion_saved_state(&self) -> Option<Phase8PromotionSavedState> {
        self.phase8_promotion_saved_state
            .lock()
            .ok()
            .and_then(|state| state.clone())
    }

    fn phase8_promotion_save_failure(&self) -> Option<String> {
        self.phase8_promotion_save_failure
            .lock()
            .ok()
            .and_then(|failure| failure.clone())
    }

    fn record_phase8_promotion_saved_state(
        &self,
        saved_state: Phase8PromotionSavedState,
    ) -> Result<(), String> {
        if self.phase8_promotion_context.is_none() {
            return Err("Phase 8 save evidence arrived outside a promotion worker".into());
        }
        let player_uuid = Uuid::parse_str(&saved_state.player_uuid)
            .map_err(|_| "Phase 8 saved player UUID is invalid".to_string())?;
        if saved_state.rust_event_sequence == 0
            || saved_state.mod_state.len() > 128
            || saved_state.player_uuid.len() > 36
            || !(0..=4096).contains(&saved_state.diamond_count)
            || player_uuid.is_nil()
            || player_uuid.to_string() != saved_state.player_uuid
        {
            return Err("Phase 8 save evidence contains an invalid or oversized field".into());
        }
        let mut current = self
            .phase8_promotion_saved_state
            .lock()
            .map_err(|_| "Phase 8 save evidence lock is poisoned".to_string())?;
        if current.is_some() {
            return Err("Phase 8 save evidence was reported more than once".into());
        }
        *current = Some(saved_state);
        Ok(())
    }

    fn record_phase8_promotion_save_failure(&self, failure: String) -> Result<(), String> {
        if self.phase8_promotion_context.is_none() {
            return Err("Phase 8 save failure arrived outside a promotion worker".into());
        }
        let failure = failure.chars().take(512).collect::<String>();
        let mut current = self
            .phase8_promotion_save_failure
            .lock()
            .map_err(|_| "Phase 8 save failure lock is poisoned".to_string())?;
        if current.is_some() {
            return Err("Phase 8 save failure was reported more than once".into());
        }
        *current = Some(failure);
        Ok(())
    }

    #[cfg(target_os = "linux")]
    fn publish_phase8_promotion_evidence(
        &self,
        runtime_requirement: Option<RuntimeRequirement>,
        event_dispatches: u64,
    ) -> Result<(), String> {
        let context = self.phase8_promotion_context.as_ref().ok_or_else(|| {
            "Phase 8 promotion evidence was requested outside its worker".to_string()
        })?;
        if let Some(failure) = self.phase8_promotion_save_failure() {
            return Err(format!("normal Hybrid save proof failed: {failure}"));
        }
        let requirement = runtime_requirement
            .ok_or_else(|| "Phase 8 runtime requirement was not latched".to_string())?;
        if requirement.kind != RuntimeRequirementKind::UnplannedClassDefinition {
            return Err(
                "Phase 8 promotion was not triggered by an unplanned class definition".into(),
            );
        }
        let saved = self
            .phase8_promotion_saved_state()
            .ok_or_else(|| "Phase 8 worker has no normal-save verification record".to_string())?;
        let expected_marker = format!("phase8-promotion:{}", context.token);
        if event_dispatches == 0
            || saved.rust_event_sequence != event_dispatches
            || saved.mod_state != expected_marker
            || saved.player_uuid != context.player_uuid.to_string()
            || saved.diamond_count != context.expected_diamonds
        {
            return Err(format!(
                "Phase 8 worker save record does not match the latched runtime requirement: dispatches={event_dispatches}, saved={saved:?}"
            ));
        }
        if self
            .phase8_promotion_evidence_published
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return Err("Phase 8 worker evidence was already published".into());
        }
        let bytes = encode_worker_save(&WorkerSaveEvidence {
            world_id: context.world_id,
            profile_sha256: context.profile_sha256.clone(),
            rust_event_sequence: saved.rust_event_sequence,
            mod_state: saved.mod_state,
            player_uuid: context.player_uuid,
            diamond_count: saved.diamond_count,
        })?;
        let mut remaining = bytes.as_slice();
        while !remaining.is_empty() {
            #[cfg(target_os = "windows")]
            let write_length = libc::c_uint::try_from(remaining.len())
                .map_err(|_| "Phase 8 worker evidence write exceeds the platform limit")?;
            #[cfg(not(target_os = "windows"))]
            let write_length = remaining.len();
            // SAFETY: the descriptor was validated as the inherited private
            // write-only lifecycle pipe and remains open for this worker.
            let written = unsafe {
                libc::write(context.evidence_fd, remaining.as_ptr().cast(), write_length)
            };
            if written > 0 {
                remaining = &remaining[written as usize..];
            } else {
                let error = std::io::Error::last_os_error();
                if error.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(format!(
                    "cannot publish Phase 8 worker lifecycle evidence: {error}"
                ));
            }
        }
        Ok(())
    }

    #[cfg(not(target_os = "linux"))]
    fn publish_phase8_promotion_evidence(
        &self,
        _runtime_requirement: Option<RuntimeRequirement>,
        _event_dispatches: u64,
    ) -> Result<(), String> {
        let _ = self.phase8_promotion_context.is_some();
        Err("Phase 8 promotion evidence requires Linux worker supervision".into())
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

fn is_expected_fabric_server_class(class_name: &str) -> bool {
    matches!(
        class_name,
        EXPECTED_FABRIC_SERVER_CLASS | EXPECTED_INTERMEDIARY_FABRIC_SERVER_CLASS
    )
}

fn expected_rust_world_time_finish_failure_stop(
    probe_enabled: bool,
    state_divergence_probe_enabled: bool,
    failure: Option<TickGateFault>,
    granted_ticks: u64,
    acknowledged_ticks: u64,
    has_pending_request: bool,
) -> bool {
    probe_enabled
        && failure
            == Some(if state_divergence_probe_enabled {
                TickGateFault::WorldTimeStateDiverged
            } else {
                TickGateFault::Cancelled
            })
        && granted_ticks == acknowledged_ticks.saturating_add(1)
        && !has_pending_request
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
    _embedded_launch_lifetime: Option<crate::execution_profile::M3EmbeddedFabricLaunchLifetime>,
}

impl Drop for JavaCallbackRuntime {
    fn drop(&mut self) {
        self.cleanup_m3_receipt_journal();
    }
}

/// Persisted block state required by an installed-player-session reload profile.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3PlayerActionReloadExpectation {
    Air,
    AirReadbackOnly,
    Glass,
    GlassReadbackOnly,
    Gold,
    GoldReadbackOnly,
    Stone,
}

impl M3PlayerActionReloadExpectation {
    fn persistence_mode(self) -> &'static str {
        match self {
            Self::Air => "reload-air",
            Self::AirReadbackOnly => "reload-air-readback",
            Self::Glass => "reload-glass",
            Self::GlassReadbackOnly => "reload-glass-readback",
            Self::Gold => "reload-gold",
            Self::GoldReadbackOnly => "reload-gold-readback",
            Self::Stone => "reload-stone",
        }
    }

    fn expects_air_state(self) -> bool {
        matches!(self, Self::Air | Self::AirReadbackOnly)
    }

    fn requires_empty_inventory_verification(self) -> bool {
        matches!(
            self,
            Self::Glass
                | Self::GlassReadbackOnly
                | Self::Gold
                | Self::GoldReadbackOnly
                | Self::Stone
        )
    }
}

fn m3_durable_startup_recovery_profile_is_isolated(
    player_session_runtime_probe: bool,
    player_action_transaction_probe: bool,
    player_inventory_callback_probe: bool,
    player_persistence_verify_empty: bool,
    player_persistence_verify_stone: bool,
    player_action_reload_position: Option<(i32, i32, i32)>,
    player_action_reload_expectation: M3PlayerActionReloadExpectation,
    player_inventory_callback_reload: bool,
    durable_player_action_probe: bool,
    rust_player_action_mutation_probe: bool,
    player_fabric_mod_mutation_probe: bool,
) -> bool {
    let saved_inventory_callback_reload = player_inventory_callback_reload
        && player_inventory_callback_probe
        && player_action_reload_expectation == M3PlayerActionReloadExpectation::Air;
    let saved_java_owned_state_reload = !player_inventory_callback_reload
        && !player_inventory_callback_probe
        && (player_persistence_verify_empty
            || player_persistence_verify_stone
            || matches!(
                player_action_reload_expectation,
                M3PlayerActionReloadExpectation::AirReadbackOnly
                    | M3PlayerActionReloadExpectation::GlassReadbackOnly
            ))
        && (!player_persistence_verify_stone
            || matches!(
                player_action_reload_expectation,
                M3PlayerActionReloadExpectation::Air
                    | M3PlayerActionReloadExpectation::AirReadbackOnly
            ))
        && (player_action_reload_expectation != M3PlayerActionReloadExpectation::AirReadbackOnly
            || !player_persistence_verify_empty)
        && matches!(
            player_action_reload_expectation,
            M3PlayerActionReloadExpectation::Air
                | M3PlayerActionReloadExpectation::AirReadbackOnly
                | M3PlayerActionReloadExpectation::Glass
                | M3PlayerActionReloadExpectation::GlassReadbackOnly
                | M3PlayerActionReloadExpectation::Gold
                | M3PlayerActionReloadExpectation::GoldReadbackOnly
                | M3PlayerActionReloadExpectation::Stone
        );

    player_session_runtime_probe
        && player_action_reload_position.is_some()
        && (saved_inventory_callback_reload || saved_java_owned_state_reload)
        && !player_action_transaction_probe
        && !durable_player_action_probe
        && !rust_player_action_mutation_probe
        && !player_fabric_mod_mutation_probe
}

#[cfg(test)]
mod m3_durable_startup_recovery_profile_tests {
    use super::{
        m3_durable_startup_recovery_profile_is_isolated, M3PlayerActionReloadExpectation as Reload,
    };

    fn is_isolated(
        callback_probe: bool,
        inventory_readback: bool,
        expectation: Reload,
        action_transaction: bool,
        durable_action: bool,
    ) -> bool {
        m3_durable_startup_recovery_profile_is_isolated(
            true,
            action_transaction,
            callback_probe,
            inventory_readback,
            false,
            Some((1, 80, -2)),
            expectation,
            callback_probe,
            durable_action,
            false,
            false,
        )
    }

    #[test]
    fn durable_recovery_allows_only_isolated_callback_or_java_owned_state_readbacks() {
        assert!(is_isolated(true, false, Reload::Air, false, false));
        assert!(is_isolated(false, true, Reload::Air, false, false));
        assert!(is_isolated(false, true, Reload::Gold, false, false));
        assert!(is_isolated(false, true, Reload::Glass, false, false));
        assert!(!is_isolated(false, false, Reload::Gold, false, false));
        assert!(!is_isolated(false, false, Reload::Glass, false, false));
        assert!(!is_isolated(false, false, Reload::Air, false, false));
        assert!(is_isolated(
            false,
            false,
            Reload::AirReadbackOnly,
            false,
            false
        ));
        assert!(is_isolated(
            false,
            false,
            Reload::GlassReadbackOnly,
            false,
            false
        ));
        assert!(!is_isolated(true, true, Reload::Gold, false, false));
        assert!(!is_isolated(false, true, Reload::Gold, true, false));
        assert!(!is_isolated(false, true, Reload::Gold, false, true));
        assert!(m3_durable_startup_recovery_profile_is_isolated(
            true,
            false,
            false,
            false,
            true,
            Some((1, 80, -2)),
            Reload::Air,
            false,
            false,
            false,
            false,
        ));
        assert!(m3_durable_startup_recovery_profile_is_isolated(
            true,
            false,
            false,
            false,
            true,
            Some((1, 80, -2)),
            Reload::AirReadbackOnly,
            false,
            false,
            false,
            false,
        ));
        assert!(!m3_durable_startup_recovery_profile_is_isolated(
            true,
            false,
            false,
            true,
            false,
            Some((1, 80, -2)),
            Reload::AirReadbackOnly,
            false,
            false,
            false,
            false,
        ));
        assert!(!m3_durable_startup_recovery_profile_is_isolated(
            true,
            false,
            true,
            false,
            true,
            Some((1, 80, -2)),
            Reload::Air,
            false,
            false,
            false,
            false,
        ));
        assert!(!m3_durable_startup_recovery_profile_is_isolated(
            true,
            false,
            false,
            false,
            true,
            Some((1, 80, -2)),
            Reload::Gold,
            false,
            false,
            false,
            false,
        ));
    }
}

#[cfg(test)]
mod m3_player_action_reload_expectation_tests {
    use super::M3PlayerActionReloadExpectation;

    #[test]
    fn saved_block_expectations_select_the_exact_persistence_readback_mode() {
        assert_eq!(
            "reload-air",
            M3PlayerActionReloadExpectation::Air.persistence_mode()
        );
        assert_eq!(
            "reload-air-readback",
            M3PlayerActionReloadExpectation::AirReadbackOnly.persistence_mode()
        );
        assert_eq!(
            "reload-glass",
            M3PlayerActionReloadExpectation::Glass.persistence_mode()
        );
        assert_eq!(
            "reload-glass-readback",
            M3PlayerActionReloadExpectation::GlassReadbackOnly.persistence_mode()
        );
        assert_eq!(
            "reload-gold",
            M3PlayerActionReloadExpectation::Gold.persistence_mode()
        );
        assert_eq!(
            "reload-gold-readback",
            M3PlayerActionReloadExpectation::GoldReadbackOnly.persistence_mode()
        );
        assert_eq!(
            "reload-stone",
            M3PlayerActionReloadExpectation::Stone.persistence_mode()
        );
    }

    #[test]
    fn air_readback_can_pair_with_a_restored_stone_inventory() {
        assert!(M3PlayerActionReloadExpectation::AirReadbackOnly.expects_air_state());
        assert!(!M3PlayerActionReloadExpectation::AirReadbackOnly
            .requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::Air.expects_air_state());
        assert!(!M3PlayerActionReloadExpectation::Air.requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::Glass.requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::GlassReadbackOnly
            .requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::Gold.requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::GoldReadbackOnly
            .requires_empty_inventory_verification());
        assert!(M3PlayerActionReloadExpectation::Stone.requires_empty_inventory_verification());
    }
}

/// Mutually constrained probes selected for an embedded Fabric fixture launch.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct EmbeddedFabricProbes {
    pub tick_dispatch: bool,
    pub phase5: bool,
    pub phase6: bool,
    pub phase7: bool,
    pub phase10: bool,
    pub phase8_world_state: bool,
    pub phase8_runtime_requirement: bool,
    pub phase8_promotion: bool,
    pub m3_tick_gate: bool,
    pub m3_startup_authority: bool,
    pub m3_java_world_authority: bool,
    pub m3_rust_world_time: bool,
    /// Explicit capability used only by the persistent `--m3-hybrid-server` entry.
    pub m3_persistent_server_rust_world_time: bool,
    /// Records an explicit persistent-profile request even when its static artifact pin fails.
    pub m3_persistent_server_rust_world_time_requested: bool,
    pub m3_rust_world_time_state_divergence: bool,
    pub m3_rust_world_time_finish_failure: bool,
    pub m3_player_session_runtime: bool,
    pub m3_player_action_transaction_probe: bool,
    pub m3_player_inventory_callback_probe: bool,
    pub m3_player_inventory_callback_off_thread_fault: bool,
    pub m3_player_inventory_callback_post_ack_replay_fault: bool,
    pub m3_player_inventory_callback_reload: bool,
    pub m3_player_persistence_verify_empty: bool,
    pub m3_player_persistence_verify_stone: bool,
    pub m3_player_action_target_prepare: bool,
    pub m3_player_action_reload_expectation: M3PlayerActionReloadExpectation,
    pub m3_player_action_reload_position: Option<(i32, i32, i32)>,
    pub m3_player_action_durable_commit: bool,
    pub m3_player_action_durable_commit_recovery: bool,
    pub m3_player_action_repeat: bool,
    pub m3_player_action_repeat_known_fabric_after: bool,
    pub m3_recover_missing_checkpoint_as_java: bool,
    pub m3_region_write_delay_probe: bool,
    pub m3_rust_player_action_mutation: bool,
    pub m3_player_fabric_mod_mutation: bool,
}

#[derive(Debug)]
struct M3PlayerSessionAuthorizationConfig {
    expected_bind_address: String,
    expected_port: u16,
    expected_online_mode: bool,
    server_properties_sha256: String,
    server_properties_snapshot: Vec<u8>,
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
            _embedded_launch_lifetime: None,
        })
    }

    #[cfg(test)]
    pub(crate) fn start_m3_session_bridge_for_test(bridge_jar: &Path) -> Result<Self, String> {
        if !bridge_jar.is_file() {
            return Err(format!(
                "M3 bridge test jar does not exist or is not a file: {}",
                bridge_jar.display()
            ));
        }
        let bridge_jar = bridge_jar
            .canonicalize()
            .map_err(|error| format!("cannot resolve M3 bridge test jar path: {error}"))?;
        let classpath = std::env::join_paths([bridge_jar.as_os_str()])
            .map_err(|error| {
                format!("M3 bridge test jar cannot be used as a JVM classpath: {error}")
            })?
            .into_string()
            .map_err(|_| "M3 bridge test jar path is not valid UTF-8".to_string())?;
        let java_vm = create_java_vm(classpath, Vec::new(), false)?;
        let bridge_class = java_vm
            .attach_current_thread(
                |environment| -> jni::errors::Result<Global<JClass<'static>>> {
                    let bridge = environment
                        .find_class(jni_str!("dev/rsfabric/bridge/Phase4NativeEventBridge"))?;
                    let system = environment.find_class(jni_str!("java/lang/System"))?;
                    let key = environment.new_string("rsfabric.m3.tickGate")?;
                    let value = environment.new_string("true")?;
                    environment.call_static_method(
                        system,
                        jni_str!("setProperty"),
                        jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                        &[JValue::Object(&key), JValue::Object(&value)],
                    )?;
                    environment.new_global_ref(&bridge)
                },
            )
            .map_err(|error| {
                format!("cannot load the M3 Java session bridge test class: {error}")
            })?;

        Ok(Self {
            java_vm,
            phase4_callbacks: None,
            bridge_class: Some(bridge_class),
            embedded_fabric: false,
            jni_owner_thread: thread::current().id(),
            _embedded_launch_lifetime: None,
        })
    }

    #[cfg(test)]
    pub(crate) fn test_begin_m3_player_action_durability_gate(
        &self,
        generation: u64,
        tick_sequence: u64,
    ) -> Result<bool, String> {
        self.require_jni_owner_thread("begin the M3 Java world-output gate in the bridge test")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("beginM3PlayerActionDurabilityGate"),
                        jni_sig!("(JJ)Z"),
                        &[
                            JValue::Long(generation as jlong),
                            JValue::Long(tick_sequence as jlong),
                        ],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot begin the M3 Java world-output gate: {error}"))
    }

    #[cfg(test)]
    pub(crate) fn test_publish_m3_player_packet(
        &self,
        generation: u64,
        frame: &[u8],
    ) -> Result<bool, String> {
        self.require_jni_owner_thread("publish an M3 Java player packet in the bridge test")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                let frame = environment.byte_array_from_slice(frame)?;
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("publishM3PlayerPacket"),
                        jni_sig!("(J[B)Z"),
                        &[JValue::Long(generation as jlong), JValue::Object(&frame)],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot publish an M3 Java player packet: {error}"))
    }

    #[cfg(test)]
    pub(crate) fn test_finish_m3_player_session_after_server_stop(
        &self,
        generation: u64,
        player_count: i32,
    ) -> Result<bool, String> {
        self.require_jni_owner_thread("finish an M3 Java player session after server stop")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("finishM3PlayerSessionCloseAfterServerStop"),
                        jni_sig!("(JI)Z"),
                        &[JValue::Long(generation as jlong), JValue::Int(player_count)],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot finish the M3 Java terminal close: {error}"))
    }

    #[cfg(test)]
    pub(crate) fn test_release_m3_player_action_durability_gate(
        &self,
        generation: u64,
        tick_sequence: u64,
    ) -> Result<bool, String> {
        self.require_jni_owner_thread("release the M3 Java world-output gate in the bridge test")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("releaseM3PlayerActionDurabilityGate"),
                        jni_sig!("(JJ)Z"),
                        &[
                            JValue::Long(generation as jlong),
                            JValue::Long(tick_sequence as jlong),
                        ],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot release the M3 Java world-output gate: {error}"))
    }

    #[cfg(test)]
    pub(crate) fn test_m3_player_session_generation(&self) -> Result<u64, String> {
        self.require_jni_owner_thread("inspect M3 Java player-session generations")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<u64> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("m3PlayerSessionGeneration"),
                        jni_sig!("()J"),
                        &[],
                    )?
                    .j()
                    .map(|generation| generation as u64)
            })
            .map_err(|error| format!("cannot inspect the active M3 Java player session: {error}"))
    }

    pub fn start_embedded_fabric(
        config_path: &Path,
        game_directory: Option<&Path>,
        probes: EmbeddedFabricProbes,
    ) -> Result<Self, String> {
        let config_bytes = std::fs::read(config_path)
            .map_err(|error| format!("cannot read embedded Fabric launch config: {error}"))?;
        Self::start_embedded_fabric_config(&config_bytes, game_directory, probes)
    }

    #[cfg(feature = "jvm-callback")]
    pub fn start_m3_player_session_installed_fabric(
        server_directory: &Path,
        java_online_mode: bool,
        player_action_transaction_probe: bool,
        player_inventory_callback_probe: bool,
        player_inventory_callback_off_thread_fault: bool,
        player_inventory_callback_post_ack_replay_fault: bool,
        player_persistence_verify_empty: bool,
        player_persistence_verify_stone: bool,
        player_action_target_prepare: bool,
        player_action_reload_position: Option<(i32, i32, i32)>,
        player_action_reload_expectation: M3PlayerActionReloadExpectation,
        player_inventory_callback_reload: bool,
        durable_player_action: bool,
        persistent_server_rust_world_time: bool,
        player_fabric_mod_mutation_probe: bool,
        player_block_placement_probe: bool,
        player_action_seed_position: Option<(i32, i32, i32)>,
        player_fabric_callback_after_write_crash: bool,
        playerdata_after_force_before_region_crash: bool,
        playerdata_after_vanilla_backup_crash: bool,
        durable_startup_recovery: bool,
        player_action_repeat: bool,
        player_action_repeat_known_fabric_after: bool,
        recover_missing_checkpoint_as_java: bool,
    ) -> Result<Self, String> {
        let persistent_server_rust_world_time_requested = persistent_server_rust_world_time;
        let persistent_server_rust_player_action =
            player_action_transaction_probe && durable_player_action;
        if persistent_server_rust_world_time
            && (!java_online_mode
                || (player_action_transaction_probe != persistent_server_rust_player_action)
                || (durable_player_action != persistent_server_rust_player_action)
                || player_inventory_callback_probe
                || player_inventory_callback_off_thread_fault
                || player_inventory_callback_post_ack_replay_fault
                || player_persistence_verify_empty
                || player_persistence_verify_stone
                || player_action_target_prepare
                || player_action_reload_position.is_some()
                || player_inventory_callback_reload
                || (player_fabric_mod_mutation_probe && !player_action_repeat_known_fabric_after)
                || player_block_placement_probe
                || player_action_seed_position.is_some()
                || player_fabric_callback_after_write_crash
                || playerdata_after_force_before_region_crash
                || playerdata_after_vanilla_backup_crash
                || durable_startup_recovery)
        {
            return Err(
                "persistent Rust world-time authority requires either the isolated time-only profile or the exact durable player-action profile"
                    .into(),
            );
        }
        if durable_player_action && !player_action_transaction_probe {
            return Err(
                "M3 installed durable action profile requires a player-action transaction".into(),
            );
        }
        if player_block_placement_probe
            && (!player_action_transaction_probe
                || !durable_player_action
                || player_inventory_callback_probe
                || player_fabric_mod_mutation_probe
                || player_action_seed_position.is_none())
        {
            return Err(
                "M3 player block placement requires an isolated durable Rust player-action transaction".into(),
            );
        }
        if !player_block_placement_probe && player_action_seed_position.is_some() {
            return Err(
                "M3 player-action seed position is reserved for the placement profile".into(),
            );
        }
        let region_write_delay_options = m3_region_write_delay_probe_jvm_options(
            !java_online_mode
                && durable_player_action
                && player_action_transaction_probe
                && player_inventory_callback_probe
                && !player_inventory_callback_reload
                && !durable_startup_recovery,
            std::env::var("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT")
                .ok()
                .as_deref(),
            std::env::var("RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS")
                .ok()
                .as_deref(),
            std::env::var("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE")
                .ok()
                .as_deref(),
            std::env::var("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE")
                .ok()
                .as_deref(),
        )?;
        let m3_region_write_delay_probe = !region_write_delay_options.is_empty();
        if player_action_transaction_probe && player_action_reload_position.is_some() {
            return Err(
                "M3 player-action transaction and saved-world reload profiles must run separately"
                    .into(),
            );
        }
        if player_inventory_callback_probe
            && !player_action_transaction_probe
            && !player_inventory_callback_reload
        {
            return Err(
                "M3 inventory callback requires a Rust-authorized player-action transaction".into(),
            );
        }
        if player_inventory_callback_off_thread_fault
            && (!player_inventory_callback_probe || player_inventory_callback_reload)
        {
            return Err(
                "M3 off-thread inventory callback fault requires an initial inventory callback action"
                    .into(),
            );
        }
        if player_inventory_callback_post_ack_replay_fault
            && (!player_inventory_callback_off_thread_fault
                || !player_action_transaction_probe
                || !player_inventory_callback_probe)
        {
            return Err(
                "M3 post-ACK replay fault requires an initial off-thread inventory callback action"
                    .into(),
            );
        }
        if player_inventory_callback_reload && player_action_reload_position.is_none() {
            return Err("M3 inventory callback reload requires the saved world position".into());
        }
        if player_inventory_callback_reload && player_action_transaction_probe {
            return Err("M3 inventory callback reload cannot issue a new action permit".into());
        }
        if durable_startup_recovery
            && !m3_durable_startup_recovery_profile_is_isolated(
                true,
                player_action_transaction_probe,
                player_inventory_callback_probe,
                player_persistence_verify_empty,
                player_persistence_verify_stone,
                player_action_reload_position,
                player_action_reload_expectation,
                player_inventory_callback_reload,
                durable_player_action,
                durable_player_action,
                player_fabric_mod_mutation_probe,
            )
        {
            return Err(
                "M3 durable startup recovery requires an isolated saved-state reload".into(),
            );
        }
        if player_persistence_verify_empty
            && (player_action_transaction_probe || player_inventory_callback_reload)
        {
            return Err("M3 empty player inventory readback cannot run during an action or populated inventory reload".into());
        }
        if player_persistence_verify_stone
            && (!durable_startup_recovery
                || player_action_transaction_probe
                || player_inventory_callback_probe
                || player_inventory_callback_reload
                || player_persistence_verify_empty
                || !player_action_reload_expectation.expects_air_state()
                || player_action_reload_position.is_none())
        {
            return Err("M3 Stone inventory readback requires an isolated Air recovery without another inventory probe".into());
        }
        if player_action_reload_expectation != M3PlayerActionReloadExpectation::Air
            && player_action_reload_position.is_none()
        {
            return Err("M3 saved block readback requires the saved world position".into());
        }
        if player_action_reload_expectation.requires_empty_inventory_verification()
            && !player_persistence_verify_empty
        {
            return Err(
                "M3 saved block readback requires empty player inventory verification".into(),
            );
        }
        if player_fabric_mod_mutation_probe
            && (!durable_player_action || !player_action_transaction_probe)
        {
            return Err(
                "M3 Fabric Mod block mutation requires a durable player-action transaction".into(),
            );
        }
        if player_fabric_callback_after_write_crash
            && (!durable_player_action
                || !player_action_transaction_probe
                || !player_fabric_mod_mutation_probe)
        {
            return Err(
                "M3 Fabric callback after-write crash requires the durable callback action profile"
                    .into(),
            );
        }
        if playerdata_after_force_before_region_crash
            && (!durable_player_action
                || !player_action_transaction_probe
                || !((player_inventory_callback_probe
                    && !player_block_placement_probe
                    && !player_fabric_mod_mutation_probe)
                    || (player_block_placement_probe
                        && !player_inventory_callback_probe
                        && player_action_seed_position.is_some())))
        {
            return Err(
                "M3 playerdata force-before-region crash requires a durable inventory callback or Vanilla placement action"
                    .into(),
            );
        }
        if playerdata_after_vanilla_backup_crash
            && (!durable_player_action
                || !player_action_transaction_probe
                || !player_inventory_callback_probe
                || player_fabric_mod_mutation_probe)
        {
            return Err(
                "M3 vanilla playerdata backup crash requires a durable inventory callback action"
                    .into(),
            );
        }
        if player_action_target_prepare
            && (!player_persistence_verify_empty
                || player_action_transaction_probe
                || player_inventory_callback_probe
                || player_inventory_callback_off_thread_fault
                || player_action_reload_position.is_some()
                || player_inventory_callback_reload
                || player_action_reload_expectation != M3PlayerActionReloadExpectation::Air)
        {
            return Err(
                "M3 Glass baseline preparation requires an isolated empty-inventory player session"
                    .into(),
            );
        }
        let action_dimension = std::env::var_os(M3_TEST_PLAYER_ACTION_DIMENSION_ENV)
            .map(|value| {
                value.into_string().map_err(|_| {
                    format!("{M3_TEST_PLAYER_ACTION_DIMENSION_ENV} must be valid UTF-8")
                })
            })
            .transpose()?;
        let mut launch = crate::execution_profile::inspect_m3_embedded_fabric_installation(
            server_directory,
            java_online_mode,
        )?;
        let persistent_server_rust_world_time = persistent_server_rust_world_time_requested
            && launch.rust_overworld_time_profile_admitted;
        if persistent_server_rust_world_time_requested {
            println!(
                "RS_FABRIC_M3_HYBRID_TIME_AUTHORITY rust_overworld_time={} modpack_fingerprint_sha256={} classpath_profile_sha256={} observer_agent_sha256={} world_authority_native_agent_sha256={} server_jar_sha256={}",
                if persistent_server_rust_world_time {
                    "runtime_pending"
                } else {
                    "java_fallback"
                },
                launch.modpack_fingerprint,
                launch.classpath_profile_sha256,
                launch.observer_agent_sha256,
                launch.world_authority_native_agent_sha256,
                launch.server_jar_sha256,
            );
        }
        let dimension_travel_options = m3_player_dimension_travel_jvm_options(
            std::env::var(M3_TEST_PLAYER_DIMENSION_TRAVEL_ENV)
                .ok()
                .as_deref(),
        )?;
        let durable_end_dimension_travel_profile = !dimension_travel_options.is_empty()
            && !java_online_mode
            && player_action_transaction_probe
            && durable_player_action
            && !player_inventory_callback_probe
            && !player_action_target_prepare
            && player_action_reload_position.is_none()
            && !player_inventory_callback_reload
            && !player_block_placement_probe
            && player_action_seed_position.is_none()
            && !player_fabric_mod_mutation_probe
            && !player_fabric_callback_after_write_crash
            && !playerdata_after_force_before_region_crash
            && !playerdata_after_vanilla_backup_crash
            && !durable_startup_recovery
            && action_dimension.as_deref() == Some("minecraft:the_end")
            && std::env::var(M3_PLAYER_ACTION_CROSS_TARGET_PROBE_ENV).as_deref() == Ok("1")
            && std::env::var(M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_ENV).is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK").is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN").is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE").is_err();
        let durable_end_dimension_fabric_callback_profile = !dimension_travel_options.is_empty()
            && !java_online_mode
            && player_action_transaction_probe
            && durable_player_action
            && !player_inventory_callback_probe
            && !player_action_target_prepare
            && player_action_reload_position.is_none()
            && !player_inventory_callback_reload
            && !player_block_placement_probe
            && player_action_seed_position.is_none()
            && player_fabric_mod_mutation_probe
            && !player_fabric_callback_after_write_crash
            && !playerdata_after_force_before_region_crash
            && !playerdata_after_vanilla_backup_crash
            && !durable_startup_recovery
            && action_dimension.as_deref() == Some("minecraft:the_end")
            && std::env::var(M3_PLAYER_ACTION_CROSS_TARGET_PROBE_ENV).is_err()
            && std::env::var(M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_ENV).is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK").is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN").is_err()
            && std::env::var("RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE").is_err();
        if !dimension_travel_options.is_empty()
            && !durable_end_dimension_travel_profile
            && !durable_end_dimension_fabric_callback_profile
            && (java_online_mode
                || player_action_transaction_probe
                || player_inventory_callback_probe
                || durable_player_action
                || player_action_target_prepare
                || durable_startup_recovery)
        {
            return Err(
                "M3 dimension travel probe requires an isolated offline transport-only session, exact durable End-action profile, or exact durable End Fabric-callback profile"
                    .into(),
            );
        }
        launch.jvm_args.extend(dimension_travel_options);
        if player_fabric_callback_after_write_crash {
            launch
                .jvm_args
                .push("-Drsfabric.m3.crashAfterFabricGoldCallbackWrite=true".into());
        }
        if player_block_placement_probe {
            launch
                .jvm_args
                .push("-Drsfabric.m3.playerPlacementProbe=true".into());
            let (x, y, z) = player_action_seed_position.expect("validated placement seed position");
            let position = format!("{x},{y},{z}");
            launch
                .jvm_args
                .extend(m3_player_action_persistence_jvm_options(
                    player_action_transaction_probe,
                    Some("seed"),
                    Some(&position),
                )?);
        }
        if playerdata_after_force_before_region_crash {
            launch
                .jvm_args
                .push("-Drsfabric.m3.crashAfterPlayerDataForceBeforeRegionForce=true".into());
        }
        if playerdata_after_vanilla_backup_crash {
            launch
                .jvm_args
                .push("-Drsfabric.m3.crashAfterVanillaPlayerDataBackup=true".into());
        }
        let launch_lifetime = launch.lifetime;
        let observer_reports = launch
            .jvm_args
            .iter()
            .filter_map(|argument| argument.strip_prefix("-Drsfabric.observer.output="))
            .collect::<Vec<_>>();
        let [observer_report] = observer_reports.as_slice() else {
            return Err(format!(
                "installed M3 launch requires exactly one reserved observer report path, found {}",
                observer_reports.len()
            ));
        };
        println!("RS_FABRIC_M3_OBSERVER_REPORT_RESERVED path={observer_report}");
        let temporary_directory = std::env::var_os("TMPDIR")
            .map(PathBuf::from)
            .unwrap_or_else(|| launch.game_directory.join(".rs-fabric-tmp"));
        ensure_persistent_temporary_directory(&temporary_directory)?;
        let game_directory = launch.game_directory;
        let expected_server_properties_sha256 = launch.expected_server_properties_sha256;
        let expected_server_bind_address = launch.expected_server_bind_address;
        let expected_server_port = launch.expected_server_port;
        let authorized_server_properties_input = launch.authorized_server_properties_input;
        let authorized_server_properties_snapshot_hex =
            encode_lowercase_hex_bytes(&authorized_server_properties_input);
        let config_bytes = serde_json::to_vec(&serde_json::json!({
            "launchKind": "fabric-installer",
            "mainClass": launch.main_class,
            "classpath": launch.classpath,
            "jvmArgs": launch.jvm_args,
            "programArgs": launch.program_args,
            "workingDirectory": game_directory.clone(),
            "m3ServerBindAddress": expected_server_bind_address,
            "m3ServerPort": expected_server_port,
            "m3JavaOnlineMode": launch.java_online_mode,
            "m3ServerPropertiesSha256": expected_server_properties_sha256,
            "m3ServerPropertiesSnapshotHex": authorized_server_properties_snapshot_hex,
        }))
        .map_err(|error| format!("cannot encode installed Fabric runtime profile: {error}"))?;
        let probes = EmbeddedFabricProbes {
            tick_dispatch: false,
            phase5: false,
            phase6: false,
            phase7: false,
            phase10: false,
            phase8_world_state: false,
            phase8_runtime_requirement: false,
            phase8_promotion: false,
            m3_tick_gate: true,
            m3_startup_authority: true,
            m3_java_world_authority: true,
            m3_rust_world_time: durable_player_action || persistent_server_rust_world_time,
            m3_persistent_server_rust_world_time: persistent_server_rust_world_time,
            m3_persistent_server_rust_world_time_requested:
                persistent_server_rust_world_time_requested,
            m3_rust_world_time_state_divergence: false,
            m3_rust_world_time_finish_failure: false,
            m3_player_session_runtime: true,
            m3_player_action_transaction_probe: player_action_transaction_probe,
            m3_player_inventory_callback_probe: player_inventory_callback_probe,
            m3_player_inventory_callback_off_thread_fault:
                player_inventory_callback_off_thread_fault,
            m3_player_inventory_callback_post_ack_replay_fault:
                player_inventory_callback_post_ack_replay_fault,
            m3_player_inventory_callback_reload: player_inventory_callback_reload,
            m3_player_persistence_verify_empty: player_persistence_verify_empty,
            m3_player_persistence_verify_stone: player_persistence_verify_stone,
            m3_player_action_target_prepare: player_action_target_prepare,
            m3_player_action_reload_expectation: player_action_reload_expectation,
            m3_player_action_reload_position: player_action_reload_position,
            m3_player_action_durable_commit: durable_player_action,
            m3_player_action_durable_commit_recovery: durable_startup_recovery,
            m3_player_action_repeat: player_action_repeat,
            m3_player_action_repeat_known_fabric_after: player_action_repeat_known_fabric_after,
            m3_recover_missing_checkpoint_as_java: recover_missing_checkpoint_as_java,
            m3_region_write_delay_probe,
            m3_rust_player_action_mutation: durable_player_action,
            m3_player_fabric_mod_mutation: player_fabric_mod_mutation_probe,
        };
        let mut runtime =
            Self::start_embedded_fabric_config(&config_bytes, Some(&game_directory), probes)?;
        runtime._embedded_launch_lifetime = Some(launch_lifetime);
        Ok(runtime)
    }

    fn start_embedded_fabric_config(
        config_bytes: &[u8],
        game_directory: Option<&Path>,
        probes: EmbeddedFabricProbes,
    ) -> Result<Self, String> {
        let EmbeddedFabricProbes {
            tick_dispatch: tick_probe,
            phase5: phase5_probe,
            phase6: phase6_probe,
            phase7: phase7_probe,
            phase10: phase10_probe,
            phase8_world_state: phase8_world_state_probe,
            phase8_runtime_requirement: phase8_runtime_requirement_probe,
            phase8_promotion: phase8_promotion_probe,
            m3_tick_gate: m3_tick_gate_probe,
            m3_startup_authority: m3_startup_authority_probe,
            m3_java_world_authority: m3_java_world_authority_probe,
            m3_rust_world_time: m3_rust_world_time_probe,
            m3_persistent_server_rust_world_time,
            m3_persistent_server_rust_world_time_requested,
            m3_rust_world_time_state_divergence: m3_rust_world_time_state_divergence_probe,
            m3_rust_world_time_finish_failure: m3_rust_world_time_finish_failure_probe,
            m3_player_session_runtime: m3_player_session_runtime_probe,
            m3_player_action_transaction_probe,
            m3_player_inventory_callback_probe,
            m3_player_inventory_callback_off_thread_fault,
            m3_player_inventory_callback_post_ack_replay_fault,
            m3_player_inventory_callback_reload,
            m3_player_persistence_verify_empty,
            m3_player_persistence_verify_stone,
            m3_player_action_target_prepare,
            m3_player_action_reload_expectation,
            m3_player_action_reload_position,
            m3_player_action_durable_commit: m3_player_action_durable_commit_requested,
            m3_player_action_durable_commit_recovery:
                m3_player_action_durable_commit_recovery_requested,
            m3_player_action_repeat,
            m3_player_action_repeat_known_fabric_after,
            m3_recover_missing_checkpoint_as_java,
            m3_region_write_delay_probe,
            m3_rust_player_action_mutation: m3_rust_player_action_mutation_requested,
            m3_player_fabric_mod_mutation: m3_player_fabric_mod_mutation_requested,
        } = probes;
        let m3_player_action_durable_commit_probe = m3_player_action_durable_commit_requested
            || std::env::var("RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT").as_deref() == Ok("1");
        let durable_startup_recovery = m3_player_action_durable_commit_recovery_requested;
        let m3_rust_world_time_probe = m3_rust_world_time_probe || durable_startup_recovery;
        let m3_rust_player_action_mutation_probe = m3_rust_player_action_mutation_requested
            || std::env::var("RS_FABRIC_M3_PLAYER_ACTION_RUST_MUTATION").as_deref() == Ok("1");
        let m3_player_fabric_mod_mutation_probe = m3_player_fabric_mod_mutation_requested
            || std::env::var("RS_FABRIC_M3_PLAYER_FABRIC_MOD_MUTATION").as_deref() == Ok("1");
        let m3_persistent_server_rust_player_action_requested =
            m3_persistent_server_rust_world_time_requested
                && m3_player_action_transaction_probe
                && m3_player_action_durable_commit_requested
                && m3_rust_player_action_mutation_requested;
        if m3_persistent_server_rust_player_action_requested
            && !m3_persistent_server_rust_world_time
        {
            return Err(
                "persistent Rust player action requires the exact admitted persistent world-time profile"
                    .into(),
            );
        }
        let m3_persistent_server_rust_player_action =
            m3_persistent_server_rust_player_action_requested
                && m3_persistent_server_rust_world_time;
        if m3_recover_missing_checkpoint_as_java
            && (!m3_player_action_repeat || !m3_persistent_server_rust_player_action)
        {
            return Err(
                "M3 missing-checkpoint recovery requires the exact persistent repeat action profile"
                    .into(),
            );
        }
        if m3_player_action_repeat && !m3_persistent_server_rust_player_action {
            return Err(
                "M3 repeated player-action policy requires the exact persistent durable Rust player-action profile"
                    .into(),
            );
        }
        if !m3_repeat_known_fabric_after_allowed(
            m3_player_action_repeat,
            m3_player_action_repeat_known_fabric_after,
            m3_persistent_server_rust_player_action,
            m3_player_fabric_mod_mutation_requested,
        ) {
            return Err(
                "M3 known Fabric AFTER repeat policy requires repeat, the exact persistent durable Rust player-action profile, and an explicit callback probe"
                    .into(),
            );
        }
        if durable_startup_recovery
            && !m3_durable_startup_recovery_profile_is_isolated(
                m3_player_session_runtime_probe,
                m3_player_action_transaction_probe,
                m3_player_inventory_callback_probe,
                m3_player_persistence_verify_empty,
                m3_player_persistence_verify_stone,
                m3_player_action_reload_position,
                m3_player_action_reload_expectation,
                m3_player_inventory_callback_reload,
                m3_player_action_durable_commit_probe,
                m3_rust_player_action_mutation_probe,
                m3_player_fabric_mod_mutation_probe,
            )
        {
            return Err(
                "M3 durable startup recovery requires an isolated saved-state reload".into(),
            );
        }
        let m3_player_action_durable_commit_capability =
            m3_player_action_durable_commit_capability_enabled(
                m3_player_action_durable_commit_probe,
                durable_startup_recovery
                    || std::env::var(M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY_ENV).as_deref()
                        == Ok("1"),
            );
        if m3_player_action_durable_commit_capability {
            println!(
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY java_policy_enabled={} recovery_only={}",
                m3_player_action_durable_commit_probe,
                durable_startup_recovery
            );
        }
        if m3_region_write_delay_probe
            && (!m3_player_session_runtime_probe
                || !m3_player_action_transaction_probe
                || !m3_player_inventory_callback_probe
                || !m3_player_action_durable_commit_probe
                || m3_player_inventory_callback_reload
                || durable_startup_recovery)
        {
            return Err(
                "M3 region-write delay probe is isolated to one initial durable inventory callback action"
                    .into(),
            );
        }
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
        if phase8_promotion_probe
            && (!tick_probe || !phase8_world_state_probe || !phase8_runtime_requirement_probe)
        {
            return Err(
                "Phase 8 promotion requires guarded tick dispatch, world state, and runtime requirement probes".into(),
            );
        }
        if m3_tick_gate_probe
            && (tick_probe
                || phase5_probe
                || phase6_probe
                || phase7_probe
                || phase10_probe
                || phase8_world_state_probe
                || phase8_runtime_requirement_probe
                || phase8_promotion_probe)
        {
            return Err("M3 tick-gate probe is isolated from every Phase 4–10 event probe".into());
        }
        if m3_java_world_authority_probe && !m3_tick_gate_probe {
            return Err("M3 Java world authority requires the M3 tick gate".into());
        }
        if m3_persistent_server_rust_world_time
            && (!m3_rust_world_time_probe
                || !m3_player_session_runtime_probe
                || !m3_tick_gate_probe
                || !m3_startup_authority_probe
                || !m3_java_world_authority_probe
                || m3_rust_world_time_state_divergence_probe
                || m3_rust_world_time_finish_failure_probe
                || (m3_player_action_transaction_probe != m3_persistent_server_rust_player_action)
                || m3_player_inventory_callback_probe
                || m3_player_inventory_callback_off_thread_fault
                || m3_player_inventory_callback_post_ack_replay_fault
                || m3_player_inventory_callback_reload
                || m3_player_persistence_verify_empty
                || m3_player_persistence_verify_stone
                || m3_player_action_target_prepare
                || m3_player_action_reload_position.is_some()
                || (m3_player_action_durable_commit_probe
                    != m3_persistent_server_rust_player_action)
                || durable_startup_recovery
                || (m3_rust_player_action_mutation_probe
                    != m3_persistent_server_rust_player_action)
                || (m3_player_fabric_mod_mutation_probe
                    && !m3_player_action_repeat_known_fabric_after)
                || (m3_player_action_durable_commit_capability
                    != m3_persistent_server_rust_player_action))
        {
            return Err(
                "persistent Rust world-time authority requires its isolated persistent server profile".into(),
            );
        }
        let m3_player_session_rust_world_time_is_authorized =
            m3_player_session_rust_world_time_allowed(
                m3_player_session_runtime_probe,
                m3_rust_world_time_probe,
                m3_player_action_transaction_probe,
                m3_player_action_durable_commit_capability,
                m3_player_action_durable_commit_probe,
                m3_rust_player_action_mutation_probe,
                durable_startup_recovery,
                m3_persistent_server_rust_world_time,
                m3_persistent_server_rust_player_action,
            );
        if m3_player_session_runtime_probe
            && (!m3_tick_gate_probe
                || !m3_java_world_authority_probe
                || !m3_player_session_rust_world_time_is_authorized
                || tick_probe
                || phase5_probe
                || phase6_probe
                || phase7_probe
                || phase10_probe
                || phase8_world_state_probe
                || phase8_runtime_requirement_probe
                || phase8_promotion_probe)
        {
            return Err(
                "installed M3 player transport requires the isolated Java-world M3 tick profile"
                    .into(),
            );
        }
        if (m3_tick_gate_probe || m3_player_session_runtime_probe) && !m3_startup_authority_probe {
            return Err("M3 runtime profiles require pre-world-load authority validation".into());
        }
        if m3_player_action_transaction_probe && !m3_player_session_runtime_probe {
            return Err(
                "M3 player-action transaction probe requires the isolated installed-player-session runtime"
                    .into(),
            );
        }
        if m3_player_inventory_callback_probe
            && !m3_player_action_transaction_probe
            && !m3_player_inventory_callback_reload
        {
            return Err(
                "M3 inventory callback requires a Rust-authorized player-action transaction".into(),
            );
        }
        if m3_player_inventory_callback_off_thread_fault
            && (!m3_player_inventory_callback_probe
                || !m3_player_action_transaction_probe
                || m3_player_inventory_callback_reload)
        {
            return Err(
                "M3 off-thread inventory callback fault requires an initial inventory callback action"
                    .into(),
            );
        }
        if m3_player_inventory_callback_reload
            && (!m3_player_session_runtime_probe
                || m3_player_action_transaction_probe
                || m3_player_action_reload_position.is_none()
                || !m3_player_inventory_callback_probe)
        {
            return Err(
                "M3 inventory callback reload requires the isolated action-reload profile".into(),
            );
        }
        if m3_player_persistence_verify_empty
            && (!m3_player_session_runtime_probe
                || m3_player_action_transaction_probe
                || m3_player_inventory_callback_reload)
        {
            return Err(
                "M3 empty player inventory readback requires an isolated non-action player session"
                    .into(),
            );
        }
        if m3_player_persistence_verify_stone
            && (!durable_startup_recovery
                || !m3_player_session_runtime_probe
                || m3_player_action_transaction_probe
                || m3_player_inventory_callback_probe
                || m3_player_inventory_callback_reload
                || m3_player_persistence_verify_empty
                || m3_player_action_reload_position.is_none()
                || !m3_player_action_reload_expectation.expects_air_state())
        {
            return Err(
                "M3 Stone inventory readback requires an isolated Air recovery player session"
                    .into(),
            );
        }
        if m3_player_action_reload_expectation.requires_empty_inventory_verification()
            && (!m3_player_session_runtime_probe
                || m3_player_action_transaction_probe
                || m3_player_action_reload_position.is_none()
                || !m3_player_persistence_verify_empty)
        {
            return Err("M3 saved block readback requires its isolated reload profile and empty player verification".into());
        }
        if m3_player_action_reload_position.is_some() && !m3_player_session_runtime_probe {
            return Err(
                "M3 saved-action reload requires the installed-player-session runtime".into(),
            );
        }
        if m3_player_action_target_prepare
            && (!m3_player_session_runtime_probe
                || m3_player_action_transaction_probe
                || !m3_player_persistence_verify_empty
                || m3_player_action_reload_position.is_some()
                || m3_player_inventory_callback_probe
                || m3_player_inventory_callback_off_thread_fault
                || m3_player_inventory_callback_reload
                || m3_player_action_reload_expectation != M3PlayerActionReloadExpectation::Air)
        {
            return Err(
                "M3 Glass baseline preparation requires an isolated empty-inventory player session"
                    .into(),
            );
        }
        if m3_rust_world_time_probe && (!m3_tick_gate_probe || !m3_java_world_authority_probe) {
            return Err("Rust-owned M3 world time requires the Java-world M3 tick gate".into());
        }
        if m3_player_action_durable_commit_capability
            && (!m3_rust_world_time_probe || !m3_java_world_authority_probe)
        {
            return Err(
                "M3 player-action durable-commit capability requires Rust world time and Java tick dispatch authority"
                    .into(),
            );
        }
        if m3_rust_player_action_mutation_probe && !m3_player_action_durable_commit_probe {
            return Err(
                "M3 Rust player-action mutation requires the durable world-commit probe".into(),
            );
        }
        if m3_rust_world_time_finish_failure_probe && !m3_rust_world_time_probe {
            return Err("M3 world-time finish-failure probe requires Rust-owned world time".into());
        }
        if m3_rust_world_time_state_divergence_probe
            && (!m3_rust_world_time_finish_failure_probe || !m3_rust_world_time_probe)
        {
            return Err(
                "M3 world-time state divergence requires the isolated Rust-world-time failure probe"
                    .into(),
            );
        }
        #[cfg(target_os = "linux")]
        let promotion_worker = if phase8_promotion_probe {
            Some(PromotionWorkerConfig::from_environment()?)
        } else {
            None
        };
        #[cfg(not(target_os = "linux"))]
        if phase8_promotion_probe {
            return Err("Phase 8 Hybrid promotion requires Linux inherited world authority".into());
        }
        let config: serde_json::Value = serde_json::from_slice(config_bytes)
            .map_err(|error| format!("invalid embedded Fabric launch config: {error}"))?;
        #[cfg(target_os = "linux")]
        let m3_player_session_authorization =
            parse_m3_player_session_authorization(&config, m3_player_session_runtime_probe)?;
        #[cfg(not(target_os = "linux"))]
        let m3_player_session_authorization: Option<M3PlayerSessionAuthorizationConfig> = {
            if m3_player_session_runtime_probe
                || [
                    "m3ServerBindAddress",
                    "m3ServerPort",
                    "m3JavaOnlineMode",
                    "m3ServerPropertiesSha256",
                    "m3ServerPropertiesSnapshotHex",
                ]
                .iter()
                .any(|key| config.get(key).is_some())
            {
                return Err("installed M3 authorization currently requires Linux".into());
            }
            None
        };
        let main_class = config
            .get("mainClass")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| "embedded Fabric launch config has no mainClass".to_string())?;
        let launch_kind = config
            .get("launchKind")
            .and_then(serde_json::Value::as_str)
            .unwrap_or("loom-development");
        match launch_kind {
            "loom-development" if main_class != "net.fabricmc.devlaunchinjector.Main" => {
                return Err(format!(
                    "unexpected Fabric development launcher main class {main_class:?}"
                ));
            }
            "fabric-installer"
                if main_class != "net.fabricmc.loader.impl.launch.knot.KnotServer" =>
            {
                return Err(format!(
                    "unexpected installed Fabric launcher main class {main_class:?}"
                ));
            }
            "loom-development" | "fabric-installer" => {}
            other => {
                return Err(format!("unsupported embedded Fabric launch kind {other:?}"));
            }
        }
        let configured_classpath = config
            .get("classpath")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| "embedded Fabric launch config has no classpath".to_string())?
            .to_owned();
        #[cfg(target_os = "linux")]
        let classpath = promotion_worker
            .as_ref()
            .map(|worker| worker.classpath.clone())
            .unwrap_or(configured_classpath);
        #[cfg(not(target_os = "linux"))]
        let classpath = configured_classpath;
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
        if launch_kind == "loom-development" {
            validate_fabric_game_directory(&game_directory)?;
        } else if !game_directory.join("mods").is_dir()
            || !game_directory.join("server.properties").is_file()
        {
            return Err(format!(
                "installed Fabric runtime profile requires mods/ and server.properties in {}",
                game_directory.display()
            ));
        }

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
        let save_timing_probe_requested = std::env::var(M3_SAVE_TIMING_PROBE_ENV).ok();
        let save_timing_probe_runtime_allowed = m3_save_timing_probe_runtime_allowed(
            m3_player_session_runtime_probe,
            std::env::var("RS_FABRIC_PHASE4_MODE").ok().as_deref(),
            m3_tick_gate_probe,
            m3_java_world_authority_probe,
            m3_rust_world_time_probe,
            std::env::var(M3_PLAYER_ACTION_PROBE_ENV).as_deref() == Ok("1"),
            std::env::var("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_PROBE").as_deref() == Ok("1"),
            m3_player_action_durable_commit_probe,
        );
        jvm_options.extend(m3_save_timing_probe_jvm_options(
            save_timing_probe_requested.as_deref(),
            save_timing_probe_runtime_allowed,
        )?);
        #[cfg(target_os = "linux")]
        if let Some(worker) = promotion_worker.as_ref() {
            let dli_config_path = format!("/proc/self/fd/{}", worker.dli_config_fd);
            let mut dli_config_matches = 0;
            let mut observer_agent_matches = 0;
            for option in &mut jvm_options {
                if option.starts_with("-Dfabric.dli.config=") {
                    *option = format!("-Dfabric.dli.config={dli_config_path}");
                    dli_config_matches += 1;
                } else if option.starts_with("-javaagent:") {
                    *option = format!("-javaagent:{}", worker.observer_agent.display());
                    observer_agent_matches += 1;
                }
            }
            if dli_config_matches != 1 {
                return Err(format!(
                    "Phase 8 worker requires exactly one attested Loom config option, found {dli_config_matches}"
                ));
            }
            if observer_agent_matches != 1 {
                return Err(format!(
                    "Phase 8 worker requires exactly one attested post-Mixin observer agent option, found {observer_agent_matches}"
                ));
            }
            let native_agent = worker.native_agent.to_str().ok_or_else(|| {
                "Phase 8 world authority agent path is not valid UTF-8".to_string()
            })?;
            jvm_options.insert(
                0,
                format!(
                    "-agentpath:{native_agent}={},{},{},{},{},{},snapshot_fd={}",
                    worker.authority_fd,
                    worker.readiness_fd,
                    worker.dli_config_fd,
                    worker.raw_properties_sha256,
                    worker.server_properties_fd,
                    worker.evidence_fd,
                    worker.snapshot_lock_fd,
                ),
            );
            jvm_options.extend([
                "-Drsfabric.readiness.protocol=authenticated-v2".into(),
                format!(
                    "-Drsfabric.serverPropertiesInputFd={}",
                    worker.server_properties_fd
                ),
                format!("-Drsfabric.worldAuthority.fd={}", worker.authority_fd),
                "-Drsfabric.phase8.promotionProbe=true".into(),
                "-Drsfabric.phase8.promotionWorker=true".into(),
                format!("-Drsfabric.phase8.promotionToken={}", worker.token),
                format!(
                    "-Drsfabric.phase8.promotionExpectedPlayerUuid={}",
                    worker.player_uuid
                ),
                format!(
                    "-Drsfabric.phase8.promotionExpectedDiamonds={}",
                    worker.expected_diamonds
                ),
                format!("-Drsfabric.phase8.promotionWorldId={}", worker.world_id),
                format!(
                    "-Drsfabric.phase8.promotionProfileSha256={}",
                    worker.profile_sha256
                ),
                format!(
                    "-Drsfabric.phase8.promotionLaunchIdentitySha256={}",
                    worker.launch_identity_sha256
                ),
            ]);
        }
        jvm_options.push(format!("-Duser.dir={}", game_directory.display()));
        if let Some(temp_directory) = std::env::var_os("TMPDIR") {
            jvm_options.push(format!(
                "-Djava.io.tmpdir={}",
                PathBuf::from(temp_directory).display()
            ));
        } else {
            let temp_directory = game_directory.join(".rs-fabric-tmp");
            ensure_persistent_temporary_directory(&temp_directory)?;
            jvm_options.push(format!("-Djava.io.tmpdir={}", temp_directory.display()));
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
        #[cfg(target_os = "linux")]
        if phase8_promotion_probe
            && std::env::var("RS_FABRIC_PHASE8_PROMOTION_FORCE_SAVE_FAILURE").as_deref() == Ok("1")
        {
            jvm_options.push("-Drsfabric.phase8.promotionForceSaveProofFailure=true".into());
        }
        if m3_startup_authority_probe {
            jvm_options.push("-Drsfabric.m3.startupAuthority=true".into());
        }
        if m3_region_write_delay_probe {
            jvm_options.push("-Drsfabric.m3.regionWriteFaultProbe=true".into());
        }
        if m3_tick_gate_probe {
            jvm_options.push("-Drsfabric.m3.tickGate=true".into());
            if m3_java_world_authority_probe {
                jvm_options.push("-Drsfabric.m3.javaWorldAuthority=true".into());
            }
            if m3_rust_world_time_probe
                && (!m3_persistent_server_rust_world_time_requested
                    || m3_persistent_server_rust_world_time)
            {
                jvm_options.push("-Drsfabric.m3.rustWorldTime=true".into());
            }
            if m3_persistent_server_rust_world_time {
                jvm_options
                    .push("-Drsfabric.m3.rustWorldTime.requireTransformEvidence=true".into());
            }
            if m3_player_action_durable_commit_probe {
                jvm_options.push("-Drsfabric.m3.playerActionDurableCommit=true".into());
            }
            if m3_player_action_repeat {
                jvm_options.push("-Drsfabric.m3.playerActionRepeat=true".into());
            }
            if m3_recover_missing_checkpoint_as_java {
                jvm_options.push("-Drsfabric.m3.recoverMissingCheckpointAsJava=true".into());
            }
            if m3_player_action_repeat_known_fabric_after {
                jvm_options.push("-Drsfabric.m3.playerActionRepeatKnownFabricAfter=true".into());
            }
            if let Some(recovery_property) = m3_player_action_durable_commit_recovery_jvm_option(
                m3_player_action_durable_commit_capability,
                m3_player_action_durable_commit_probe,
            ) {
                jvm_options.push(recovery_property.into());
            }
            if m3_rust_player_action_mutation_probe {
                jvm_options.push("-Drsfabric.m3.rustPlayerActionMutation=true".into());
            }
            jvm_options.extend(m3_world_time_test_injection_jvm_options(
                m3_rust_world_time_probe,
                std::env::var(M3_WORLD_TIME_FINISH_FAILURE_ENV)
                    .ok()
                    .as_deref(),
                std::env::var(M3_WORLD_TIME_FAILURE_EVENT_ENV)
                    .ok()
                    .as_deref(),
                std::env::var(M3_WORLD_TIME_STATE_DIVERGENCE_ENV)
                    .ok()
                    .as_deref(),
                std::env::var(M3_WORLD_TIME_DISCONNECT_SAVE_ENV)
                    .ok()
                    .as_deref(),
                std::env::var(M3_WORLD_TIME_FAILURE_RELOAD_VERIFY_ENV)
                    .ok()
                    .as_deref(),
            )?);
            jvm_options.extend(m3_world_time_callback_write_jvm_options(
                m3_rust_world_time_probe,
                std::env::var(M3_WORLD_TIME_CALLBACK_WRITE_ENV)
                    .ok()
                    .as_deref(),
            )?);
            jvm_options.extend(m3_world_time_unknown_callback_write_jvm_options(
                m3_rust_world_time_probe,
                std::env::var(M3_WORLD_TIME_UNKNOWN_CALLBACK_WRITE_ENV)
                    .ok()
                    .as_deref(),
            )?);
            if std::env::var("RS_FABRIC_M3_PLAYER_ACTION_PROBE").as_deref() == Ok("1") {
                jvm_options.push("-Drsfabric.m3.playerInteractionProbe=true".into());
                if std::env::var("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_PROBE").as_deref()
                    == Ok("1")
                {
                    jvm_options.push("-Drsfabric.m3.playerActionTransactionProbe=true".into());
                }
                if std::env::var("RS_FABRIC_M3_PLAYER_ACTION_PREEXISTING_GLASS").as_deref()
                    == Ok("1")
                {
                    jvm_options.push("-Drsfabric.m3.playerInteractionPreexistingGlass=true".into());
                }
            }
            if m3_player_fabric_mod_mutation_probe {
                jvm_options.push("-Drsfabric.m3.playerFabricModMutationProbe=true".into());
            }
            if m3_player_action_transaction_probe {
                jvm_options.push("-Drsfabric.m3.playerInteractionProbe=true".into());
                jvm_options.push("-Drsfabric.m3.playerActionTransactionProbe=true".into());
            }
            if m3_player_inventory_callback_probe {
                jvm_options.push("-Drsfabric.m3.playerInventoryCallbackProbe=true".into());
            }
            if m3_player_inventory_callback_off_thread_fault {
                jvm_options
                    .push("-Drsfabric.m3.injectPlayerInventoryCallbackOffThread=true".into());
            }
            if m3_player_inventory_callback_post_ack_replay_fault {
                jvm_options.push(
                "-Drsfabric.m3.injectPlayerInventoryCallbackAfterFenceAckBeforeReplayStart=true"
                    .into(),
            );
            }
            if m3_player_persistence_verify_empty {
                jvm_options.push("-Drsfabric.m3.playerPersistenceProbe=verify-empty".into());
            }
            if m3_player_persistence_verify_stone {
                jvm_options.push("-Drsfabric.m3.playerPersistenceProbe=verify-stone".into());
            }
            if m3_player_action_target_prepare {
                jvm_options.push("-Drsfabric.m3.playerActionPersistenceProbe=prepare".into());
            }
            if m3_player_inventory_callback_reload {
                jvm_options
                    .push("-Drsfabric.m3.playerPersistenceProbe=inventory-callback-reload".into());
            }
            if let Some((x, y, z)) = m3_player_action_reload_position {
                jvm_options.push(format!(
                    "-Drsfabric.m3.playerActionPersistenceProbe={}",
                    m3_player_action_reload_expectation.persistence_mode()
                ));
                jvm_options.push(format!(
                    "-Drsfabric.m3.playerActionPersistencePosition={x},{y},{z}"
                ));
            }
            let persistence_mode = std::env::var_os(M3_PLAYER_PERSISTENCE_MODE_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_PLAYER_PERSISTENCE_MODE_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
            let persistence_position = std::env::var_os(M3_PLAYER_PERSISTENCE_POSITION_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_PLAYER_PERSISTENCE_POSITION_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
            jvm_options.extend(m3_player_persistence_jvm_options(
                persistence_mode.as_deref(),
                persistence_position.as_deref(),
            )?);
            let action_persistence_mode = std::env::var_os(M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
            let action_persistence_position =
                std::env::var_os(M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV)
                    .map(|value| {
                        value.into_string().map_err(|_| {
                            format!(
                                "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} must be valid UTF-8"
                            )
                        })
                    })
                    .transpose()?;
            jvm_options.extend(m3_player_action_persistence_jvm_options(
                std::env::var(M3_PLAYER_ACTION_PROBE_ENV).as_deref() == Ok("1"),
                action_persistence_mode.as_deref(),
                action_persistence_position.as_deref(),
            )?);
            let action_dimension = std::env::var_os(M3_TEST_PLAYER_ACTION_DIMENSION_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_TEST_PLAYER_ACTION_DIMENSION_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
            jvm_options.extend(m3_player_action_dimension_jvm_options(
                action_dimension.as_deref(),
            )?);
            let action_prepare_position =
                std::env::var_os(M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV)
                    .map(|value| {
                        value.into_string().map_err(|_| {
                            format!(
                                "{M3_TEST_PLAYER_ACTION_PREPARE_POSITION_ENV} must be valid UTF-8"
                            )
                        })
                    })
                    .transpose()?;
            jvm_options.extend(m3_player_action_prepare_position_jvm_options(
                action_dimension.as_deref(),
                action_prepare_position.as_deref(),
            )?);
            let dimension_travel_sequence = std::env::var_os(M3_TEST_PLAYER_DIMENSION_TRAVEL_ENV)
                .map(|value| value.into_string())
                .transpose()
                .map_err(|_| {
                    format!("{M3_TEST_PLAYER_DIMENSION_TRAVEL_ENV} must be valid UTF-8")
                })?;
            let dimension_scoped_capture =
                std::env::var_os(M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE_ENV)
                    .map(|value| value.into_string())
                    .transpose()
                    .map_err(|_| {
                        format!(
                            "{M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE_ENV} must be valid UTF-8"
                        )
                    })?;
            let exact_end_dimension_travel_capture_profile = m3_player_session_runtime_probe
                && m3_player_action_transaction_probe
                && m3_player_action_durable_commit_probe
                && m3_player_fabric_mod_mutation_requested
                && !m3_player_inventory_callback_probe
                && !m3_player_inventory_callback_reload
                && !m3_player_action_target_prepare
                && m3_player_action_reload_position.is_none()
                && !durable_startup_recovery
                && action_dimension.as_deref() == Some("minecraft:the_end")
                && dimension_travel_sequence.as_deref() == Some("overworld-nether-end");
            jvm_options.extend(m3_dimension_scoped_recovery_capture_jvm_options(
                dimension_scoped_capture.as_deref(),
                exact_end_dimension_travel_capture_profile,
                action_dimension.as_deref(),
                dimension_travel_sequence.as_deref(),
                action_prepare_position.as_deref(),
            )?);
            let dimension_scoped_expectations = std::env::var_os(
                M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV,
            )
            .map(|value| value.into_string())
            .transpose()
            .map_err(|_| {
                format!("{M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS_ENV} must be valid UTF-8")
            })?;
            let exact_end_gold_recovery_profile = durable_startup_recovery
                && m3_player_session_runtime_probe
                && !m3_player_action_transaction_probe
                && !m3_player_inventory_callback_probe
                && !m3_player_inventory_callback_reload
                && m3_player_persistence_verify_empty
                && m3_player_action_reload_position.is_some()
                && m3_player_action_reload_expectation == M3PlayerActionReloadExpectation::Gold
                && m3_player_session_authorization
                    .as_ref()
                    .is_some_and(|authorization| !authorization.expected_online_mode);
            jvm_options.extend(m3_dimension_scoped_recovery_expectations_jvm_options(
                dimension_scoped_expectations.as_deref(),
                exact_end_gold_recovery_profile,
                action_dimension.as_deref(),
            )?);
            let cross_target_position =
                std::env::var_os("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION")
                    .map(|value| {
                        value.into_string().map_err(|_| {
                            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION must be valid UTF-8"
                                .to_string()
                        })
                    })
                    .transpose()?;
            jvm_options.extend(m3_player_action_cross_target_jvm_options(
                std::env::var(M3_PLAYER_ACTION_CROSS_TARGET_PROBE_ENV).as_deref() == Ok("1"),
                cross_target_position.as_deref(),
                std::env::var(M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_ENV).as_deref() == Ok("1"),
            )?);
            jvm_options.extend(m3_java_fallback_after_write_crash_jvm_options(
                std::env::var(M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_ENV).as_deref() == Ok("1"),
                std::env::var(M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_ENV).as_deref() == Ok("1"),
            )?);
            if std::env::var("RS_FABRIC_PHASE4_M3_INJECT_PLAYER_SESSION_FAILURE").as_deref()
                == Ok("1")
            {
                jvm_options.push("-Drsfabric.m3.injectPlayerSessionFailureAfterBind=true".into());
            }
            if std::env::var("RS_FABRIC_PHASE4_M3_INJECT_PLAYER_SESSION_SETUP_FAILURE").as_deref()
                == Ok("1")
            {
                jvm_options.push(
                    "-Drsfabric.m3.injectPlayerSessionBindFailureAfterPlayerCreation=true".into(),
                );
            }
            if std::env::var("RS_FABRIC_PHASE4_M3_INJECT_PLAYER_SESSION_BIND_FAILURE").as_deref()
                == Ok("1")
            {
                jvm_options.push(
                    "-Drsfabric.m3.injectPlayerSessionBindFailureAfterPlayerConnect=true".into(),
                );
            }
        }
        if m3_startup_authority_probe && !m3_tick_gate_probe {
            let action_persistence_mode = std::env::var_os(M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_PLAYER_ACTION_PERSISTENCE_MODE_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
            let action_persistence_position =
                std::env::var_os(M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV)
                    .map(|value| {
                        value.into_string().map_err(|_| {
                            format!(
                                "{M3_PLAYER_ACTION_PERSISTENCE_POSITION_ENV} must be valid UTF-8"
                            )
                        })
                    })
                    .transpose()?;
            jvm_options.extend(m3_player_action_persistence_jvm_options(
                false,
                action_persistence_mode.as_deref(),
                action_persistence_position.as_deref(),
            )?);
        }
        let m3_chunk_serializer_failure = std::env::var_os(M3_CHUNK_SERIALIZER_FAILURE_ENV)
            .map(|value| {
                value
                    .into_string()
                    .map_err(|_| format!("{M3_CHUNK_SERIALIZER_FAILURE_ENV} must be valid UTF-8"))
            })
            .transpose()?;
        let m3_chunk_serializer_crash_after_failure =
            std::env::var_os(M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_CHUNK_SERIALIZER_CRASH_AFTER_FAILURE_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
        jvm_options.extend(m3_chunk_serializer_failure_jvm_options(
            m3_chunk_serializer_failure.as_deref(),
            m3_chunk_serializer_crash_after_failure.as_deref(),
            m3_tick_gate_probe,
        )?);
        let m3_chunk_serializer_queued_crash =
            std::env::var_os(M3_CHUNK_SERIALIZER_QUEUED_CRASH_ENV)
                .map(|value| {
                    value.into_string().map_err(|_| {
                        format!("{M3_CHUNK_SERIALIZER_QUEUED_CRASH_ENV} must be valid UTF-8")
                    })
                })
                .transpose()?;
        jvm_options.extend(m3_chunk_serializer_queued_crash_jvm_options(
            m3_chunk_serializer_queued_crash.as_deref(),
            m3_tick_gate_probe,
        )?);
        let m3_chunk_region_write_crash = std::env::var_os(M3_CHUNK_REGION_WRITE_CRASH_ENV)
            .map(|value| {
                value
                    .into_string()
                    .map_err(|_| format!("{M3_CHUNK_REGION_WRITE_CRASH_ENV} must be valid UTF-8"))
            })
            .transpose()?;
        jvm_options.extend(m3_chunk_region_write_crash_jvm_options(
            m3_chunk_region_write_crash.as_deref(),
            m3_tick_gate_probe,
        )?);
        jvm_options.push("-Drsfabric.phase4.embeddedHost=true".into());

        validate_embedded_jdk17()?;
        if let Some(authorization) = m3_player_session_authorization.as_ref() {
            crate::execution_profile::verify_m3_player_session_server_properties_snapshot(
                &game_directory,
                &authorization.server_properties_sha256,
            )?;
        }
        let java_vm = create_java_vm(classpath, jvm_options, true)?;
        let bridge_class = register_phase4_native_callbacks(&java_vm)?;
        if let Some(authorization) = m3_player_session_authorization.as_ref() {
            let properties_path = game_directory.join("server.properties");
            authorize_m3_player_session_runtime(
                &java_vm,
                &bridge_class,
                &authorization.expected_bind_address,
                authorization.expected_port,
                authorization.expected_online_mode,
                &authorization.server_properties_sha256,
                &properties_path,
                &authorization.server_properties_snapshot,
            )?;
        }
        let (world_name, _world_root) =
            resolve_embedded_fabric_world(&java_vm, &bridge_class, &game_directory)?;
        #[cfg(target_os = "linux")]
        let world_authority = if let Some(worker) = promotion_worker.as_ref() {
            if worker.world_name != world_name
                || _world_root
                    .canonicalize()
                    .map_err(|error| format!("cannot resolve selected Phase 8 world: {error}"))?
                    != worker.world_root
            {
                return Err(
                    "Phase 8 worker selected a world outside its inherited authority".into(),
                );
            }
            WorldAuthorityLease::inherit_from_descriptor(
                worker.authority_fd,
                worker.world_root.clone(),
                worker.world_id,
            )?
        } else {
            let prepared_world =
                crate::world_authority::prepare_world_root(&game_directory, &world_name)?;
            WorldAuthorityLease::acquire_prepared(prepared_world)?
        };
        #[cfg(not(target_os = "linux"))]
        let world_authority = {
            let prepared_world =
                crate::world_authority::prepare_world_root(&game_directory, &world_name)?;
            WorldAuthorityLease::acquire_prepared(prepared_world)?
        };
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
        #[cfg(target_os = "linux")]
        let promotion_context = promotion_worker
            .as_ref()
            .map(|worker| Phase8PromotionContext {
                evidence_fd: worker.evidence_fd,
                world_id: worker.world_id,
                profile_sha256: worker.profile_sha256.clone(),
                token: worker.token.clone(),
                player_uuid: worker.player_uuid,
                expected_diamonds: worker.expected_diamonds,
            });
        #[cfg(not(target_os = "linux"))]
        let promotion_context = None;
        retain_world_authority_until_process_exit(&EMBEDDED_WORLD_AUTHORITY, world_authority)?;
        let m3_tick_gate = if m3_tick_gate_probe {
            Some(
                if m3_persistent_server_rust_player_action {
                    M3TickGate::new_profiled_rust_world_time_player_mutation_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else if m3_rust_player_action_mutation_probe {
                    M3TickGate::new_rust_world_time_player_mutation_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else if durable_startup_recovery {
                    M3TickGate::new_rust_world_time_player_commit_recovery_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else if m3_player_action_durable_commit_capability {
                    M3TickGate::new_rust_world_time_player_commit_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else if m3_persistent_server_rust_world_time_requested {
                    if m3_persistent_server_rust_world_time {
                        M3TickGate::new_profiled_rust_world_time_authority(
                            EMBEDDED_WORLD_AUTHORITY
                                .get()
                                .expect("world authority was retained immediately above"),
                        )
                    } else {
                        M3TickGate::new_java_world_authority(
                            EMBEDDED_WORLD_AUTHORITY
                                .get()
                                .expect("world authority was retained immediately above"),
                        )
                    }
                } else if m3_rust_world_time_probe {
                    M3TickGate::new_rust_world_time_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else if m3_java_world_authority_probe {
                    M3TickGate::new_java_world_authority(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                } else {
                    M3TickGate::new(
                        EMBEDDED_WORLD_AUTHORITY
                            .get()
                            .expect("world authority was retained immediately above"),
                    )
                }
                .map_err(|error| {
                    format!("cannot initialize M3 tick-gate coordinator: {error:?}")
                })?,
            )
        } else {
            None
        };
        let callbacks = Arc::new(Phase4CallbackState::new(
            phase7_probe,
            phase10_probe,
            phase8_world_state_probe,
            m3_rust_world_time_state_divergence_probe,
            m3_rust_world_time_finish_failure_probe,
            promotion_context,
            m3_tick_gate,
        ));
        PHASE4_CALLBACK_STATE
            .set(callbacks.clone())
            .map_err(|_| "Phase 4 JNI callback state was already initialized".to_string())?;
        let startup_result = (|| -> Result<(), String> {
            if let Some(gate) = callbacks.m3_tick_gate.as_ref() {
                let world_id = gate.world_id().to_string();
                let epoch = gate
                    .epoch()
                    .expect("new M3 tick gate is admitted until the first tick")
                    .to_string();
                java_vm
                    .attach_current_thread(|environment| -> jni::errors::Result<()> {
                        let system = environment.find_class(jni_str!("java/lang/System"))?;
                        let world_key = environment.new_string("rsfabric.m3.worldId")?;
                        let world_value = environment.new_string(world_id)?;
                        let epoch_key = environment.new_string("rsfabric.m3.tickEpoch")?;
                        let epoch_value = environment.new_string(&epoch)?;
                        let world_key = JObject::from(world_key);
                        let world_value = JObject::from(world_value);
                        let epoch_key = JObject::from(epoch_key);
                        let epoch_value = JObject::from(epoch_value);
                        environment.call_static_method(
                            &system,
                            jni_str!("setProperty"),
                            jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                            &[JValue::Object(&world_key), JValue::Object(&world_value)],
                        )?;
                        environment.call_static_method(
                            &system,
                            jni_str!("setProperty"),
                            jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                            &[JValue::Object(&epoch_key), JValue::Object(&epoch_value)],
                        )?;
                        Ok(())
                    })
                    .map_err(|error| {
                        format!(
                            "cannot bind M3 Java transaction decoder to the leased world epoch: {error}"
                        )
                    })?;
            }
            if let Some(authorization) = m3_player_session_authorization.as_ref() {
                crate::execution_profile::verify_m3_player_session_server_properties_snapshot(
                    &game_directory,
                    &authorization.server_properties_sha256,
                )?;
            }
            start_fabric_server(&java_vm, &bridge_class, main_class, &program_arguments)?;
            Ok(())
        })();
        if let Err(error) = startup_result {
            cleanup_m3_receipt_journal_global();
            return Err(error);
        }

        Ok(Self {
            java_vm,
            phase4_callbacks: Some(callbacks),
            bridge_class: Some(bridge_class),
            embedded_fabric: true,
            jni_owner_thread: thread::current().id(),
            _embedded_launch_lifetime: None,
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

    pub fn phase4_server_lifecycle_observed(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.server_lifecycle_observed.load(Ordering::Acquire))
    }

    pub fn phase4_startup_or_server_alive(&self) -> Result<bool, String> {
        self.require_jni_owner_thread("observe the embedded Fabric startup/server thread")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("isStartupOrServerThreadAlive"),
                        jni_sig!("()Z"),
                        &[],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot observe embedded Fabric launcher: {error}"))
    }

    pub fn phase4_server_stopped(&self) -> bool {
        self.phase4_callbacks.as_ref().is_some_and(|callbacks| {
            callbacks
                .server_stop_callback_complete
                .load(Ordering::Acquire)
        })
    }

    pub fn m3_server_stop_deadline(&self) -> Option<Instant> {
        self.phase4_callbacks
            .as_ref()?
            .m3_stop_started_at
            .get()
            .map(|start| *start + crate::m3_receipt_journal::WORLD_SAVE_DEADLINE)
    }

    /// Joins the exact thread captured by Java only after both M3 stop callbacks succeeded.
    pub fn join_stopped_m3_server_thread(&self) -> Result<(), String> {
        let deadline = self
            .m3_server_stop_deadline()
            .ok_or_else(|| "M3 stop has no captured monotonic deadline".to_owned())?;
        self.require_jni_owner_thread("join the captured M3 server thread")?;
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 stop proof requires its callback state".to_owned())?;
        let stop_verified = || {
            callbacks.m3_server_stopping_seen.load(Ordering::Acquire)
                && callbacks.server_stop_event_verified.load(Ordering::Acquire)
                && callbacks
                    .server_stop_callback_verified
                    .load(Ordering::Acquire)
                && self.phase4_server_stopped()
                && self.phase4_failure().is_none()
        };
        if !stop_verified() {
            return Err("M3 stop has no verified Fabric lifecycle completion".into());
        }
        let remaining = deadline
            .saturating_duration_since(Instant::now())
            .min(crate::m3_receipt_journal::WORLD_SAVE_DEADLINE);
        if remaining.is_zero() {
            return Err("M3 stop deadline expired before joining the captured thread".into());
        }
        let bridge_class = self.require_bridge_class()?;
        let joined = self
            .java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("joinStoppedM3ServerThread"),
                        jni_sig!("(J)Z"),
                        &[JValue::Long(remaining.as_nanos() as jlong)],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot join the captured M3 server thread: {error}"))?;
        if !joined || Instant::now() >= deadline || !stop_verified() {
            return Err("M3 stop could not verify termination of the captured server thread within the deadline".into());
        }
        println!(
            "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOINED server_stopped=true still_alive=false"
        );
        Ok(())
    }

    /// Opt-in offline inventory fixture transition using the lease already held
    /// by this runtime. The new Full Java JVM runs in a supervised child.
    #[cfg(target_os = "linux")]
    pub fn handoff_stopped_inventory_fixture_to_full_java(
        &self,
        installed_directory: &Path,
    ) -> Result<crate::execution_profile::LaunchOutcome, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 Full Java handoff requires its live callback record".to_owned())?;
        let saved = callbacks
            .m3_stopped_inventory_receipt
            .get()
            .ok_or_else(|| {
                "M3 Full Java handoff has no stopped inventory save readback".to_owned()
            })?;
        self.join_stopped_m3_server_thread()?;
        let world = EMBEDDED_WORLD_AUTHORITY
            .get()
            .ok_or_else(|| "M3 Full Java handoff has no retained world lease".to_owned())?;
        if world.world_id() != saved.world_id() {
            return Err(
                "M3 Full Java handoff world identity differs from the stopped receipt".into(),
            );
        }
        world.verify_visible_path()?;
        println!(
            "RS_FABRIC_M3_FULL_JAVA_HANDOFF_AUTHORIZED world_id={} revision={} retained_lease=true",
            world.world_id(),
            saved.revision()
        );
        let embedded_launch = self
            ._embedded_launch_lifetime
            .as_ref()
            .ok_or_else(|| "M3 Full Java handoff has no retained installed profile".to_owned())?;
        crate::execution_profile::run_full_java_on_retained_m3_world(
            installed_directory,
            world,
            embedded_launch,
        )
    }

    pub fn phase4_server_stop_pending(&self) -> bool {
        self.phase4_callbacks
            .as_ref()
            .is_some_and(|callbacks| callbacks.server_stop_pending())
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

    pub fn phase8_promotion_saved_state(&self) -> Option<Phase8PromotionSavedState> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.phase8_promotion_saved_state())
    }

    pub fn phase8_promotion_save_failure(&self) -> Option<String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.phase8_promotion_save_failure())
    }

    pub fn publish_phase8_promotion_evidence(&self) -> Result<(), String> {
        // This path reads thread-safe callback snapshots and writes one bounded
        // record to the inherited pipe; it does not touch the JavaVM/JNI state.
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "Phase 8 promotion has no embedded callback state".to_string())?;
        callbacks.publish_phase8_promotion_evidence(
            callbacks.runtime_requirement(),
            self.phase4_event_dispatches(),
        )
    }

    pub fn phase4_failure(&self) -> Option<String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.failure())
    }

    pub fn m3_check_transaction_deadline(&self) -> Result<(), String> {
        let gate = self
            .phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.m3_tick_gate.as_ref())
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())?;
        gate.check_transaction_deadline()
            .map_err(|fault| format!("M3 cross-language transaction expired: {fault:?}"))
    }

    pub fn m3_tick_gate_service_pending(&self) -> Result<bool, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate needs embedded Fabric".to_string())?;
        let gate = callbacks
            .m3_tick_gate
            .as_ref()
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())?;
        gate.service_pending_request()
            .map_err(|fault| format!("M3 tick grant rejected: {fault:?}"))
    }

    pub fn m3_register_player_action_world_expectation(
        &self,
        expectation: &crate::m3_player_action::M3PlayerActionWorldExpectation,
    ) -> Result<M3PlayerActionRegistration, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 player-action receipt needs embedded Fabric".to_string())?;
        let gate = callbacks
            .m3_tick_gate
            .as_ref()
            .ok_or_else(|| "M3 player-action receipt needs the tick gate".to_string())?;
        gate.register_player_action_world_expectation_outcome(expectation.clone())
            .map_err(|fault| {
                format!("M3 Rust player-action receipt registration failed: {fault:?}")
            })
    }

    pub fn m3_tick_gate_acknowledged_ticks(&self) -> Result<u64, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::acknowledged_ticks)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_tick_gate_granted_ticks(&self) -> Result<u64, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::granted_ticks)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_tick_gate_has_pending_request(&self) -> Result<bool, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::has_pending_request)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub(crate) fn m3_startup_java_owned_world_baseline(&self) -> Result<bool, String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.m3_tick_gate.as_ref())
            .map(M3TickGate::startup_java_owned_world_baseline)
            .ok_or_else(|| "M3 startup ownership decision needs the Fabric tick gate".to_string())
    }

    pub(crate) fn m3_repeat_action_route(&self) -> Result<Arc<Mutex<M3RepeatActionRoute>>, String> {
        self.phase4_callbacks
            .as_ref()
            .and_then(|callbacks| callbacks.m3_tick_gate.as_ref())
            .map(M3TickGate::repeat_action_route)
            .ok_or_else(|| "M3 repeat action routing needs the Fabric tick gate".to_string())
    }

    pub fn m3_tick_gate_failure(&self) -> Result<Option<TickGateFault>, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::failure)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_tick_gate_identity(&self) -> Result<(Uuid, Uuid), String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick gate identity needs embedded Fabric".to_string())?;
        let gate = callbacks
            .m3_tick_gate
            .as_ref()
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())?;
        let epoch = gate
            .epoch()
            .ok_or_else(|| "M3 tick gate closed before player-action admission".to_string())?;
        Ok((gate.world_id(), epoch))
    }

    pub fn m3_last_world_snapshot(
        &self,
    ) -> Result<Option<crate::m3_world_snapshot::M3WorldSnapshot>, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 world snapshot needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::last_world_snapshot)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_last_world_commit_receipt(
        &self,
    ) -> Result<Option<crate::m3_world_commit::M3WorldCommitReceipt>, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 world commit receipt needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::last_world_commit_receipt)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_last_durable_world_commit_receipt(
        &self,
    ) -> Result<Option<crate::m3_world_commit::M3WorldCommitReceipt>, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 durable world commit receipt needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::last_durable_world_commit_receipt)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_world_commit_baseline_revision(&self) -> Result<u64, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 commit baseline needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::initial_world_revision)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_world_commit_durable_revision(&self) -> Result<u64, String> {
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 durable revision needs embedded Fabric".to_string())?;
        callbacks
            .m3_tick_gate
            .as_ref()
            .map(M3TickGate::durable_world_revision)
            .ok_or_else(|| "M3 tick gate was not enabled for this Fabric launch".to_string())
    }

    pub fn m3_open_player_session(
        &self,
        generation: u64,
        uuid: &str,
        username: &str,
        properties_json: &str,
        remote_address: &str,
    ) -> Result<bool, String> {
        self.require_jni_owner_thread("open an M3 Java player session")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                let uuid = environment.new_string(uuid)?;
                let username = environment.new_string(username)?;
                let properties = environment.new_string(properties_json)?;
                let remote_address = environment.new_string(remote_address)?;
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("openM3PlayerSession"),
                        jni_sig!("(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z"),
                        &[
                            JValue::Long(generation as jlong),
                            JValue::Object(&uuid),
                            JValue::Object(&username),
                            JValue::Object(&properties),
                            JValue::Object(&remote_address),
                        ],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot open M3 Java player session: {error}"))
    }

    pub fn m3_send_player_packet(&self, generation: u64, frame: &[u8]) -> Result<bool, String> {
        self.require_jni_owner_thread("send an M3 packet to Java")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                let frame = environment.byte_array_from_slice(frame)?;
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("enqueueM3PlayerPacket"),
                        jni_sig!("(J[B)Z"),
                        &[JValue::Long(generation as jlong), JValue::Object(&frame)],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot enqueue an M3 Java-bound packet: {error}"))
    }

    pub fn m3_send_player_packet_with_action_permit(
        &self,
        generation: u64,
        frame: &[u8],
        action_permit: Option<&str>,
    ) -> Result<bool, String> {
        let Some(action_permit) = action_permit else {
            return self.m3_send_player_packet(generation, frame);
        };
        self.require_jni_owner_thread("send an M3 packet and action permit to Java")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                let frame = environment.byte_array_from_slice(frame)?;
                let action_permit = environment.new_string(action_permit)?;
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("enqueueM3PlayerPacket"),
                        jni_sig!("(J[BLjava/lang/String;)Z"),
                        &[
                            JValue::Long(generation as jlong),
                            JValue::Object(&frame),
                            JValue::Object(&action_permit),
                        ],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot enqueue an M3 Java-bound action packet: {error}"))
    }

    pub fn m3_poll_player_packet(&self, generation: u64) -> Result<Option<Vec<u8>>, String> {
        self.require_jni_owner_thread("poll an M3 Java player packet")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<Option<Vec<u8>>> {
                let packet = environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("pollM3PlayerPacket"),
                        jni_sig!("(J)[B"),
                        &[JValue::Long(generation as jlong)],
                    )?
                    .l()?;
                if packet.is_null() {
                    Ok(None)
                } else {
                    let packet = JByteArray::cast_local(environment, packet)?;
                    environment.convert_byte_array(&packet).map(Some)
                }
            })
            .map_err(|error| format!("cannot poll an M3 Java player packet: {error}"))
    }

    pub fn m3_poll_player_action_abort_acknowledgement(
        &self,
    ) -> Result<Option<(u64, u64, Uuid)>, String> {
        self.require_jni_owner_thread("poll a Java-consumed M3 player-action ABORT")?;
        let bridge_class = self.require_bridge_class()?;
        let encoded = self
            .java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<Option<String>> {
                let acknowledgement = environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("pollM3PlayerActionAbortAcknowledgement"),
                        jni_sig!("()Ljava/lang/String;"),
                        &[],
                    )?
                    .l()?;
                if acknowledgement.is_null() {
                    Ok(None)
                } else {
                    JString::cast_local(environment, acknowledgement)?
                        .try_to_string(environment)
                        .map(Some)
                }
            })
            .map_err(|error| {
                format!("cannot poll Java-consumed M3 player-action ABORT: {error}")
            })?;
        let Some(encoded) = encoded else {
            return Ok(None);
        };
        let mut fields = encoded.split('|');
        let generation = fields
            .next()
            .ok_or_else(|| "Java ABORT acknowledgement lacks a generation".to_string())?
            .parse::<u64>()
            .map_err(|error| {
                format!("Java ABORT acknowledgement has an invalid generation: {error}")
            })?;
        let operation_sequence = fields
            .next()
            .ok_or_else(|| "Java ABORT acknowledgement lacks an operation sequence".to_string())?
            .parse::<u64>()
            .map_err(|error| {
                format!("Java ABORT acknowledgement has an invalid operation sequence: {error}")
            })?;
        let idempotency_key = fields
            .next()
            .ok_or_else(|| "Java ABORT acknowledgement lacks an idempotency key".to_string())?;
        if fields.next().is_some() || generation == 0 || operation_sequence == 0 {
            return Err(
                "Java ABORT acknowledgement has an invalid field count or zero identity".into(),
            );
        }
        let parsed_idempotency_key = Uuid::parse_str(idempotency_key).map_err(|error| {
            format!("Java ABORT acknowledgement has an invalid idempotency key: {error}")
        })?;
        if parsed_idempotency_key.to_string() != idempotency_key {
            return Err("Java ABORT acknowledgement idempotency key is not canonical".into());
        }
        Ok(Some((
            generation,
            operation_sequence,
            parsed_idempotency_key,
        )))
    }

    pub fn m3_close_player_session(&self, generation: u64) -> Result<bool, String> {
        self.require_jni_owner_thread("close an M3 Java player session")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<bool> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("closeM3PlayerSession"),
                        jni_sig!("(J)Z"),
                        &[JValue::Long(generation as jlong)],
                    )?
                    .z()
            })
            .map_err(|error| format!("cannot request M3 Java player close: {error}"))
    }

    pub fn m3_player_session_failure(&self, generation: u64) -> Result<Option<String>, String> {
        self.require_jni_owner_thread("inspect the M3 Java player session")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<Option<String>> {
                let failure = environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("m3PlayerSessionFailure"),
                        jni_sig!("(J)Ljava/lang/String;"),
                        &[JValue::Long(generation as jlong)],
                    )?
                    .l()?;
                if failure.is_null() {
                    Ok(None)
                } else {
                    JString::cast_local(environment, failure)?
                        .try_to_string(environment)
                        .map(Some)
                }
            })
            .map_err(|error| format!("cannot inspect the M3 Java player session: {error}"))
    }

    pub fn m3_player_session_closed_player_count(
        &self,
        generation: u64,
    ) -> Result<Option<i32>, String> {
        self.require_jni_owner_thread("verify M3 Java player close")?;
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<Option<i32>> {
                environment
                    .call_static_method(
                        bridge_class,
                        jni_str!("m3PlayerSessionClosedPlayerCount"),
                        jni_sig!("(J)I"),
                        &[JValue::Long(generation as jlong)],
                    )?
                    .i()
                    .map(|player_count| (player_count != i32::MIN).then_some(player_count))
            })
            .map_err(|error| format!("cannot inspect M3 Java player count after close: {error}"))
    }

    /// Best-effort cleanup of M3 receipt journal backing files before early failure exits.
    pub fn cleanup_m3_receipt_journal(&self) {
        if let Some(callbacks) = self.phase4_callbacks.as_ref() {
            if let Some(gate) = callbacks.m3_tick_gate.as_ref() {
                gate.cleanup_receipt_journal_files();
            }
        }
    }

    /// Flushes the post-Mixin snapshot after the isolated M3 server-stop evidence is emitted.
    pub fn flush_m3_tick_gate_observation(&self) -> Result<(), String> {
        self.require_jni_owner_thread("flush the M3 tick-gate observation")?;
        let callbacks = self
            .phase4_callbacks
            .as_ref()
            .ok_or_else(|| "M3 tick-gate smoke needs embedded Fabric".to_string())?;
        if callbacks.m3_tick_gate.is_none() || !self.embedded_fabric {
            return Err("M3 observation flush requires the isolated M3 fixture".into());
        }
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<()> {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("flushM3TickGateObservation"),
                    jni_sig!("()V"),
                    &[],
                )?;
                Ok(())
            })
            .map_err(|error| format!("cannot flush the M3 tick-gate observation: {error}"))?;
        if let Some(gate) = callbacks.m3_tick_gate.as_ref() {
            let Some(summary) = gate.receipt_journal_summary() else {
                return Ok(());
            };
            println!(
                "RS_FABRIC_M3_RECEIPT_JOURNAL_SUMMARY world_id={} epoch={} committed_high_water={} current_revision={} retained_records={} physical_bytes={} dedup_index_bytes={} evicted_records={} compactions={} backpressure_events={} admission_open={} quarantined={}",
                summary.world_id,
                summary.epoch,
                summary.committed_high_water,
                summary.current_revision,
                summary.retained_records,
                summary.physical_bytes,
                summary.dedup_index_bytes,
                summary.evicted_records,
                summary.compactions,
                summary.backpressure_events,
                summary.admission_open,
                summary.quarantined,
            );
            gate.cleanup_receipt_journal_files();
        }
        Ok(())
    }

    /// Flushes the post-Mixin snapshot after the ungated M3 startup server stopped normally.
    pub fn flush_m3_startup_authority_observation(&self) -> Result<(), String> {
        self.require_jni_owner_thread("flush the M3 startup-authority observation")?;
        if !self.embedded_fabric || !self.phase4_server_stopped() {
            return Err(
                "M3 startup observation flush requires an embedded Fabric server after normal stop"
                    .into(),
            );
        }
        let bridge_class = self.require_bridge_class()?;
        self.java_vm
            .attach_current_thread(|environment| -> jni::errors::Result<()> {
                environment.call_static_method(
                    bridge_class,
                    jni_str!("flushM3StartupAuthorityObservation"),
                    jni_sig!("()V"),
                    &[],
                )?;
                Ok(())
            })
            .map_err(|error| format!("cannot flush the M3 startup-authority observation: {error}"))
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
            // A stop request is a monotonic lifecycle transition. Callers may
            // retry while recovering from a transport error; once the first
            // request was accepted, repeating it is safely idempotent.
            return Ok(());
        }
        callbacks.start_m3_stop_budget();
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

fn encode_lowercase_hex_bytes(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

#[cfg(target_os = "linux")]
fn decode_lowercase_hex_bytes(value: &str) -> Result<Vec<u8>, String> {
    if value.len() % 2 != 0
        || !value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    {
        return Err(
            "installed M3 properties snapshot is not canonical lowercase hexadecimal".into(),
        );
    }
    value
        .as_bytes()
        .chunks_exact(2)
        .map(|pair| {
            let text = std::str::from_utf8(pair).map_err(|error| {
                format!("installed M3 properties snapshot hex is invalid: {error}")
            })?;
            u8::from_str_radix(text, 16).map_err(|error| {
                format!("installed M3 properties snapshot hex is invalid: {error}")
            })
        })
        .collect()
}

#[cfg(target_os = "linux")]
fn parse_m3_player_session_authorization(
    config: &serde_json::Value,
    required: bool,
) -> Result<Option<M3PlayerSessionAuthorizationConfig>, String> {
    let keys = [
        "m3ServerBindAddress",
        "m3ServerPort",
        "m3JavaOnlineMode",
        "m3ServerPropertiesSha256",
        "m3ServerPropertiesSnapshotHex",
    ];
    if !required {
        if keys.iter().any(|key| config.get(key).is_some()) {
            return Err("server.properties authorization is only valid for the isolated installed M3 profile".into());
        }
        return Ok(None);
    }

    let expected_bind_address = config
        .get("m3ServerBindAddress")
        .and_then(serde_json::Value::as_str)
        .ok_or_else(|| "installed M3 launch has no authorized server bind address".to_string())?
        .to_owned();
    let expected_port = config
        .get("m3ServerPort")
        .and_then(serde_json::Value::as_u64)
        .and_then(|port| u16::try_from(port).ok())
        .ok_or_else(|| "installed M3 launch has no valid authorized server port".to_string())?;
    let expected_online_mode = config
        .get("m3JavaOnlineMode")
        .and_then(serde_json::Value::as_bool)
        .ok_or_else(|| {
            "installed M3 launch has no authorized Java online-mode setting".to_string()
        })?;
    let server_properties_sha256 = config
        .get("m3ServerPropertiesSha256")
        .and_then(serde_json::Value::as_str)
        .ok_or_else(|| "installed M3 launch has no inspected server.properties digest".to_string())?
        .to_owned();
    let snapshot_hex = config
        .get("m3ServerPropertiesSnapshotHex")
        .and_then(serde_json::Value::as_str)
        .ok_or_else(|| {
            "installed M3 launch has no immutable server.properties snapshot".to_string()
        })?;
    let server_properties_snapshot = decode_lowercase_hex_bytes(snapshot_hex)?;
    let actual_sha256 = encode_lowercase_hex_bytes(&Sha256::digest(&server_properties_snapshot));
    if actual_sha256 != server_properties_sha256 {
        return Err("installed M3 properties snapshot does not match its authorized digest".into());
    }
    let (parsed_bind_address, parsed_port) =
        crate::execution_profile::validate_m3_player_session_server_properties(
            &server_properties_snapshot,
            expected_online_mode,
        )?;
    if parsed_bind_address != expected_bind_address || parsed_port != expected_port {
        return Err(
            "installed M3 properties snapshot disagrees with its authorized bind endpoint".into(),
        );
    }
    Ok(Some(M3PlayerSessionAuthorizationConfig {
        expected_bind_address,
        expected_port,
        expected_online_mode,
        server_properties_sha256,
        server_properties_snapshot,
    }))
}

#[cfg(all(test, target_os = "linux"))]
mod m3_player_session_authorization_tests {
    use sha2::{Digest, Sha256};

    use super::{encode_lowercase_hex_bytes, parse_m3_player_session_authorization};

    fn config(snapshot: &[u8]) -> serde_json::Value {
        let online_mode = std::str::from_utf8(snapshot)
            .expect("test snapshot is UTF-8")
            .lines()
            .any(|line| line.eq_ignore_ascii_case("online-mode=true"));
        serde_json::json!({
            "m3ServerBindAddress": "127.0.0.1",
            "m3ServerPort": 25566,
            "m3JavaOnlineMode": online_mode,
            "m3ServerPropertiesSha256": encode_lowercase_hex_bytes(&Sha256::digest(snapshot)),
            "m3ServerPropertiesSnapshotHex": encode_lowercase_hex_bytes(snapshot),
        })
    }

    #[test]
    fn m3_authorization_requires_a_matching_digest_endpoint_and_safe_listener_flags() {
        let safe = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\nenable-rcon=false\nenable-query=false\n";
        let parsed = parse_m3_player_session_authorization(&config(safe), true)
            .expect("valid authorization config should parse")
            .expect("required authorization should be present");
        assert_eq!(parsed.expected_bind_address, "127.0.0.1");
        assert_eq!(parsed.expected_port, 25566);
        assert!(!parsed.expected_online_mode);
        assert_eq!(parsed.server_properties_snapshot, safe);

        let mut mismatched_digest = config(safe);
        mismatched_digest["m3ServerPropertiesSha256"] = serde_json::json!("0".repeat(64));
        assert!(
            parse_m3_player_session_authorization(&mismatched_digest, true)
                .expect_err("digest mismatch must fail")
                .contains("does not match")
        );

        let unsafe_flags =
            b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\nenable-query=true\n";
        assert!(
            parse_m3_player_session_authorization(&config(unsafe_flags), true)
                .expect_err("unsafe auxiliary listener must fail")
                .contains("enable-query=false")
        );

        let mismatched_endpoint = b"server-ip=127.0.0.1\nserver-port=25567\nonline-mode=false\n";
        assert!(
            parse_m3_player_session_authorization(&config(mismatched_endpoint), true)
                .expect_err("endpoint mismatch must fail")
                .contains("disagrees")
        );
    }

    #[test]
    fn m3_authorization_binds_online_mode_to_the_immutable_server_properties_snapshot() {
        let online = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=true\nenable-rcon=false\nenable-query=false\n";
        let parsed = parse_m3_player_session_authorization(&config(online), true)
            .expect("online Java listener authorization should parse")
            .expect("required authorization should be present");
        assert!(parsed.expected_online_mode);

        let mut inconsistent = config(online);
        inconsistent["m3JavaOnlineMode"] = serde_json::json!(false);
        assert!(parse_m3_player_session_authorization(&inconsistent, true)
            .expect_err("authorization must reject a mode that disagrees with its snapshot")
            .contains("online-mode=false"));

        let mut missing = config(online);
        missing.as_object_mut().unwrap().remove("m3JavaOnlineMode");
        assert!(parse_m3_player_session_authorization(&missing, true)
            .expect_err("authorization must carry the expected Java online mode")
            .contains("authorized Java online-mode"));
    }

    #[test]
    fn authorization_keys_are_rejected_outside_the_installed_m3_profile() {
        let safe = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\n";
        assert!(parse_m3_player_session_authorization(&config(safe), false)
            .expect_err("authorization data must not leak into other profiles")
            .contains("only valid"));
        assert!(
            parse_m3_player_session_authorization(&serde_json::json!({}), true)
                .expect_err("required profile must carry authorization")
                .contains("bind address")
        );
    }
}

fn ensure_persistent_temporary_directory(path: &Path) -> Result<(), String> {
    if !path.is_absolute() {
        return Err(format!(
            "embedded Fabric TMPDIR must be an absolute persistent path: {}",
            path.display()
        ));
    }
    if path.starts_with("/tmp") {
        return Err(format!(
            "embedded Fabric TMPDIR must not use /tmp: {}",
            path.display()
        ));
    }
    std::fs::create_dir_all(path).map_err(|error| {
        format!(
            "cannot prepare persistent embedded Fabric TMPDIR {}: {error}",
            path.display()
        )
    })?;
    let canonical = path.canonicalize().map_err(|error| {
        format!(
            "cannot resolve persistent embedded Fabric TMPDIR {}: {error}",
            path.display()
        )
    })?;
    if canonical.starts_with("/tmp") || !canonical.is_dir() {
        return Err(format!(
            "embedded Fabric TMPDIR must resolve to a persistent directory: {}",
            canonical.display()
        ));
    }
    let metadata = std::fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot inspect persistent embedded Fabric TMPDIR {}: {error}",
            path.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "embedded Fabric TMPDIR must not be a symbolic link: {}",
            path.display()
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
                            jni_str!("onServerStarting"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_server_starting as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onServerStarted"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_server_started as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onM3ServerStopping"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_m3_server_stopping as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onM3StoppedInventoryHandoff"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)V"),
                            phase4_m3_stopped_inventory_handoff as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onServerStopped"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            phase4_server_stopped as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onServerStopCallbackComplete"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)V"),
                            phase4_server_stop_callback_complete as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onTickListenerRegistered"),
                            jni_str!("()V"),
                            phase4_tick_listener_registered as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRegisterM3MarkerPosition"),
                            jni_str!("(Ljava/lang/Object;III)Z"),
                            m3_register_marker_position as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRequestM3Tick"),
                            jni_str!("(Ljava/lang/Object;ILjava/lang/String;Ljava/lang/String;)J"),
                            m3_request_tick as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3Tick"),
                            jni_str!("(Ljava/lang/Object;J)Z"),
                            m3_begin_tick as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeTakeM3TickTransaction"),
                            jni_str!("(Ljava/lang/Object;J)Ljava/lang/String;"),
                            m3_take_tick_transaction as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeM3TickIdempotencyKey"),
                            jni_str!("(Ljava/lang/Object;J)Ljava/lang/String;"),
                            m3_tick_idempotency_key as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeAcknowledgeM3Tick"),
                            jni_str!("(Ljava/lang/Object;JI)Z"),
                            m3_acknowledge_tick as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3WorldSnapshot"),
                            jni_str!("(Ljava/lang/Object;JJIJLjava/lang/String;IILjava/lang/String;ILjava/lang/String;Ljava/lang/String;IIILjava/lang/String;IILjava/lang/String;Ljava/lang/String;ILjava/lang/String;ILjava/lang/String;I)Z"),
                            m3_record_world_snapshot as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3PlayerDataReadback"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Z"),
                            m3_record_playerdata_readback as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3PlayerActionWorldCommit"),
                            jni_str!("(Ljava/lang/Object;JJLjava/lang/String;JLjava/lang/String;IIIII)J"),
                            m3_begin_player_action_world_commit as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeObserveM3PlayerActionStart"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;Ljava/lang/String;JLjava/lang/String;JLjava/lang/String;Ljava/lang/String;IIIILjava/lang/String;Ljava/lang/String;I)Z"),
                            m3_observe_player_action_start as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeCancelM3PlayerActionStart"),
                            jni_str!("(Ljava/lang/Object;JJLjava/lang/String;JLjava/lang/String;IIII)Z"),
                            m3_cancel_player_action_start as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3RustPlayerActionWorldMutation"),
                            jni_str!("(Ljava/lang/Object;JJLjava/lang/String;JLjava/lang/String;IIIIILjava/lang/String;IIZZZ)J"),
                            m3_begin_rust_player_action_world_mutation as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3RustPlayerBlockPlacementWorldMutation"),
                            jni_str!("(Ljava/lang/Object;JJLjava/lang/String;JLjava/lang/String;IIIILjava/lang/String;ILjava/lang/String;ILjava/lang/String;IIZ)J"),
                            m3_begin_rust_player_block_placement_world_mutation
                                as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeAuthorizeM3RustPlayerActionWorldWrite"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;IIILjava/lang/String;ILjava/lang/String;I)Z"),
                            m3_authorize_rust_player_action_world_write as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeAuthorizeM3RustPlayerActionCallbackWorldWrite"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;IIILjava/lang/String;Ljava/lang/String;ILjava/lang/String;I)Z"),
                            m3_authorize_rust_player_action_callback_world_write as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3WorldCommitReceipt"),
                            jni_str!("(Ljava/lang/Object;JJLjava/lang/String;IIILjava/lang/String;ILjava/lang/String;I)Z"),
                            m3_record_world_commit_receipt as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRestoreM3WorldCommitBaseline"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;Z)Z"),
                            m3_restore_world_commit_baseline as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRestoreM3WorldAuthorityCheckpoint"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Z"),
                            m3_restore_world_authority_checkpoint as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeEncodeM3WorldAuthorityCheckpoint"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;"),
                            m3_encode_world_authority_checkpoint as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeReconstructInitialM3WorldAuthorityCheckpoint"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;"),
                            m3_reconstruct_initial_world_authority_checkpoint
                                as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeDescribeM3WorldAuthorityCheckpointCells"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;"),
                            m3_describe_world_authority_checkpoint_cells
                                as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3RepeatJavaTransfer"),
                            jni_str!("(Ljava/lang/Object;)I"),
                            m3_begin_repeat_java_transfer as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeFailM3RepeatJavaTransfer"),
                            jni_str!("(Ljava/lang/Object;)V"),
                            m3_fail_repeat_java_transfer as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeInvalidateM3WorldAuthorityCheckpoint"),
                            jni_str!("(Ljava/lang/Object;)Z"),
                            m3_invalidate_world_authority_checkpoint as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeCanDiscardM3WorldAuthorityCheckpointAtStartup"),
                            jni_str!("(Ljava/lang/Object;)Z"),
                            m3_can_discard_world_authority_checkpoint_at_startup
                                as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeM3WorldId"),
                            jni_str!("(Ljava/lang/Object;)Ljava/lang/String;"),
                            m3_world_id as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeM3StartupWorldId"),
                            jni_str!("(Ljava/lang/Object;)Ljava/lang/String;"),
                            m3_startup_world_id as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRejectM3StartupWorldIdentity"),
                            jni_str!("(Ljava/lang/Object;)Z"),
                            m3_reject_startup_world_identity as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeFinalizeM3StartupRejection"),
                            jni_str!("()Z"),
                            m3_finalize_startup_rejection as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3WorldDurableReceipt"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;"),
                            m3_record_world_durable_receipt as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeBeginM3WorldTimeTick"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;JJZ)Ljava/lang/String;"),
                            m3_begin_world_time_tick as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeAuthorizeM3WorldTimeCallbackWrite"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;JJJ)Ljava/lang/String;"),
                            m3_authorize_world_time_callback_write as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3WorldTimeCallbackWrite"),
                            jni_str!("(Ljava/lang/Object;Ljava/lang/String;J)Z"),
                            m3_record_world_time_callback_write as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeFinishM3WorldTimeTick"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;JJZ)Ljava/lang/String;"),
                            m3_finish_world_time_tick as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeRecordM3WorldTimeCommit"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;Ljava/lang/String;J)Z"),
                            m3_record_world_time_commit as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("nativeValidateM3WorldTimeState"),
                            jni_str!("(Ljava/lang/Object;JLjava/lang/String;JJ)Z"),
                            m3_validate_world_time_state as *mut std::ffi::c_void,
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
                            jni_str!("onPhase8PromotionSavedState"),
                            jni_str!("(JLjava/lang/String;Ljava/lang/String;I)V"),
                            phase8_promotion_saved_state as *mut std::ffi::c_void,
                        ),
                        NativeMethod::from_raw_parts(
                            jni_str!("onPhase8PromotionSaveFailed"),
                            jni_str!("(Ljava/lang/String;)V"),
                            phase8_promotion_save_failed as *mut std::ffi::c_void,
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

fn authorize_m3_player_session_runtime(
    java_vm: &JavaVM,
    bridge_class: &Global<JClass<'static>>,
    expected_bind_address: &str,
    expected_port: u16,
    expected_online_mode: bool,
    server_properties_sha256: &str,
    server_properties_path: &Path,
    server_properties_snapshot: &[u8],
) -> Result<(), String> {
    let properties_path = server_properties_path.to_str().ok_or_else(|| {
        format!(
            "installed M3 server.properties path is not valid UTF-8: {}",
            server_properties_path.display()
        )
    })?;
    let java_bytes = server_properties_snapshot
        .iter()
        .map(|byte| *byte as jni::sys::jbyte)
        .collect::<Vec<_>>();
    let snapshot_length = jni::sys::jsize::try_from(java_bytes.len()).map_err(|error| {
        format!("installed M3 properties snapshot is too large for JNI: {error}")
    })?;
    let snapshot_length = usize::try_from(snapshot_length).map_err(|error| {
        format!("installed M3 properties snapshot length is invalid for JNI: {error}")
    })?;
    java_vm
        .attach_current_thread(|environment| -> jni::errors::Result<()> {
            let address = environment.new_string(expected_bind_address)?;
            let digest = environment.new_string(server_properties_sha256)?;
            let path = environment.new_string(properties_path)?;
            let snapshot = environment.new_byte_array(snapshot_length)?;
            snapshot.set_region(environment, 0, &java_bytes)?;
            environment.call_static_method(
                bridge_class,
                jni_str!("authorizeM3PlayerSessionRuntime"),
                jni_sig!("(Ljava/lang/String;IZLjava/lang/String;Ljava/lang/String;[B)V"),
                &[
                    JValue::Object(&address),
                    JValue::Int(jint::from(expected_port)),
                    JValue::Bool(expected_online_mode),
                    JValue::Object(&digest),
                    JValue::Object(&path),
                    JValue::Object(&snapshot),
                ],
            )?;
            Ok(())
        })
        .map_err(|error| {
            format!("cannot install immutable M3 player-session authorization: {error}")
        })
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
            // The Java bridge has already retained the MinecraftServer and its
            // owner thread before it calls native code. Record that lifecycle
            // boundary before any reflective metadata lookup can fail, so an
            // error handler can still ask the captured server to stop.
            callbacks
                .server_lifecycle_observed
                .store(true, Ordering::Release);
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
                .and_then(|()| {
                    if callbacks.server_started.swap(true, Ordering::AcqRel) {
                        Err("Fabric server-started lifecycle callback was repeated".into())
                    } else {
                        // Fabric delivers SERVER_STARTED on the Minecraft server thread. Capture
                        // that thread only for the first accepted start; a repeated callback
                        // must not rebind the world-authority owner.
                        if let Some(gate) = callbacks.m3_tick_gate.as_ref() {
                            gate.capture_owner_thread();
                        }
                        callbacks.server_stopped.store(false, Ordering::Release);
                        callbacks
                            .server_stop_callback_complete
                            .store(false, Ordering::Release);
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

extern "system" fn phase4_server_starting<'local>(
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
            callbacks
                .server_lifecycle_observed
                .store(true, Ordering::Release);
            callbacks
                .server_stop_callback_complete
                .store(false, Ordering::Release);
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity));
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_m3_server_stopping<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("M3 Rust callback state is unavailable"),
                )?;
                return Ok(());
            };
            let started = !callbacks.m3_server_stopping_seen.swap(true, Ordering::AcqRel);
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
                .and_then(|()| {
                    if started
                        && callbacks.m3_tick_gate.is_some()
                        && callbacks.server_lifecycle_observed.load(Ordering::Acquire)
                        && !callbacks.server_stopped.load(Ordering::Acquire)
                    {
                        callbacks.start_m3_stop_budget();
                        println!("RS_FABRIC_M3_SERVER_STOPPING stop_deadline_seconds=30");
                        Ok(())
                    } else {
                        Err("M3 server-stopping callback was repeated or outside the captured lifecycle".into())
                    }
                });
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_m3_stopped_inventory_handoff<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
    encoded: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("M3 stop handoff has no callback state"),
                )?;
                return Ok(());
            };
            let outcome = (|| {
                let (class_name, identity) =
                    lifecycle_server_details(environment, &bridge, &server)?;
                callbacks.record_server(class_name, identity)?;
                let gate = callbacks
                    .m3_tick_gate
                    .as_ref()
                    .ok_or("M3 stop handoff has no tick coordinator")?;
                let encoded =
                    jstring_to_rust(environment, &encoded, "M3 stopped inventory receipt")?;
                let receipt =
                    crate::m3_world_commit::M3WorldCommitReceipt::decode_persisted(&encoded)?;
                if std::env::var("RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF").as_deref() != Ok("1")
                    || !callbacks.m3_server_stopping_seen.load(Ordering::Acquire)
                    || callbacks.server_stopped.load(Ordering::Acquire)
                    || callbacks.m3_stop_started_at.get().is_none_or(|start| {
                        start.elapsed() >= crate::m3_receipt_journal::WORLD_SAVE_DEADLINE
                    })
                    || gate.failure().is_some()
                    || gate.granted_ticks() != gate.acknowledged_ticks()
                    || gate.has_pending_request()
                    || gate.world_revision() != receipt.revision()
                    || gate.last_durable_world_commit_receipt().as_ref() != Some(&receipt)
                {
                    return Err(
                        "M3 stop handoff does not match the active durable world receipt".into(),
                    );
                }
                println!(
                    "RS_FABRIC_M3_STOPPED_INVENTORY_ARTIFACTS_VERIFIED world_id={} revision={}",
                    receipt.world_id(),
                    receipt.revision()
                );
                callbacks
                    .m3_stopped_inventory_receipt
                    .set(receipt)
                    .map_err(|_| "M3 stopped inventory handoff was repeated".to_owned())
            })();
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
                    if !callbacks.server_lifecycle_observed.load(Ordering::Acquire) {
                        Err("Fabric server-stopped lifecycle callback had no matching capture".into())
                    } else if callbacks.server_stopped.swap(true, Ordering::AcqRel) {
                        Err("Fabric server-stopped lifecycle callback was repeated".into())
                    } else {
                        callbacks.server_started.store(false, Ordering::Release);
                        let tick_gate_closed_cleanly = callbacks.m3_tick_gate.as_ref().is_none_or(|gate| {
                            let closed_cleanly = gate.close_after_server_stop();
                            let expected_world_time_finish_failure =
                                expected_rust_world_time_finish_failure_stop(
                                    callbacks.m3_rust_world_time_finish_failure_probe,
                                    callbacks.m3_rust_world_time_state_divergence_probe,
                                    gate.failure(),
                                    gate.granted_ticks(),
                                    gate.acknowledged_ticks(),
                                    gate.has_pending_request(),
                                );
                            closed_cleanly || expected_world_time_finish_failure
                        });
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
                        let mut cleanup_failures = Vec::new();
                        if let Err(error) = close {
                            cleanup_failures.push(error);
                        }
                        if !tick_gate_closed_cleanly {
                            cleanup_failures.push(
                                "M3 server stopped with an unanswered, unacknowledged, or failed tick permit"
                                    .to_string(),
                            );
                        }
                        if callbacks.phase7_probe && cleared != 0 {
                            cleanup_failures.push(format!(
                                "Phase 7 server shutdown had to clear {cleared} unreleased contamination object(s)"
                            ));
                        }
                        if callbacks.phase10_probe && cleared != 0 {
                            cleanup_failures.push(format!(
                                "Phase 10 server shutdown had to clear {cleared} unreleased contamination object(s)"
                            ));
                        }
                        if cleanup_failures.is_empty() {
                            Ok(())
                        } else {
                            Err(cleanup_failures.join("; "))
                        }
                    }
                });
            callbacks.server_stop_event_verified.store(outcome.is_ok(), Ordering::Release);
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase4_server_stop_callback_complete<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
    failure: JString<'local>,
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
            let stop_callback_started = callbacks.server_stopped.load(Ordering::Acquire);
            // Enter the pending terminal state before publishing a hook failure;
            // the owner loop must wait for the rest of Java and JNI cleanup.
            callbacks.server_started.store(false, Ordering::Release);
            callbacks.server_stopped.store(true, Ordering::Release);
            let reported_failure = match jstring_to_rust(
                environment,
                &failure,
                "Fabric server-stop callback failure",
            ) {
                Ok(failure) if !failure.is_empty() => {
                    callbacks.fail(format!("Fabric server-stop cleanup failed: {failure}"));
                    Some(failure)
                }
                Ok(_) => None,
                Err(error) => {
                    let message = format!("cannot read Fabric server-stop cleanup failure: {error}");
                    callbacks.fail(message.clone());
                    Some(message)
                }
            };
            let outcome = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
                .and_then(|()| {
                    if !stop_callback_started {
                        Err("Fabric bridge completed server-stop cleanup without the stopped callback".into())
                    } else if callbacks.server_stop_callback_complete.load(Ordering::Acquire) {
                        Err("Fabric server-stop completion callback was repeated".into())
                    } else {
                        Ok(())
                    }
                });
            if let Err(message) = &outcome {
                callbacks.fail(message.clone());
            }
            callbacks.server_stop_callback_verified.store(
                outcome.is_ok() && reported_failure.is_none(),
                Ordering::Release,
            );
            println!("RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE");
            callbacks
                .server_stop_callback_complete
                .store(true, Ordering::Release);
            if let Err(message) = outcome {
                throw_phase4_callback_error(environment, callbacks, message)?;
            }
            if let Some(message) = reported_failure {
                throw_phase4_callback_error(
                    environment,
                    callbacks,
                    format!("Fabric server-stop cleanup failed: {message}"),
                )?;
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

extern "system" fn m3_register_marker_position<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    x: jint,
    y: jint,
    z: jint,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks
                    .fail("M3 marker position arrived outside the live server lifecycle".into());
                return Ok(false);
            }
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 marker position arrived with no configured coordinator".into());
                return Ok(false);
            };
            match gate.register_marker_position(x, y, z) {
                Ok(()) => {
                    println!("RS_FABRIC_M3_MARKER_POSITION_REGISTERED x={x} y={y} z={z}");
                    Ok(true)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 marker position registration failed: {fault:?}"));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_request_tick<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_counter_before: jint,
    loaded_world_snapshot: JString<'local>,
    time_transform_evidence: JString<'local>,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(0);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 tick request arrived outside the live server lifecycle".into());
                return Ok(0);
            }
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 tick request arrived with no configured coordinator".into());
                return Ok(0);
            };
            let snapshot = match jstring_to_rust(
                environment,
                &loaded_world_snapshot,
                "M3 loaded-world snapshot",
            ) {
                Ok(snapshot) => snapshot,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(0);
                }
            };
            let time_transform_evidence = if time_transform_evidence.is_null() {
                String::new()
            } else {
                match jstring_to_rust(
                    environment,
                    &time_transform_evidence,
                    "M3 world-time transform evidence",
                ) {
                    Ok(evidence) => evidence,
                    Err(error) => {
                        callbacks.fail(error);
                        return Ok(0);
                    }
                }
            };
            let transform_evidence_verified =
                time_transform_evidence == M3_RUST_TIME_TRANSFORM_EVIDENCE_SHA256;
            let sequence = gate.request_and_wait_with_transform_evidence(
                tick_counter_before as u32,
                &snapshot,
                transform_evidence_verified,
            );
            if sequence.is_none() {
                if let Some(fault) = gate.failure() {
                    callbacks.fail(format!("M3 tick request rejected: {fault:?}"));
                }
            }
            Ok(sequence
                .and_then(|sequence| jlong::try_from(sequence).ok())
                .unwrap_or(0))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_tick<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 begin callback arrived with no configured coordinator".into());
                return Ok(false);
            };
            let admitted = !server.is_null()
                && sequence > 0
                && callbacks.server_started.load(Ordering::Acquire)
                && !callbacks.server_stopped.load(Ordering::Acquire)
                && gate.begin_tick(sequence as u64);
            if !admitted {
                callbacks
                    .fail("M3 tick permit could not be claimed at the Java tick boundary".into());
            }
            Ok(admitted)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_take_tick_transaction<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
) -> jni::objects::JString<'local> {
    unowned_env
        .with_env(
            |environment| -> jni::errors::Result<jni::objects::JString<'local>> {
                let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                    return environment.new_string("");
                };
                let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                    callbacks.fail(
                        "M3 transaction callback arrived with no configured coordinator".into(),
                    );
                    return environment.new_string("");
                };
                if server.is_null()
                    || sequence <= 0
                    || !callbacks.server_started.load(Ordering::Acquire)
                    || callbacks.server_stopped.load(Ordering::Acquire)
                {
                    callbacks.fail(
                        "M3 transaction callback arrived outside the live server lifecycle".into(),
                    );
                    return environment.new_string("");
                }
                let Some(bytes) = gate.take_started_transaction(sequence as u64) else {
                    callbacks.fail("M3 transaction was missing, stale, or already consumed".into());
                    return environment.new_string("");
                };
                let Ok(payload) = std::str::from_utf8(&bytes) else {
                    callbacks.fail("M3 transaction was not valid UTF-8".into());
                    return environment.new_string("");
                };
                environment.new_string(payload)
            },
        )
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_tick_idempotency_key<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
) -> jni::objects::JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jni::objects::JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 idempotency-key callback arrived with no configured coordinator".into());
                return environment.new_string("");
            };
            if server.is_null()
                || sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 idempotency-key callback arrived outside the live server lifecycle".into());
                return environment.new_string("");
            }
            match gate.active_transaction_idempotency_key(sequence as u64) {
                Some(idempotency_key) => environment.new_string(idempotency_key.to_string()),
                None => {
                    callbacks.fail(format!(
                        "M3 idempotency key requested without the active consumed permit: sequence={sequence}"
                    ));
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_acknowledge_tick<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    tick_counter_after: jint,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 acknowledgement arrived with no configured coordinator".into());
                return Ok(false);
            };
            let acknowledged = !server.is_null()
                && sequence > 0
                && callbacks.server_started.load(Ordering::Acquire)
                && !callbacks.server_stopped.load(Ordering::Acquire)
                && gate.acknowledge_tick(sequence as u64, tick_counter_after as u32);
            if !acknowledged {
                callbacks.fail(format!(
                    "M3 Java tick acknowledgement failed: sequence={sequence}, tick_after={tick_counter_after}, coordinator_failure={:?}",
                    gate.failure()
                ));
            }
            Ok(acknowledged)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_world_snapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    generation: jlong,
    action_receipt_version: jint,
    action_operation_sequence: jlong,
    action_idempotency_key: JString<'local>,
    action_start_packet_sequence: jint,
    action_completion_packet_sequence: jint,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    player_uuid: JString<'local>,
    dimension: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    block_id: JString<'local>,
    block_state_id: jint,
    inventory_receipt_version: jint,
    inventory_callback_id: JString<'local>,
    inventory_domain_id: JString<'local>,
    inventory_slot: jint,
    inventory_before_item_id: JString<'local>,
    inventory_before_count: jint,
    inventory_after_item_id: JString<'local>,
    inventory_after_count: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                println!(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=bridge_state reason=not_initialized sequence={sequence}"
                );
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 world snapshot arrived with no configured coordinator".into());
                println!(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=bridge_state reason=no_tick_gate sequence={sequence}"
                );
                return Ok(false);
            };
            if server.is_null()
                || sequence <= 0
                || generation <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                let reason = format!(
                    "M3 world snapshot arrived outside the live server lifecycle: sequence={sequence}, generation={generation}, server_null={}, server_started={}, server_stopped={}",
                    server.is_null(),
                    callbacks.server_started.load(Ordering::Acquire),
                    callbacks.server_stopped.load(Ordering::Acquire),
                );
                println!("RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=lifecycle {reason}");
                callbacks.fail(reason);
                return Ok(false);
            }
            let snapshot = (|| {
                let action_idempotency_key = jstring_to_rust(
                    environment,
                    &action_idempotency_key,
                    "M3 action receipt idempotency key",
                )?;
                let before_block_id = jstring_to_rust(
                    environment,
                    &before_block_id,
                    "M3 action receipt before block ID",
                )?;
                let inventory_callback_id = jstring_to_rust(
                    environment,
                    &inventory_callback_id,
                    "M3 inventory callback receipt callback ID",
                )?;
                let inventory_domain_id = jstring_to_rust(
                    environment,
                    &inventory_domain_id,
                    "M3 inventory callback receipt domain ID",
                )?;
                let inventory_before_item_id = jstring_to_rust(
                    environment,
                    &inventory_before_item_id,
                    "M3 inventory callback receipt before item ID",
                )?;
                let inventory_after_item_id = jstring_to_rust(
                    environment,
                    &inventory_after_item_id,
                    "M3 inventory callback receipt after item ID",
                )?;
                let action_idempotency_key = if action_idempotency_key.is_empty() {
                    Uuid::nil()
                } else {
                    let parsed = Uuid::parse_str(&action_idempotency_key).map_err(|error| {
                        format!("M3 action receipt idempotency key is invalid: {error}")
                    })?;
                    if parsed.is_nil() || parsed.to_string() != action_idempotency_key {
                        return Err("M3 action receipt idempotency key is not canonical".into());
                    }
                    parsed
                };
                let inventory_callback_receipt =
                    crate::m3_world_snapshot::M3PlayerInventoryCallbackReceipt::new_optional(
                        u32::try_from(inventory_receipt_version)
                            .map_err(|_| "M3 inventory receipt version is negative".to_string())?,
                        inventory_callback_id,
                        inventory_domain_id,
                        u8::try_from(inventory_slot)
                            .map_err(|_| "M3 inventory receipt slot is outside its byte bound".to_string())?,
                        inventory_before_item_id,
                        u8::try_from(inventory_before_count)
                            .map_err(|_| "M3 inventory before count is outside its byte bound".to_string())?,
                        inventory_after_item_id,
                        u8::try_from(inventory_after_count)
                            .map_err(|_| "M3 inventory after count is outside its byte bound".to_string())?,
                    )?;
                let player_action_receipt = crate::m3_world_snapshot::M3PlayerActionWorldReceipt::new_with_inventory_callback(
                    u32::try_from(action_receipt_version)
                        .map_err(|_| "M3 action receipt version is negative".to_string())?,
                    u64::try_from(action_operation_sequence)
                        .map_err(|_| "M3 action receipt sequence is negative".to_string())?,
                    action_idempotency_key,
                    u32::try_from(action_start_packet_sequence)
                        .map_err(|_| "M3 action start packet sequence is negative".to_string())?,
                    u32::try_from(action_completion_packet_sequence)
                        .map_err(|_| "M3 action completion packet sequence is negative".to_string())?,
                    before_block_id,
                    before_block_state_id,
                    inventory_callback_receipt,
                )?;
                let player_uuid = jstring_to_rust(environment, &player_uuid, "M3 snapshot player UUID")?;
                let dimension = jstring_to_rust(environment, &dimension, "M3 snapshot dimension")?;
                let block_id = jstring_to_rust(environment, &block_id, "M3 snapshot block ID")?;
                if !Uuid::parse_str(&player_uuid)
                    .ok()
                    .is_some_and(|uuid| !uuid.is_nil() && uuid.to_string() == player_uuid)
                {
                    return Err("M3 world snapshot player UUID is not canonical".to_string());
                }
                let player_uuid = Uuid::parse_str(&player_uuid)
                    .map_err(|error| format!("M3 world snapshot player UUID is invalid: {error}"))?;
                gate.record_world_snapshot(
                    sequence as u64,
                    generation as u64,
                    player_uuid,
                    dimension,
                    x,
                    y,
                    z,
                    block_id,
                    block_state_id,
                    player_action_receipt,
                )
                .map_err(|fault| format!("M3 world snapshot rejected: {fault:?}"))
            })();
            match snapshot {
                Ok(()) => {
                    let snapshot = gate
                        .last_world_snapshot()
                        .expect("recorded M3 world snapshot must be retained");
                    println!(
                        "RS_FABRIC_M3_WORLD_SNAPSHOT world_id={} epoch={} idempotency_key={} sequence={} generation={} player_uuid={} dimension={} position={},{},{} block={} state_id={} action_receipt={} inventory_callback_receipt={}",
                        snapshot.world_id(),
                        snapshot.epoch(),
                        snapshot.idempotency_key(),
                        snapshot.sequence(),
                        snapshot.session_generation(),
                        snapshot.player_uuid(),
                        snapshot.dimension(),
                        snapshot.position().0,
                        snapshot.position().1,
                        snapshot.position().2,
                        snapshot.block_id(),
                        snapshot.block_state_id(),
                        snapshot.player_action_receipt().map_or_else(
                            || "none".to_string(),
                            |receipt| format!(
                                "v{}:{}:{}:{}:{}:{}:{}:{}",
                                receipt.version(),
                                receipt.operation_sequence(),
                                receipt.idempotency_key(),
                                receipt.start_packet_sequence(),
                                receipt.completion_packet_sequence(),
                                receipt.before_block_id(),
                                receipt.before_block_state_id(),
                                snapshot.block_id(),
                            ),
                        ),
                        snapshot
                            .player_action_receipt()
                            .and_then(|receipt| receipt.inventory_callback_receipt())
                            .map_or_else(
                                || "none".to_string(),
                                |receipt| {
                                    format!(
                                        "v{}:{}:{}:{}:{}:{}:{}:{}",
                                        receipt.version(),
                                        receipt.callback_id(),
                                        receipt.domain_id(),
                                        receipt.slot(),
                                        receipt.before_item_id(),
                                        receipt.before_count(),
                                        receipt.after_item_id(),
                                        receipt.after_count(),
                                    )
                                },
                            ),
                    );
                    Ok(true)
                }
                Err(error) => {
                    println!("RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=record reason={error}");
                    callbacks.fail(error);
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_player_action_world_commit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    operation_sequence: jlong,
    idempotency_key: JString<'local>,
    generation: jlong,
    player_uuid: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    start_packet_sequence: jint,
    completion_packet_sequence: jint,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 player-action commit arrived with no tick gate".into());
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            if server.is_null()
                || tick_sequence <= 0
                || operation_sequence <= 0
                || generation <= 0
                || start_packet_sequence < 0
                || completion_packet_sequence <= start_packet_sequence
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 player-action commit arrived outside its valid server boundary".into());
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            }
            let identity = (|| {
                let idempotency_key = jstring_to_rust(
                    environment,
                    &idempotency_key,
                    "M3 player-action commit idempotency key",
                )?;
                let player_uuid =
                    jstring_to_rust(environment, &player_uuid, "M3 player-action commit UUID")?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 player-action {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 player-action {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&idempotency_key, "idempotency key")?,
                    parse_canonical_uuid(&player_uuid, "player UUID")?,
                ))
            })();
            let (idempotency_key, player_uuid) = match identity {
                Ok(identity) => identity,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
                }
            };
            match gate.begin_player_action_world_commit(
                tick_sequence as u64,
                operation_sequence as u64,
                idempotency_key,
                generation as u64,
                player_uuid,
                (x, y, z),
                start_packet_sequence as u32,
                completion_packet_sequence as u32,
            ) {
                Ok(revision) => {
                    println!(
                        "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence={} revision={} operation_sequence={} idempotency_key={} generation={} player_uuid={} position={x},{y},{z} start_packet_sequence={} completion_packet_sequence={}",
                        tick_sequence,
                        revision,
                        operation_sequence,
                        idempotency_key,
                        generation,
                        player_uuid,
                        start_packet_sequence,
                        completion_packet_sequence,
                    );
                    // M3TickGate bounds durable revisions to the positive Java-long range.
                    Ok(revision as jlong)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 player-action commit dispatch rejected: {fault:?}"));
                    Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_observe_player_action_start<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    world_id: JString<'local>,
    epoch: JString<'local>,
    operation_sequence: jlong,
    idempotency_key: JString<'local>,
    generation: jlong,
    player_uuid: JString<'local>,
    dimension: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    start_packet_sequence: jint,
    result_block_id: JString<'local>,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 Rust block baseline arrived with no tick gate".into());
                return Ok(false);
            };
            if server.is_null()
                || tick_sequence <= 0
                || operation_sequence <= 0
                || generation <= 0
                || start_packet_sequence < 0
                || before_block_state_id < 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 Rust block baseline arrived outside its valid server boundary".into(),
                );
                return Ok(false);
            }
            let observation = (|| {
                let world_id = jstring_to_rust(environment, &world_id, "M3 block world ID")?;
                let epoch = jstring_to_rust(environment, &epoch, "M3 block epoch")?;
                let idempotency_key =
                    jstring_to_rust(environment, &idempotency_key, "M3 block idempotency key")?;
                let player_uuid =
                    jstring_to_rust(environment, &player_uuid, "M3 block player UUID")?;
                let dimension = jstring_to_rust(environment, &dimension, "M3 block dimension")?;
                let result_block_id =
                    jstring_to_rust(environment, &result_block_id, "M3 block result ID")?;
                let before_block_id =
                    jstring_to_rust(environment, &before_block_id, "M3 block baseline ID")?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 player-action {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 player-action {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>(crate::m3_world_mutation::M3PlayerActionStartObservation {
                    world_id: parse_canonical_uuid(&world_id, "world ID")?,
                    epoch: parse_canonical_uuid(&epoch, "epoch")?,
                    operation_sequence: operation_sequence as u64,
                    idempotency_key: parse_canonical_uuid(&idempotency_key, "idempotency key")?,
                    session_generation: generation as u64,
                    player_uuid: parse_canonical_uuid(&player_uuid, "player UUID")?,
                    dimension,
                    position: (x, y, z),
                    start_packet_sequence: start_packet_sequence as u32,
                    result_block_id,
                    block_id: before_block_id,
                    block_state_id: before_block_state_id,
                })
            })();
            let observation = match observation {
                Ok(observation) => observation,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(false);
                }
            };
            match gate.observe_player_action_start(tick_sequence as u64, observation) {
                Ok(()) => Ok(true),
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust block baseline rejected: {fault:?}"));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_cancel_player_action_start<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    operation_sequence: jlong,
    idempotency_key: JString<'local>,
    generation: jlong,
    player_uuid: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    start_packet_sequence: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 Rust block cancellation arrived with no tick gate".into());
                return Ok(false);
            };
            if server.is_null()
                || tick_sequence <= 0
                || operation_sequence <= 0
                || generation <= 0
                || start_packet_sequence < 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 Rust block cancellation arrived outside its valid server boundary".into(),
                );
                return Ok(false);
            }
            let identity = (|| {
                let idempotency_key = jstring_to_rust(
                    environment,
                    &idempotency_key,
                    "M3 block cancellation idempotency key",
                )?;
                let player_uuid = jstring_to_rust(
                    environment,
                    &player_uuid,
                    "M3 block cancellation player UUID",
                )?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 player-action {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 player-action {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&idempotency_key, "idempotency key")?,
                    parse_canonical_uuid(&player_uuid, "player UUID")?,
                ))
            })();
            let (idempotency_key, player_uuid) = match identity {
                Ok(identity) => identity,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(false);
                }
            };
            match gate.cancel_player_action_start(
                tick_sequence as u64,
                operation_sequence as u64,
                idempotency_key,
                generation as u64,
                player_uuid,
                (x, y, z),
                start_packet_sequence as u32,
            ) {
                Ok(()) => Ok(true),
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust block cancellation rejected: {fault:?}"));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_rust_player_action_world_mutation<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    operation_sequence: jlong,
    idempotency_key: JString<'local>,
    generation: jlong,
    player_uuid: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    start_packet_sequence: jint,
    completion_packet_sequence: jint,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    result_block_state_id: jint,
    main_hand_empty: jboolean,
    off_hand_empty: jboolean,
    survival_mode: jboolean,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 Rust player-action mutation arrived with no tick gate".into());
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            if server.is_null()
                || tick_sequence <= 0
                || operation_sequence <= 0
                || generation <= 0
                || start_packet_sequence < 0
                || completion_packet_sequence <= start_packet_sequence
                || before_block_state_id < 0
                || !(0..=1_048_575).contains(&result_block_state_id)
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 Rust player-action mutation arrived outside its valid server boundary".into(),
                );
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            }
            let identity = (|| {
                let idempotency_key = jstring_to_rust(
                    environment,
                    &idempotency_key,
                    "M3 Rust mutation idempotency key",
                )?;
                let player_uuid =
                    jstring_to_rust(environment, &player_uuid, "M3 Rust mutation player UUID")?;
                let before_block_id = jstring_to_rust(
                    environment,
                    &before_block_id,
                    "M3 Rust mutation before block ID",
                )?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 player-action {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 player-action {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&idempotency_key, "idempotency key")?,
                    parse_canonical_uuid(&player_uuid, "player UUID")?,
                    before_block_id,
                ))
            })();
            let (idempotency_key, player_uuid, before_block_id) = match identity {
                Ok(identity) => identity,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
                }
            };
            match gate.begin_rust_player_action_world_mutation(
                tick_sequence as u64,
                operation_sequence as u64,
                idempotency_key,
                generation as u64,
                player_uuid,
                (x, y, z),
                start_packet_sequence as u32,
                completion_packet_sequence as u32,
                before_block_id,
                before_block_state_id,
                main_hand_empty,
                off_hand_empty,
                survival_mode,
                result_block_state_id as i32,
            ) {
                Ok(revision) => {
                    println!(
                        "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence={} revision={} operation_sequence={} idempotency_key={} generation={} player_uuid={} position={x},{y},{z} start_packet_sequence={} completion_packet_sequence={}",
                        tick_sequence,
                        revision,
                        operation_sequence,
                        idempotency_key,
                        generation,
                        player_uuid,
                        start_packet_sequence,
                        completion_packet_sequence,
                    );
                    let (result_block_id, writer) = if result_block_state_id == 0 {
                        ("minecraft:air", "vanilla-setter-adapter")
                    } else {
                        (
                            "minecraft:gold_block",
                            "vanilla-setter-plus-fabric-callback",
                        )
                    };
                    println!(
                        "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence={} revision={} operation_sequence={} idempotency_key={} generation={} player_uuid={} dimension=minecraft:overworld position={x},{y},{z} before=minecraft:glass intermediate_after=minecraft:air intermediate_state_id=0 after={} after_state_id={} writer={}",
                        tick_sequence,
                        revision,
                        operation_sequence,
                        idempotency_key,
                        generation,
                        player_uuid,
                        result_block_id,
                        result_block_state_id,
                        writer,
                    );
                    Ok(revision as jlong)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust player-action mutation rejected: {fault:?}"));
                    Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_rust_player_block_placement_world_mutation<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    operation_sequence: jlong,
    idempotency_key: JString<'local>,
    generation: jlong,
    player_uuid: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    packet_sequence: jint,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    main_hand_item_id: JString<'local>,
    main_hand_count: jint,
    off_hand_item_id: JString<'local>,
    off_hand_count: jint,
    result_block_state_id: jint,
    survival_mode: jboolean,
) -> jlong {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jlong> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 Rust placement arrived with no tick gate".into());
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            };
            if server.is_null()
                || tick_sequence <= 0
                || operation_sequence <= 0
                || generation <= 0
                || packet_sequence < 0
                || before_block_state_id != 0
                || !(0..=64).contains(&main_hand_count)
                || !(0..=64).contains(&off_hand_count)
                || !(0..=1_048_575).contains(&result_block_state_id)
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 Rust placement arrived outside its valid server boundary".into());
                return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
            }
            let identity = (|| {
                let idempotency_key = jstring_to_rust(
                    environment,
                    &idempotency_key,
                    "M3 placement idempotency key",
                )?;
                let player_uuid = jstring_to_rust(
                    environment,
                    &player_uuid,
                    "M3 placement player UUID",
                )?;
                let before_block_id = jstring_to_rust(
                    environment,
                    &before_block_id,
                    "M3 placement before block ID",
                )?;
                let main_hand_item_id = jstring_to_rust(
                    environment,
                    &main_hand_item_id,
                    "M3 placement main-hand item ID",
                )?;
                let off_hand_item_id = jstring_to_rust(
                    environment,
                    &off_hand_item_id,
                    "M3 placement off-hand item ID",
                )?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 placement {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 placement {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&idempotency_key, "idempotency key")?,
                    parse_canonical_uuid(&player_uuid, "player UUID")?,
                    before_block_id,
                    main_hand_item_id,
                    u8::try_from(main_hand_count)
                        .map_err(|_| "M3 placement main-hand count does not fit u8".to_owned())?,
                    off_hand_item_id,
                    u8::try_from(off_hand_count)
                        .map_err(|_| "M3 placement off-hand count does not fit u8".to_owned())?,
                ))
            })();
            let (
                idempotency_key,
                player_uuid,
                before_block_id,
                main_hand_item_id,
                main_hand_count,
                off_hand_item_id,
                off_hand_count,
            ) = match identity {
                Ok(identity) => identity,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR);
                }
            };
            match gate.begin_rust_player_block_placement_world_mutation(
                tick_sequence as u64,
                operation_sequence as u64,
                idempotency_key,
                generation as u64,
                player_uuid,
                (x, y, z),
                packet_sequence as u32,
                before_block_id,
                before_block_state_id,
                main_hand_item_id,
                main_hand_count,
                off_hand_item_id,
                off_hand_count,
                survival_mode,
                result_block_state_id,
            ) {
                Ok(revision) => {
                    println!(
                        "RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_WORLD_COMMIT_BEGUN tick_sequence={} revision={} operation_sequence={} idempotency_key={} generation={} player_uuid={} position={x},{y},{z} packet_sequence={}",
                        tick_sequence,
                        revision,
                        operation_sequence,
                        idempotency_key,
                        generation,
                        player_uuid,
                        packet_sequence,
                    );
                    println!(
                        "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence={} revision={} operation_sequence={} idempotency_key={} generation={} player_uuid={} dimension=minecraft:overworld position={x},{y},{z} before=minecraft:air intermediate_after=minecraft:air intermediate_state_id=0 after=minecraft:stone after_state_id={} writer=vanilla-interact-block",
                        tick_sequence,
                        revision,
                        operation_sequence,
                        idempotency_key,
                        generation,
                        player_uuid,
                        result_block_state_id,
                    );
                    Ok(revision as jlong)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust player placement rejected: {fault:?}"));
                    Ok(M3_PLAYER_ACTION_WORLD_COMMIT_ERROR)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_authorize_rust_player_action_world_write<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    world_id: JString<'local>,
    epoch: JString<'local>,
    dimension: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    after_block_id: JString<'local>,
    after_block_state_id: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 Rust world write arrived with no tick gate".into());
                return Ok(false);
            };
            if server.is_null()
                || tick_sequence <= 0
                || before_block_state_id < 0
                || after_block_state_id < 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 Rust world write arrived outside its valid server boundary".into());
                return Ok(false);
            }
            let identity = (|| {
                let world_id = jstring_to_rust(environment, &world_id, "M3 write world ID")?;
                let epoch = jstring_to_rust(environment, &epoch, "M3 write epoch")?;
                let dimension = jstring_to_rust(environment, &dimension, "M3 write dimension")?;
                let before_block_id =
                    jstring_to_rust(environment, &before_block_id, "M3 write before block ID")?;
                let after_block_id =
                    jstring_to_rust(environment, &after_block_id, "M3 write after block ID")?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 player-action {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 player-action {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&world_id, "world ID")?,
                    parse_canonical_uuid(&epoch, "epoch")?,
                    dimension,
                    before_block_id,
                    after_block_id,
                ))
            })();
            let (world_id, epoch, dimension, before_block_id, after_block_id) = match identity {
                Ok(identity) => identity,
                Err(error) => {
                    callbacks.fail(error);
                    return Ok(false);
                }
            };
            match gate.authorize_rust_player_action_world_write(
                tick_sequence as u64,
                world_id,
                epoch,
                &dimension,
                (x, y, z),
                &before_block_id,
                before_block_state_id,
                &after_block_id,
                after_block_state_id,
            ) {
                Ok(()) => {
                    println!(
                        "RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence={} world_id={} epoch={} dimension={} position={x},{y},{z} before={} state_id={} after={} state_id={} one_shot=true",
                        tick_sequence,
                        world_id,
                        epoch,
                        dimension,
                        before_block_id,
                        before_block_state_id,
                        after_block_id,
                        after_block_state_id,
                    );
                    Ok(true)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust world write rejected: {fault:?}"));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_authorize_rust_player_action_callback_world_write<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    tick_sequence: jlong,
    world_id: JString<'local>,
    epoch: JString<'local>,
    dimension: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    callback_id: JString<'local>,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    after_block_id: JString<'local>,
    after_block_state_id: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 Rust callback world write arrived with no tick gate".into(),
                );
                return Ok(false);
            };
            if server.is_null()
                || tick_sequence <= 0
                || before_block_state_id < 0
                || after_block_state_id <= 0
                || after_block_state_id > 1_048_575
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 Rust callback world write arrived outside its valid server boundary".into(),
                );
                return Ok(false);
            }
            let identity = (|| {
                let world_id = jstring_to_rust(environment, &world_id, "M3 callback write world ID")?;
                let epoch = jstring_to_rust(environment, &epoch, "M3 callback write epoch")?;
                let dimension =
                    jstring_to_rust(environment, &dimension, "M3 callback write dimension")?;
                let callback_id =
                    jstring_to_rust(environment, &callback_id, "M3 callback write identity")?;
                let before_block_id = jstring_to_rust(
                    environment,
                    &before_block_id,
                    "M3 callback write before block ID",
                )?;
                let after_block_id = jstring_to_rust(
                    environment,
                    &after_block_id,
                    "M3 callback write after block ID",
                )?;
                let parse_canonical_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
                    let parsed = Uuid::parse_str(value)
                        .map_err(|error| format!("M3 callback write {field} is invalid: {error}"))?;
                    if parsed.is_nil() || parsed.to_string() != value {
                        return Err(format!("M3 callback write {field} is not canonical"));
                    }
                    Ok(parsed)
                };
                Ok::<_, String>((
                    parse_canonical_uuid(&world_id, "world ID")?,
                    parse_canonical_uuid(&epoch, "epoch")?,
                    dimension,
                    callback_id,
                    before_block_id,
                    after_block_id,
                ))
            })();
            let (world_id, epoch, dimension, callback_id, before_block_id, after_block_id) =
                match identity {
                    Ok(identity) => identity,
                    Err(error) => {
                        callbacks.fail(error);
                        return Ok(false);
                    }
                };
            match gate.authorize_rust_player_action_callback_world_write(
                tick_sequence as u64,
                world_id,
                epoch,
                &dimension,
                (x, y, z),
                &callback_id,
                &before_block_id,
                before_block_state_id,
                &after_block_id,
                after_block_state_id,
            ) {
                Ok(()) => {
                    println!(
                        concat!(
                            "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence={} world_id={} epoch={} ",
                            "dimension={} position={},{},{} callback={} before={} state_id={} ",
                            "after={} state_id={} one_shot=true"
                        ),
                        tick_sequence,
                        world_id,
                        epoch,
                        dimension,
                        x,
                        y,
                        z,
                        callback_id,
                        before_block_id,
                        before_block_state_id,
                        after_block_id,
                        after_block_state_id,
                    );
                    Ok(true)
                }
                Err(fault) => {
                    callbacks.fail(format!("M3 Rust callback world write rejected: {fault:?}"));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_world_commit_receipt<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    revision: jlong,
    dimension: JString<'local>,
    x: jint,
    y: jint,
    z: jint,
    before_block_id: JString<'local>,
    before_block_state_id: jint,
    after_block_id: JString<'local>,
    after_block_state_id: jint,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 world commit receipt arrived with no configured coordinator".into());
                return Ok(false);
            };
            if server.is_null()
                || sequence <= 0
                || revision <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world commit receipt arrived outside the live server lifecycle".into(),
                );
                return Ok(false);
            }
            let receipt = (|| {
                let dimension = jstring_to_rust(environment, &dimension, "M3 commit dimension")?;
                let before_block_id =
                    jstring_to_rust(environment, &before_block_id, "M3 commit before block ID")?;
                let after_block_id =
                    jstring_to_rust(environment, &after_block_id, "M3 commit after block ID")?;
                gate.record_world_commit_receipt(
                    sequence as u64,
                    revision as u64,
                    dimension,
                    x,
                    y,
                    z,
                    before_block_id,
                    before_block_state_id,
                    after_block_id,
                    after_block_state_id,
                )
                .map_err(|fault| format!("M3 world commit receipt rejected: {fault:?}"))
            })();
            match receipt {
                Ok(()) => {
                    if sequence == 1
                        || sequence % 100 == 0
                        || std::env::var("RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT").as_deref()
                            == Ok("1")
                    {
                        println!(
                            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ACCEPTED sequence={sequence} revision={revision} live_applied=true durable=false"
                        );
                    }
                    Ok(true)
                }
                Err(error) => {
                    callbacks.fail(error);
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_restore_world_commit_baseline<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_receipt: JString<'local>,
    java_owned: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 durable baseline arrived with no configured coordinator".into());
                return Ok(false);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks
                    .fail("M3 durable baseline arrived outside the live server lifecycle".into());
                return Ok(false);
            }
            let restored = (|| {
                let encoded =
                    jstring_to_rust(environment, &encoded_receipt, "M3 durable baseline")?;
                let receipt =
                    crate::m3_world_commit::M3WorldCommitReceipt::decode_persisted(&encoded)?;
                if java_owned != JNI_FALSE {
                    gate.restore_java_owned_world_commit_baseline(receipt)
                } else {
                    gate.restore_world_commit_baseline(receipt)
                }
                .map_err(|fault| format!("M3 durable baseline rejected: {fault:?}"))
            })();
            match restored {
                Ok(()) => {
                    println!(
                        "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision={}",
                        gate.durable_world_revision()
                    );
                    Ok(true)
                }
                Err(error) => {
                    callbacks.fail(error);
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_restore_world_authority_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_checkpoint: JString<'local>,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 world authority checkpoint arrived with no configured coordinator".into());
                return Ok(false);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world authority checkpoint arrived outside the live server lifecycle".into(),
                );
                return Ok(false);
            }
            let restored = (|| {
                let encoded = jstring_to_rust(
                    environment,
                    &encoded_checkpoint,
                    "M3 world authority checkpoint",
                )?;
                let checkpoint =
                    crate::m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint::decode_persisted(
                        &encoded,
                    )?;
                let checkpoint_revision = checkpoint.world_revision();
                let cell_count = checkpoint.cells().len();
                let byte_len = encoded.len();
                gate.restore_world_authority_checkpoint(&encoded)
                    .map_err(|fault| format!("M3 world authority checkpoint rejected: {fault:?}"))?;
                Ok((checkpoint_revision, cell_count, byte_len))
            })();
            match restored {
                Ok((revision, cell_count, byte_len)) => {
                    println!(
                        "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED revision={revision} cells={cell_count} bytes={byte_len} complete=true"
                    );
                    Ok(true)
                }
                Err(error) => {
                    callbacks.fail(error);
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_encode_world_authority_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_receipt: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 world authority checkpoint requested with no configured coordinator".into(),
                );
                return environment.new_string("");
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world authority checkpoint requested outside the live server lifecycle"
                        .into(),
                );
                return environment.new_string("");
            }
            let encoded = (|| {
                let encoded =
                    jstring_to_rust(environment, &encoded_receipt, "M3 checkpoint receipt")?;
                let receipt =
                    crate::m3_world_commit::M3WorldCommitReceipt::decode_persisted(&encoded)?;
                let checkpoint = gate
                    .encode_world_authority_checkpoint(&receipt)
                    .map_err(|fault| {
                        format!("M3 world authority checkpoint encode rejected: {fault:?}")
                    })?;
                let decoded =
                    crate::m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint::decode_persisted(
                        &checkpoint,
                    )?;
                println!(
                    "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED revision={} cells={} bytes={}",
                    decoded.world_revision(),
                    decoded.cells().len(),
                    checkpoint.len()
                );
                Ok(checkpoint)
            })();
            match encoded {
                Ok(checkpoint) => environment.new_string(checkpoint),
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_reconstruct_initial_world_authority_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_receipt: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 initial world authority checkpoint requested with no configured coordinator"
                        .into(),
                );
                return environment.new_string("");
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 initial world authority checkpoint requested outside the live server lifecycle"
                        .into(),
                );
                return environment.new_string("");
            }
            let encoded = (|| {
                let encoded =
                    jstring_to_rust(environment, &encoded_receipt, "M3 initial checkpoint receipt")?;
                let receipt =
                    crate::m3_world_commit::M3WorldCommitReceipt::decode_persisted(&encoded)?;
                let checkpoint = gate
                    .reconstruct_initial_world_authority_checkpoint(&receipt)
                    .map_err(|fault| {
                        format!("M3 initial world authority checkpoint rejected: {fault:?}")
                    })?;
                let decoded =
                    crate::m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint::decode_persisted(
                        &checkpoint,
                    )?;
                println!(
                    "RS_FABRIC_M3_WORLD_AUTHORITY_INITIAL_CHECKPOINT_RECONSTRUCTED revision={} cells={} bytes={}",
                    decoded.world_revision(),
                    decoded.cells().len(),
                    checkpoint.len()
                );
                Ok(checkpoint)
            })();
            match encoded {
                Ok(checkpoint) => environment.new_string(checkpoint),
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_describe_world_authority_checkpoint_cells<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_checkpoint: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            if EMBEDDED_WORLD_AUTHORITY.get().is_none()
                || server.is_null()
                || !callbacks.server_lifecycle_observed.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world authority checkpoint cells requested outside the embedded server lifecycle"
                        .into(),
                );
                return environment.new_string("");
            }
            let described = (|| {
                let encoded = jstring_to_rust(
                    environment,
                    &encoded_checkpoint,
                    "M3 world authority checkpoint cells",
                )?;
                let checkpoint =
                    crate::m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint::decode_persisted(
                        &encoded,
                    )?;
                if !checkpoint.is_complete() {
                    return Err("M3 world authority checkpoint cells are incomplete".into());
                }
                let rows = checkpoint
                    .cells()
                    .iter()
                    .map(|cell| {
                        format!(
                            "{}|{}|{}|{}|{}|{}",
                            cell.dimension,
                            cell.position.0,
                            cell.position.1,
                            cell.position.2,
                            cell.block_id,
                            cell.block_state_id
                        )
                    })
                    .collect::<Vec<_>>()
                    .join("\n");
                Ok(rows)
            })();
            match described {
                Ok(rows) => environment.new_string(rows),
                Err(error) => {
                    // During SERVER_STARTING Java owns the fail-closed decision and will report
                    // the single startup failure through nativeRejectM3StartupWorldIdentity.
                    // Once the server is live, a decode failure is a runtime authority failure.
                    if callbacks.server_started.load(Ordering::Acquire) {
                        callbacks.fail(error);
                    }
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_repeat_java_transfer<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
) -> jint {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jint> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(-1);
            };
            if server.is_null()
                || EMBEDDED_WORLD_AUTHORITY.get().is_none()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                return Ok(-1);
            }
            Ok(callbacks
                .m3_tick_gate
                .as_ref()
                .and_then(M3TickGate::begin_repeat_action_java_transfer)
                .map_or(-1, i32::from))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_fail_repeat_java_transfer<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
) {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<()> {
            if let Some(callbacks) = PHASE4_CALLBACK_STATE.get() {
                if !server.is_null() {
                    callbacks.fail("M3 in-process Java ownership transfer failed".into());
                }
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_invalidate_world_authority_checkpoint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            if server.is_null()
                || EMBEDDED_WORLD_AUTHORITY.get().is_none()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world authority invalidation arrived outside the live server lifecycle"
                        .into(),
                );
                return Ok(false);
            }
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                // The ungated embedded Java launch never created a Rust M3 cell map.
                // The caller has already forced and read back Java ownership in the
                // persistent participant, so there is no in-memory map to invalidate.
                println!(
                    "RS_FABRIC_M3_WORLD_AUTHORITY_INVALIDATED owner=java reason=no-rust-map"
                );
                return Ok(true);
            };
            match gate.invalidate_world_authority_before_java_write() {
                Ok(()) => {
                    println!(
                        "RS_FABRIC_M3_WORLD_AUTHORITY_INVALIDATED owner=java reason=java-owner-transfer"
                    );
                    Ok(true)
                }
                Err(fault) => {
                    callbacks.fail(format!(
                        "M3 world authority invalidation was rejected: {fault:?}"
                    ));
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_can_discard_world_authority_checkpoint_at_startup<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                return Ok(false);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                return Ok(false);
            }
            Ok(gate.can_discard_unrestored_world_authority_checkpoint_at_startup() as jboolean)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_world_id<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(world_authority) = EMBEDDED_WORLD_AUTHORITY.get() else {
                return environment.new_string("");
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                return environment.new_string("");
            }
            environment.new_string(world_authority.world_id().to_string())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_startup_world_id<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(world_authority) = EMBEDDED_WORLD_AUTHORITY.get() else {
                return environment.new_string("");
            };
            if server.is_null()
                || !callbacks.server_lifecycle_observed.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                return environment.new_string("");
            }
            if let Err(message) = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
            {
                throw_phase4_callback_error(environment, callbacks, message)?;
                return environment.new_string("");
            }
            environment.new_string(world_authority.world_id().to_string())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_reject_startup_world_identity<'local>(
    mut unowned_env: EnvUnowned<'local>,
    bridge: JClass<'local>,
    server: JObject<'local>,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            if EMBEDDED_WORLD_AUTHORITY.get().is_none()
                || server.is_null()
                || !callbacks.server_lifecycle_observed.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 startup identity rejection arrived outside the captured startup lifecycle"
                        .into(),
                );
                return Ok(false);
            }
            if let Err(message) = lifecycle_server_details(environment, &bridge, &server)
                .and_then(|(class_name, identity)| callbacks.record_server(class_name, identity))
            {
                callbacks.fail(format!(
                    "M3 startup identity rejection could not verify its server: {message}"
                ));
                return Ok(false);
            }
            let recorded = callbacks.defer_startup_rejection(
                "M3 persisted startup identity or live-world authority reconciliation failed before the first tick"
                    .into(),
            );
            if recorded {
                callbacks.server_stop_requested.store(true, Ordering::Release);
                println!(
                    "RS_FABRIC_M3_STARTUP_REJECTION_DEFERRED until_shutdown_callbacks_complete=true stop_requested=true"
                );
            }
            Ok(recorded)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_finalize_startup_rejection<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            if !callbacks
                .server_stop_callback_complete
                .load(Ordering::Acquire)
            {
                return Ok(false);
            }
            if !callbacks.finalize_deferred_startup_rejection() {
                return Ok(false);
            }
            println!(
                "RS_FABRIC_M3_STARTUP_REJECTION_FINALIZED after_shutdown_callbacks_complete=true"
            );
            Ok(true)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_world_durable_receipt<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_receipt: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 durable receipt arrived with no configured coordinator".into());
                return environment.new_string("");
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 durable receipt arrived outside the live server lifecycle".into());
                return environment.new_string("");
            }
            use crate::m3_tick_gate::DurableReceiptOutcome;
            let durable = (|| {
                let encoded = jstring_to_rust(environment, &encoded_receipt, "M3 durable receipt")?;
                let receipt = crate::m3_world_commit::M3WorldCommitReceipt::decode_persisted(&encoded)?;
                let revision = receipt.revision();
                let sequence = receipt.sequence();
                let outcome = gate.record_world_durable_receipt(receipt)
                    .map_err(|fault| format!("M3 durable receipt rejected: {fault:?}"))?;
                Ok((sequence, revision, outcome, encoded))
            })();
            match durable {
                Ok((sequence, revision, DurableReceiptOutcome::Accepted, encoded)) => {
                    println!(
                        "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence={sequence} revision={revision} durable_revision={}",
                        gate.durable_world_revision()
                    );
                    environment.new_string(format!("RSFM3ACK|1|accepted|{encoded}"))
                }
                Ok((sequence, revision, DurableReceiptOutcome::Replayed(original), _)) => {
                    println!("RS_FABRIC_M3_WORLD_COMMIT_DURABLE_REPLAYED sequence={sequence} revision={revision}");
                    environment.new_string(format!("RSFM3ACK|1|replayed|{original}"))
                }
                Ok((_, revision, DurableReceiptOutcome::SnapshotRefreshRequired { current_revision }, _)) => {
                    println!("RS_FABRIC_M3_WORLD_COMMIT_ALREADY_COMMITTED revision={revision} current_revision={current_revision} snapshot_refresh_required=true");
                    callbacks.fail("M3 durable receipt requires a world snapshot refresh before admission".into());
                    environment.new_string(format!("RSFM3ACK|1|refresh|{current_revision}"))
                }
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_playerdata_readback<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_receipt: JString<'local>,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 playerdata readback arrived with no configured coordinator".into());
                return Ok(false);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail("M3 playerdata readback arrived outside the live server lifecycle".into());
                return Ok(false);
            }
            let readback = (|| {
                let encoded = jstring_to_rust(
                    environment,
                    &encoded_receipt,
                    "M3 playerdata readback receipt",
                )?;
                let reject_receipt =
                    std::env::var("RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT").ok();
                let encoded = if reject_receipt.as_deref() == Some("operation-sequence") {
                    let original = crate::m3_playerdata::M3PlayerDataReadbackReceipt::decode(&encoded)?;
                    let expected_operation_sequence = original.operation_sequence();
                    let received_operation_sequence = expected_operation_sequence
                        .checked_add(1)
                        .ok_or_else(|| "M3 playerdata receipt rejection probe sequence overflowed".to_string())?;
                    let mut fields: Vec<String> = encoded.split('|').map(str::to_owned).collect();
                    if fields.len() != 22 {
                        return Err("M3 playerdata receipt rejection probe received a malformed receipt".into());
                    }
                    fields[5] = received_operation_sequence.to_string();
                    println!(
                        "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED sequence={} expected_operation_sequence={} received_operation_sequence={} mutation=operation-sequence",
                        original.tick_sequence(),
                        expected_operation_sequence,
                        received_operation_sequence,
                    );
                    fields.join("|")
                } else if reject_receipt.is_some() {
                    return Err("M3 playerdata receipt rejection probe has an unsupported mode".into());
                } else {
                    encoded
                };
                let receipt = crate::m3_playerdata::M3PlayerDataReadbackReceipt::decode(&encoded)?;
                let sequence = receipt.tick_sequence();
                let operation_sequence = receipt.operation_sequence();
                let generation = receipt.session_generation();
                let player_uuid = receipt.player_uuid();
                let file_bytes = receipt.file_bytes();
                let sha256 = receipt.sha256().to_owned();
                gate.record_playerdata_readback_receipt(receipt)
                    .map_err(|fault| format!("M3 playerdata readback receipt rejected: {fault:?}"))?;
                Ok((sequence, operation_sequence, generation, player_uuid, file_bytes, sha256))
            })();
            match readback {
                Ok((sequence, operation_sequence, generation, player_uuid, file_bytes, sha256)) => {
                    println!(
                        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence={sequence} operation_sequence={operation_sequence} generation={generation} player_uuid={player_uuid} file_bytes={file_bytes} sha256={sha256} file_force=true directory_force=true exact_readback=true"
                    );
                    Ok(true)
                }
                Err(error) => {
                    if std::env::var_os("RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT").is_some() {
                        println!(
                            "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true error={error}"
                        );
                    }
                    callbacks.fail(error);
                    Ok(false)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_begin_world_time_tick<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    dimension: JString<'local>,
    current_game_time: jlong,
    current_day_time: jlong,
    should_tick_time: jboolean,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 world-time begin arrived with no configured coordinator".into());
                return environment.new_string("");
            };
            if server.is_null()
                || sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks
                    .fail("M3 world-time begin arrived outside the live server lifecycle".into());
                return environment.new_string("");
            }
            let transaction = (|| {
                let dimension =
                    jstring_to_rust(environment, &dimension, "M3 world-time dimension")?;
                gate.begin_world_time_tick(
                    sequence as u64,
                    dimension,
                    current_game_time,
                    current_day_time,
                    should_tick_time,
                )
                .map_err(|fault| format!("M3 world-time begin rejected: {fault:?}"))
            })();
            match transaction {
                Ok(transaction) => environment.new_string(transaction.encode()),
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_authorize_world_time_callback_write<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    world_id: JString<'local>,
    epoch: JString<'local>,
    sequence: jlong,
    operation_sequence: jlong,
    dimension: JString<'local>,
    callback_id: JString<'local>,
    field: JString<'local>,
    current_game_time: jlong,
    current_day_time: jlong,
    requested_value: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 world-time callback authorization arrived with no configured coordinator"
                        .into(),
                );
                return environment.new_string("");
            };
            if server.is_null()
                || sequence <= 0
                || operation_sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world-time callback authorization arrived outside the live server lifecycle"
                        .into(),
                );
                return environment.new_string("");
            }
            let transaction = (|| {
                let world_id = jstring_to_rust(environment, &world_id, "M3 callback world ID")?;
                let world_id = Uuid::parse_str(&world_id)
                    .map_err(|error| format!("M3 callback world ID is invalid: {error}"))?;
                let epoch = jstring_to_rust(environment, &epoch, "M3 callback epoch")?;
                let epoch = Uuid::parse_str(&epoch)
                    .map_err(|error| format!("M3 callback epoch is invalid: {error}"))?;
                let dimension = jstring_to_rust(environment, &dimension, "M3 callback dimension")?;
                let callback_id =
                    jstring_to_rust(environment, &callback_id, "M3 callback identifier")?;
                let field = jstring_to_rust(environment, &field, "M3 callback field")?;
                let field = M3WorldTimeField::parse(&field)?;
                gate.authorize_world_time_callback_write(
                    world_id,
                    epoch,
                    sequence as u64,
                    operation_sequence as u64,
                    dimension,
                    callback_id,
                    field,
                    current_game_time,
                    current_day_time,
                    requested_value,
                )
                .map_err(|fault| {
                    format!("M3 world-time callback authorization rejected: {fault:?}")
                })
            })();
            match transaction {
                Ok(Some(transaction)) => environment.new_string(transaction.encode()),
                Ok(None) => environment.new_string(""),
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_world_time_callback_write<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    encoded_transaction: JString<'local>,
    observed_value: jlong,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(JNI_FALSE);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 world-time callback receipt arrived with no configured coordinator".into(),
                );
                return Ok(JNI_FALSE);
            };
            if server.is_null()
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world-time callback receipt arrived outside the live server lifecycle"
                        .into(),
                );
                return Ok(JNI_FALSE);
            }
            let receipt = (|| {
                let encoded = jstring_to_rust(environment, &encoded_transaction, "M3 callback receipt")?;
                let transaction = M3WorldTimeCallbackTransaction::decode(&encoded)?;
                gate.record_world_time_callback_write(transaction.clone(), observed_value)
                    .map_err(|fault| format!("M3 world-time callback receipt rejected: {fault:?}"))?;
                Ok(transaction)
            })();
            match receipt {
                Ok(transaction) => {
                    println!(
                        "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_ACCEPTED sequence={} operation={} dimension={} callback_id={} field={:?} before={} after={} idempotency_key={}",
                        transaction.sequence(),
                        transaction.operation_sequence(),
                        transaction.dimension(),
                        transaction.callback_id().as_str(),
                        transaction.field(),
                        transaction.before(),
                        transaction.after(),
                        transaction.idempotency_key()
                    );
                    Ok(JNI_TRUE)
                }
                Err(error) => {
                    callbacks.fail(error);
                    Ok(JNI_FALSE)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_finish_world_time_tick<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    dimension: JString<'local>,
    current_game_time: jlong,
    current_day_time: jlong,
    do_daylight_cycle: jboolean,
) -> JString<'local> {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<JString<'local>> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return environment.new_string("");
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks
                    .fail("M3 world-time finish arrived with no configured coordinator".into());
                return environment.new_string("");
            };
            if server.is_null()
                || sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks
                    .fail("M3 world-time finish arrived outside the live server lifecycle".into());
                return environment.new_string("");
            }
            let transaction = (|| {
                let dimension =
                    jstring_to_rust(environment, &dimension, "M3 world-time dimension")?;
                gate.finish_world_time_tick(
                    sequence as u64,
                    dimension,
                    current_game_time,
                    current_day_time,
                    do_daylight_cycle,
                )
                .map_err(|fault| format!("M3 world-time finish rejected: {fault:?}"))
            })();
            match transaction {
                Ok(transaction) => environment.new_string(transaction.encode()),
                Err(error) => {
                    callbacks.fail(error);
                    environment.new_string("")
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_validate_world_time_state<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    dimension: JString<'local>,
    observed_game_time: jlong,
    observed_day_time: jlong,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(JNI_FALSE);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail(
                    "M3 world-time state validation arrived with no configured coordinator".into(),
                );
                return Ok(JNI_FALSE);
            };
            if server.is_null()
                || sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world-time state validation arrived outside the live server lifecycle"
                        .into(),
                );
                return Ok(JNI_FALSE);
            }
            let result = (|| {
                let dimension =
                    jstring_to_rust(environment, &dimension, "M3 world-time state dimension")?;
                gate.validate_world_time_state(
                    sequence as u64,
                    dimension,
                    observed_game_time,
                    observed_day_time,
                )
                .map_err(|fault| format!("M3 world-time state validation rejected: {fault:?}"))
            })();
            match result {
                Ok(()) => Ok(JNI_TRUE),
                Err(error) => {
                    callbacks.fail(error);
                    Ok(JNI_FALSE)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn m3_record_world_time_commit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    server: JObject<'local>,
    sequence: jlong,
    dimension: JString<'local>,
    phase: JString<'local>,
    observed_value: jlong,
) -> jboolean {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<jboolean> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                return Ok(false);
            };
            let Some(gate) = callbacks.m3_tick_gate.as_ref() else {
                callbacks.fail("M3 world-time commit arrived with no configured coordinator".into());
                return Ok(false);
            };
            if server.is_null()
                || sequence <= 0
                || !callbacks.server_started.load(Ordering::Acquire)
                || callbacks.server_stopped.load(Ordering::Acquire)
            {
                callbacks.fail(
                    "M3 world-time commit arrived outside the live server lifecycle".into(),
                );
                return Ok(false);
            }
            let receipt = (|| {
                let dimension =
                    jstring_to_rust(environment, &dimension, "M3 world-time commit dimension")?;
                let phase = jstring_to_rust(environment, &phase, "M3 world-time commit phase")?;
                let phase = M3WorldTimePhase::parse(&phase)?;
                gate.record_world_time_commit(
                    sequence as u64,
                    dimension,
                    phase,
                    observed_value,
                )
                .map_err(|fault| format!("M3 world-time commit rejected: {fault:?}"))?;
                Ok(phase)
            })();
            match receipt {
                Ok(phase) => {
                    if sequence == 1 || sequence % 100 == 0 {
                        println!(
                            "RS_FABRIC_M3_WORLD_TIME_COMMIT_ACCEPTED sequence={sequence} phase={phase:?} observed_value={observed_value}"
                        );
                    }
                    Ok(true)
                }
                Err(error) => {
                    callbacks.fail(error);
                    Ok(false)
                }
            }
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

extern "system" fn phase8_promotion_saved_state<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    sequence: jlong,
    mod_state: JString<'local>,
    player_uuid: JString<'local>,
    diamond_count: jint,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 8 promotion callback state is unavailable"),
                )?;
                return Ok(());
            };
            let saved_state = (|| -> Result<Phase8PromotionSavedState, String> {
                if sequence < 1 || diamond_count < 0 {
                    return Err("Phase 8 save proof contains a negative or zero value".into());
                }
                Ok(Phase8PromotionSavedState {
                    rust_event_sequence: sequence as u64,
                    mod_state: jstring_to_rust(environment, &mod_state, "saved Mod state")?,
                    player_uuid: jstring_to_rust(environment, &player_uuid, "saved player UUID")?,
                    diamond_count,
                })
            })();
            match saved_state.and_then(|saved| callbacks.record_phase8_promotion_saved_state(saved))
            {
                Ok(()) => {}
                Err(error) => {
                    let _ = callbacks.record_phase8_promotion_save_failure(error);
                }
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

extern "system" fn phase8_promotion_save_failed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _bridge: JClass<'local>,
    message: JString<'local>,
) {
    unowned_env
        .with_env(|environment| -> jni::errors::Result<()> {
            let Some(callbacks) = PHASE4_CALLBACK_STATE.get() else {
                environment.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new("Phase 8 promotion callback state is unavailable"),
                )?;
                return Ok(());
            };
            let failure = jstring_to_rust(environment, &message, "promotion save failure")
                .unwrap_or_else(|error| error);
            let _ = callbacks.record_phase8_promotion_save_failure(failure);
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
mod m3_player_persistence_probe_tests {
    use super::m3_player_persistence_jvm_options;

    #[test]
    fn persistence_probe_options_are_opt_in_and_require_mode_specific_inputs() {
        assert_eq!(
            m3_player_persistence_jvm_options(None, None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_player_persistence_jvm_options(Some("seed"), None).unwrap(),
            ["-Drsfabric.m3.playerPersistenceProbe=seed"]
        );
        assert_eq!(
            m3_player_persistence_jvm_options(Some("reload"), Some("-206,80,388")).unwrap(),
            [
                "-Drsfabric.m3.playerPersistenceProbe=reload",
                "-Drsfabric.m3.playerPersistencePosition=-206,80,388"
            ]
        );
        assert_eq!(
            m3_player_persistence_jvm_options(Some("verify-empty"), None).unwrap(),
            ["-Drsfabric.m3.playerPersistenceProbe=verify-empty"]
        );
        assert_eq!(
            m3_player_persistence_jvm_options(Some("verify-stone"), None).unwrap(),
            ["-Drsfabric.m3.playerPersistenceProbe=verify-stone"]
        );
        assert!(m3_player_persistence_jvm_options(None, Some("0,80,0")).is_err());
        assert!(m3_player_persistence_jvm_options(Some("seed"), Some("0,80,0")).is_err());
        assert!(m3_player_persistence_jvm_options(Some("reload"), None).is_err());
        assert!(m3_player_persistence_jvm_options(Some("verify-empty"), Some("0,80,0")).is_err());
        assert!(m3_player_persistence_jvm_options(Some("verify-stone"), Some("0,80,0")).is_err());
        assert!(m3_player_persistence_jvm_options(Some("unknown"), None).is_err());
    }

    #[test]
    fn persistence_reload_position_must_be_an_exact_in_bounds_triplet() {
        for position in [
            "0,80",
            "0,80,0,1",
            "0,not-a-number,0",
            "30000001,80,0",
            "-2147483648,80,0",
            "2147483647,80,0",
            "0,80,-2147483648",
            "0,80,2147483647",
            "0,320,0",
            "0,-65,0",
        ] {
            assert!(
                m3_player_persistence_jvm_options(Some("reload"), Some(position)).is_err(),
                "position {position:?} must be rejected"
            );
        }
    }
}

#[cfg(test)]
mod m3_player_action_persistence_probe_tests {
    use super::{
        m3_dimension_scoped_recovery_capture_jvm_options,
        m3_dimension_scoped_recovery_expectations_jvm_options,
        m3_java_fallback_after_write_crash_jvm_options, m3_player_action_cross_target_jvm_options,
        m3_player_action_dimension_jvm_options, m3_player_action_persistence_jvm_options,
        m3_player_action_prepare_position_jvm_options, m3_player_dimension_travel_jvm_options,
        m3_save_timing_probe_jvm_options, m3_save_timing_probe_runtime_allowed,
    };

    #[test]
    fn action_dimension_jvm_option_is_limited_to_vanilla_nether_and_end() {
        assert_eq!(
            m3_player_action_dimension_jvm_options(None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_player_action_dimension_jvm_options(Some("minecraft:the_nether")).unwrap(),
            ["-Drsfabric.m3.playerActionDimension=minecraft:the_nether"]
        );
        assert_eq!(
            m3_player_action_dimension_jvm_options(Some("minecraft:the_end")).unwrap(),
            ["-Drsfabric.m3.playerActionDimension=minecraft:the_end"]
        );
        for dimension in [
            "minecraft:overworld",
            "example:dimension",
            "Minecraft:the_nether",
        ] {
            assert!(
                m3_player_action_dimension_jvm_options(Some(dimension)).is_err(),
                "dimension {dimension:?} must not be admitted by the test-only option"
            );
        }
    }

    #[test]
    fn dimension_travel_jvm_option_is_one_exact_three_dimension_sequence() {
        assert_eq!(
            m3_player_dimension_travel_jvm_options(None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_player_dimension_travel_jvm_options(Some("overworld-nether-end")).unwrap(),
            ["-Drsfabric.m3.testDimensionTravelSequence=minecraft:overworld,minecraft:the_nether,minecraft:the_end"]
        );
        for sequence in [
            "overworld-end-nether",
            "minecraft:overworld,minecraft:the_nether,minecraft:the_end,",
            "overworld-nether",
            "modded-dimension",
        ] {
            assert!(
                m3_player_dimension_travel_jvm_options(Some(sequence)).is_err(),
                "sequence {sequence:?} must remain outside the bounded test option"
            );
        }
    }

    #[test]
    fn fixed_action_prepare_position_is_limited_to_a_canonical_end_coordinate() {
        assert_eq!(
            m3_player_action_prepare_position_jvm_options(None, None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_player_action_prepare_position_jvm_options(
                Some("minecraft:the_end"),
                Some("100,200,0")
            )
            .unwrap(),
            ["-Drsfabric.m3.playerActionPersistencePreparePosition=100,200,0"]
        );
        for (dimension, position) in [
            (None, Some("100,200,0")),
            (Some("minecraft:the_nether"), Some("100,200,0")),
            (Some("minecraft:the_end"), Some("+100,200,0")),
            (Some("minecraft:the_end"), Some("0100,200,0")),
            (Some("minecraft:the_end"), Some("100,400,0")),
            (Some("minecraft:the_end"), Some("100,200")),
        ] {
            assert!(
                m3_player_action_prepare_position_jvm_options(dimension, position).is_err(),
                "dimension={dimension:?}, position={position:?} must be rejected"
            );
        }
    }

    #[test]
    fn dimension_scoped_recovery_capture_is_limited_to_the_exact_end_travel_profile() {
        assert_eq!(
            m3_dimension_scoped_recovery_capture_jvm_options(None, false, None, None, None)
                .unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_dimension_scoped_recovery_capture_jvm_options(
                Some("1"),
                true,
                Some("minecraft:the_end"),
                Some("overworld-nether-end"),
                Some("100,200,0"),
            )
            .unwrap(),
            ["-Drsfabric.m3.testDimensionScopedRecovery=true"]
        );
        for (dimension, travel, position) in [
            (
                Some("minecraft:the_nether"),
                Some("overworld-nether-end"),
                Some("100,200,0"),
            ),
            (
                Some("minecraft:the_end"),
                Some("overworld-end-nether"),
                Some("100,200,0"),
            ),
            (
                Some("minecraft:the_end"),
                Some("overworld-nether-end"),
                None,
            ),
            (
                Some("minecraft:the_end"),
                Some("overworld-nether-end"),
                Some("0100,200,0"),
            ),
        ] {
            assert!(m3_dimension_scoped_recovery_capture_jvm_options(
                Some("1"),
                true,
                dimension,
                travel,
                position,
            )
            .is_err());
        }
        assert!(m3_dimension_scoped_recovery_capture_jvm_options(
            Some("true"),
            true,
            Some("minecraft:the_end"),
            Some("overworld-nether-end"),
            Some("100,200,0"),
        )
        .is_err());
        assert!(m3_dimension_scoped_recovery_capture_jvm_options(
            Some("1"),
            false,
            Some("minecraft:the_end"),
            Some("overworld-nether-end"),
            Some("100,200,0"),
        )
        .is_err());
    }

    #[test]
    fn dimension_scoped_recovery_expectations_are_vanilla_only_and_canonical() {
        let expectations =
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:stone|1";
        assert_eq!(
            m3_dimension_scoped_recovery_expectations_jvm_options(
                Some(expectations),
                true,
                Some("minecraft:the_end"),
            )
            .unwrap(),
            [format!(
                "-Drsfabric.m3.dimensionScopedRecoveryExpectations={expectations}"
            )]
        );
        assert_eq!(
            m3_dimension_scoped_recovery_expectations_jvm_options(None, false, None).unwrap(),
            Vec::<String>::new()
        );
        for (dimension, value) in [
            (Some("minecraft:the_nether"), expectations),
            (Some("minecraft:the_end"), "minecraft:the_nether=minecraft:air|0,minecraft:overworld=minecraft:air|0"),
            (Some("minecraft:the_end"), "minecraft:overworld=minecraft:air|00,minecraft:the_nether=minecraft:air|0"),
            (Some("minecraft:the_end"), "minecraft:overworld=minecraft:air|-1,minecraft:the_nether=minecraft:air|0"),
            (Some("minecraft:the_end"), "minecraft:overworld=minecraft:air|0,minecraft:the_nether=Modded:block|1"),
            (Some("minecraft:the_end"), "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0,extra=minecraft:air|0"),
        ] {
            assert!(
                m3_dimension_scoped_recovery_expectations_jvm_options(Some(value), true, dimension)
                    .is_err()
            );
        }
        assert!(m3_dimension_scoped_recovery_expectations_jvm_options(
            Some(expectations),
            false,
            Some("minecraft:the_end"),
        )
        .is_err());
    }

    #[test]
    fn java_fallback_after_write_crash_is_scoped_to_its_exact_profile() {
        assert_eq!(
            m3_java_fallback_after_write_crash_jvm_options(false, false).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_java_fallback_after_write_crash_jvm_options(true, true).unwrap(),
            ["-Drsfabric.m3.crashAfterJavaFallbackBreakWrite=true"]
        );
        assert!(m3_java_fallback_after_write_crash_jvm_options(false, true)
            .unwrap_err()
            .contains("requires the same-cell Java-fallback profile"));
    }

    #[test]
    fn save_timing_probe_is_off_by_default_and_uses_only_the_verified_property() {
        assert_eq!(
            m3_save_timing_probe_jvm_options(None, false).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_save_timing_probe_jvm_options(Some("1"), true).unwrap(),
            ["-Drsfabric.m3.saveTimingProbe=true"]
        );
        assert!(m3_save_timing_probe_jvm_options(Some("1"), false)
            .unwrap_err()
            .contains("isolated M3 player-session runtime"));
        for value in ["", "0", "true", "01"] {
            assert!(m3_save_timing_probe_jvm_options(Some(value), true).is_err());
        }
    }

    #[test]
    fn save_timing_probe_requires_an_isolated_durable_m3_action_runtime() {
        assert!(m3_save_timing_probe_runtime_allowed(
            true, None, false, false, false, false, false, false,
        ));
        assert!(m3_save_timing_probe_runtime_allowed(
            false,
            Some("m3-rust-player-session"),
            true,
            true,
            true,
            true,
            true,
            true,
        ));
        assert!(!m3_save_timing_probe_runtime_allowed(
            false,
            Some("m3-rust-player-session"),
            true,
            true,
            true,
            true,
            false,
            true,
        ));
        assert!(!m3_save_timing_probe_runtime_allowed(
            false,
            Some("m3-rust-player-session"),
            true,
            true,
            true,
            true,
            true,
            false,
        ));
        assert!(!m3_save_timing_probe_runtime_allowed(
            false,
            Some("m3-tick-gate"),
            true,
            true,
            true,
            true,
            true,
            true,
        ));
        assert!(!m3_save_timing_probe_runtime_allowed(
            false,
            Some("m3-rust-player-session"),
            true,
            false,
            true,
            true,
            true,
            true,
        ));
    }

    #[test]
    fn cross_target_probe_requires_a_canonical_optional_reload_position() {
        assert_eq!(
            m3_player_action_cross_target_jvm_options(false, None, false).unwrap(),
            Vec::<String>::new()
        );
        assert!(m3_player_action_cross_target_jvm_options(false, Some("1,2,3"), false).is_err());
        assert!(m3_player_action_cross_target_jvm_options(false, None, true).is_err());
        assert_eq!(
            m3_player_action_cross_target_jvm_options(true, None, false).unwrap(),
            ["-Drsfabric.m3.playerActionCrossTargetProbe=true"]
        );
        assert_eq!(
            m3_player_action_cross_target_jvm_options(true, None, true).unwrap(),
            [
                "-Drsfabric.m3.playerActionCrossTargetProbe=true",
                "-Drsfabric.m3.playerActionSameCellJavaFallbackProbe=true",
            ]
        );
        assert_eq!(
            m3_player_action_cross_target_jvm_options(true, Some("1,72,-3"), false).unwrap(),
            [
                "-Drsfabric.m3.playerActionCrossTargetProbe=true",
                "-Drsfabric.m3.playerActionCrossTargetPosition=1,72,-3",
                "-Drsfabric.m3.playerActionCrossTargetFixtureProbe=true",
            ]
        );
        assert!(m3_player_action_cross_target_jvm_options(true, Some("1,72,-3"), true).is_err());
        for position in ["+1,72,-3", "01,72,-3", "30000000,72,0", "1,320,-3", "1,72"] {
            assert!(
                m3_player_action_cross_target_jvm_options(true, Some(position), false).is_err(),
                "position {position:?} must be rejected"
            );
        }
    }

    #[test]
    fn action_persistence_prepare_and_restart_modes_bind_the_expected_options() {
        assert_eq!(
            m3_player_action_persistence_jvm_options(false, None, None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_player_action_persistence_jvm_options(false, Some("prepare"), None).unwrap(),
            ["-Drsfabric.m3.playerActionPersistenceProbe=prepare"]
        );
        assert_eq!(
            m3_player_action_persistence_jvm_options(true, Some("seed"), Some("-206,80,388"))
                .unwrap(),
            [
                "-Drsfabric.m3.playerActionPersistenceProbe=seed",
                "-Drsfabric.m3.playerActionPersistencePosition=-206,80,388"
            ]
        );
        for phase in [
            "reload",
            "reload-air",
            "reload-air-readback",
            "reload-glass",
            "reload-glass-readback",
            "reload-gold",
            "reload-gold-readback",
            "reload-stone",
            "reload-next-rust",
            "reload-java-fallback-write",
            "reload-java-fallback",
            "reload-java-fallback-final",
        ] {
            assert_eq!(
                m3_player_action_persistence_jvm_options(true, Some(phase), Some("-206,80,388"))
                    .unwrap(),
                [
                    format!("-Drsfabric.m3.playerActionPersistenceProbe={phase}"),
                    "-Drsfabric.m3.playerActionPersistencePosition=-206,80,388".into()
                ],
                "reload phase {phase:?} must reach Java unchanged"
            );
        }
        assert!(
            m3_player_action_persistence_jvm_options(false, Some("prepare"), Some("0,80,0"))
                .is_err()
        );
        assert!(m3_player_action_persistence_jvm_options(true, Some("seed"), None).is_err());
        assert!(
            m3_player_action_persistence_jvm_options(false, Some("seed"), Some("0,80,0")).is_err()
        );
        assert!(
            m3_player_action_persistence_jvm_options(true, Some("seed"), Some("0,80,0")).is_ok()
        );
        assert!(m3_player_action_persistence_jvm_options(
            false,
            Some("reload"),
            Some("-206,80,388")
        )
        .is_ok());
        for phase in [
            "reload",
            "reload-air",
            "reload-air-readback",
            "reload-glass",
            "reload-glass-readback",
            "reload-gold",
            "reload-gold-readback",
            "reload-stone",
            "reload-next-rust",
            "reload-java-fallback-write",
            "reload-java-fallback",
            "reload-java-fallback-final",
        ] {
            assert!(
                m3_player_action_persistence_jvm_options(true, Some(phase), None).is_err(),
                "reload phase {phase:?} must require a target position"
            );
        }
        assert!(m3_player_action_persistence_jvm_options(true, Some("unknown"), None).is_err());
        assert!(m3_player_action_persistence_jvm_options(true, None, Some("0,80,0")).is_err());
    }

    #[test]
    fn action_persistence_seed_and_reload_positions_require_exact_bounded_coordinates() {
        for position in [
            "0,80",
            "0,80,0,1",
            "0,not-a-number,0",
            "30000001,80,0",
            "-2147483648,80,0",
            "2147483647,80,0",
            "0,80,-2147483648",
            "0,80,2147483647",
            "0,320,0",
            "0,-65,0",
        ] {
            for phase in [
                "seed",
                "reload",
                "reload-air",
                "reload-air-readback",
                "reload-glass",
                "reload-glass-readback",
                "reload-gold",
                "reload-stone",
                "reload-next-rust",
            ] {
                assert!(
                    m3_player_action_persistence_jvm_options(true, Some(phase), Some(position))
                        .is_err(),
                    "phase {phase:?} position {position:?} must be rejected"
                );
            }
        }
    }
}

#[cfg(test)]
mod m3_chunk_serializer_failure_probe_tests {
    use super::{
        m3_chunk_region_write_crash_jvm_options, m3_chunk_serializer_failure_jvm_options,
        m3_chunk_serializer_queued_crash_jvm_options, m3_region_write_delay_probe_jvm_options,
    };

    #[test]
    fn serializer_failure_injection_is_opt_in_and_requires_the_m3_tick_gate() {
        assert_eq!(
            m3_chunk_serializer_failure_jvm_options(None, None, true).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_chunk_serializer_failure_jvm_options(Some("0"), None, true).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_chunk_serializer_failure_jvm_options(Some("1"), None, true).unwrap(),
            ["-Drsfabric.m3.injectChunkSerializerFailureOnce=true"]
        );
        assert_eq!(
            m3_chunk_serializer_failure_jvm_options(Some("1"), Some("1"), true).unwrap(),
            [
                "-Drsfabric.m3.injectChunkSerializerFailureOnce=true",
                "-Drsfabric.m3.crashAfterChunkSerializerFailure=true"
            ]
        );
        assert!(m3_chunk_serializer_failure_jvm_options(Some("1"), None, false).is_err());
        assert!(m3_chunk_serializer_failure_jvm_options(None, Some("1"), true).is_err());
        assert!(m3_chunk_serializer_failure_jvm_options(Some("0"), Some("1"), true).is_err());
        assert!(m3_chunk_serializer_failure_jvm_options(Some("true"), None, true).is_err());
        assert!(m3_chunk_serializer_failure_jvm_options(Some("1"), Some("true"), true).is_err());
    }

    #[test]
    fn queued_chunk_write_crash_probe_is_opt_in_and_requires_the_m3_tick_gate() {
        assert_eq!(
            m3_chunk_serializer_queued_crash_jvm_options(None, true).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_chunk_serializer_queued_crash_jvm_options(Some("1"), true).unwrap(),
            ["-Drsfabric.m3.crashWithQueuedMarkerChunkWrite=true"]
        );
        assert!(m3_chunk_serializer_queued_crash_jvm_options(Some("1"), false).is_err());
        assert!(m3_chunk_serializer_queued_crash_jvm_options(Some("true"), true).is_err());
    }

    #[test]
    fn completed_region_write_crash_probe_is_opt_in_and_requires_the_m3_tick_gate() {
        assert_eq!(
            m3_chunk_region_write_crash_jvm_options(None, true).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_chunk_region_write_crash_jvm_options(Some("1"), true).unwrap(),
            ["-Drsfabric.m3.crashAfterMarkerRegionWrite=true"]
        );
        assert!(m3_chunk_region_write_crash_jvm_options(Some("1"), false).is_err());
        assert!(m3_chunk_region_write_crash_jvm_options(Some("true"), true).is_err());
    }

    #[test]
    fn region_write_delay_probe_is_bounded_and_requires_the_offline_durable_inventory_action() {
        assert_eq!(
            m3_region_write_delay_probe_jvm_options(false, None, None, None, None).unwrap(),
            Vec::<String>::new()
        );
        for delay in ["7000", "52000"] {
            assert_eq!(
                m3_region_write_delay_probe_jvm_options(
                    true,
                    Some("delay"),
                    Some(delay),
                    Some("/arm"),
                    Some("/active"),
                )
                .unwrap(),
                ["-Drsfabric.m3.regionWriteFaultProbe=true"]
            );
        }
        assert!(m3_region_write_delay_probe_jvm_options(
            false,
            Some("delay"),
            Some("52000"),
            Some("/arm"),
            Some("/active"),
        )
        .is_err());
        assert!(m3_region_write_delay_probe_jvm_options(
            true,
            Some("once"),
            Some("52000"),
            Some("/arm"),
            Some("/active"),
        )
        .is_err());
        assert!(m3_region_write_delay_probe_jvm_options(
            true,
            Some("delay"),
            Some("52001"),
            Some("/arm"),
            Some("/active"),
        )
        .is_err());
        assert!(m3_region_write_delay_probe_jvm_options(
            true,
            Some("delay"),
            Some("52000"),
            Some("relative-arm"),
            Some("relative-active"),
        )
        .is_err());
        assert!(m3_region_write_delay_probe_jvm_options(
            true,
            Some("delay"),
            Some("52000"),
            Some("/arm"),
            Some("/arm"),
        )
        .is_err());
    }
}

#[cfg(test)]
mod m3_world_time_test_injection_tests {
    use super::{
        m3_world_time_callback_write_jvm_options, m3_world_time_test_injection_jvm_options,
        m3_world_time_unknown_callback_write_jvm_options,
    };

    #[test]
    fn scheduled_callback_write_probe_requires_a_canonical_tick_sequence_and_rust_authority() {
        assert_eq!(
            m3_world_time_callback_write_jvm_options(true, Some("5")).unwrap(),
            ["-Drsfabric.m3.testScheduleWorldTimeCallbackWriteSequence=5"]
        );
        assert!(m3_world_time_callback_write_jvm_options(false, Some("5")).is_err());
        assert!(m3_world_time_callback_write_jvm_options(true, Some("0")).is_err());
        assert!(m3_world_time_callback_write_jvm_options(true, Some("05")).is_err());
        assert_eq!(
            m3_world_time_callback_write_jvm_options(true, None).unwrap(),
            Vec::<String>::new()
        );
    }

    #[test]
    fn unknown_scheduled_callback_write_probe_requires_a_canonical_tick_sequence_and_rust_authority(
    ) {
        assert_eq!(
            m3_world_time_unknown_callback_write_jvm_options(true, Some("320")).unwrap(),
            ["-Drsfabric.m3.testScheduleUnknownCallbackWorldTimeWriteSequence=320"]
        );
        assert!(m3_world_time_unknown_callback_write_jvm_options(false, Some("320")).is_err());
        assert!(m3_world_time_unknown_callback_write_jvm_options(true, Some("0")).is_err());
        assert!(m3_world_time_unknown_callback_write_jvm_options(true, Some("0320")).is_err());
        assert_eq!(
            m3_world_time_unknown_callback_write_jvm_options(true, None).unwrap(),
            Vec::<String>::new()
        );
    }

    #[test]
    fn disconnect_and_finish_failure_can_share_one_exact_tick() {
        assert_eq!(
            m3_world_time_test_injection_jvm_options(true, None, None, None, None, None).unwrap(),
            Vec::<String>::new()
        );
        assert_eq!(
            m3_world_time_test_injection_jvm_options(true, Some("320"), None, None, None, None)
                .unwrap(),
            ["-Drsfabric.m3.testInjectWorldTimeFinishFailureSequence=320"]
        );
        assert_eq!(
            m3_world_time_test_injection_jvm_options(true, None, None, None, Some("200"), None)
                .unwrap(),
            ["-Drsfabric.m3.testInjectWorldTimeDisconnectSaveSequence=200"]
        );
        assert_eq!(
            m3_world_time_test_injection_jvm_options(
                true,
                Some("320"),
                None,
                None,
                Some("320"),
                None
            )
            .unwrap(),
            [
                "-Drsfabric.m3.testInjectWorldTimeFinishFailureSequence=320",
                "-Drsfabric.m3.testInjectWorldTimeDisconnectSaveSequence=320",
            ]
        );
        assert!(m3_world_time_test_injection_jvm_options(
            true,
            Some("320"),
            None,
            None,
            Some("200"),
            None
        )
        .is_err());
        assert!(m3_world_time_test_injection_jvm_options(
            false,
            Some("320"),
            None,
            None,
            None,
            None
        )
        .is_err());
        assert!(m3_world_time_test_injection_jvm_options(
            false,
            None,
            None,
            None,
            Some("320"),
            None
        )
        .is_err());
        assert!(m3_world_time_test_injection_jvm_options(
            true,
            Some("0320"),
            None,
            None,
            None,
            None
        )
        .is_err());
        assert!(
            m3_world_time_test_injection_jvm_options(true, None, None, None, Some("0"), None)
                .is_err()
        );
        assert_eq!(
            m3_world_time_test_injection_jvm_options(
                true,
                None,
                Some("320"),
                Some("320"),
                None,
                None
            )
            .unwrap(),
            [
                "-Drsfabric.m3.testScheduleWorldTimeFailureEventSequence=320",
                "-Drsfabric.m3.testInjectWorldTimeStateDivergenceSequence=320",
            ]
        );
        assert!(m3_world_time_test_injection_jvm_options(
            true,
            None,
            None,
            Some("320"),
            None,
            None
        )
        .is_err());
        assert!(m3_world_time_test_injection_jvm_options(
            false,
            None,
            Some("320"),
            None,
            None,
            None
        )
        .is_err());
        assert!(m3_world_time_test_injection_jvm_options(
            true,
            Some("320"),
            Some("320"),
            Some("320"),
            None,
            None
        )
        .is_err());
        assert_eq!(
            m3_world_time_test_injection_jvm_options(true, None, None, None, None, Some("1"))
                .unwrap(),
            ["-Drsfabric.m3.testVerifyWorldTimeFailureReloadBlockAir=true"]
        );
        assert!(
            m3_world_time_test_injection_jvm_options(false, None, None, None, None, Some("1"))
                .is_err()
        );
        assert!(m3_world_time_test_injection_jvm_options(
            true,
            None,
            None,
            None,
            None,
            Some("true")
        )
        .is_err());
    }
}

#[cfg(test)]
mod world_directory_tests {
    use std::{path::Path, process::Command, sync::OnceLock};

    use crate::{
        test_support::TestDirectory,
        world_authority::{world_directory_for_level_name, WorldAuthorityLease},
    };

    use super::{reject_world_directory_overrides, retain_world_authority_until_process_exit};

    static TEST_PROCESS_WORLD_AUTHORITY: OnceLock<WorldAuthorityLease> = OnceLock::new();

    const WORLD_AUTHORITY_OWNER_ENV: &str = "RS_FABRIC_WORLD_AUTHORITY_OWNER_ROOT";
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
        let test_world = TestDirectory::new("world-authority-process-test");
        let root = test_world.path().to_path_buf();
        let output = Command::new(std::env::current_exe().unwrap())
            .arg("--exact")
            .arg("java_bridge::world_directory_tests::process_lease_owner_probe")
            .arg("--nocapture")
            .env(WORLD_AUTHORITY_OWNER_ENV, &root)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "process owner probe failed: {}{}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(
            String::from_utf8_lossy(&output.stdout)
                .contains("RS_FABRIC_WORLD_AUTHORITY_OWNER_READY"),
            "process owner probe did not verify the held lease: {}",
            String::from_utf8_lossy(&output.stdout)
        );

        let lease = WorldAuthorityLease::acquire(&root)
            .expect("the owner process exit should release its world authority lease");
        drop(lease);
        drop(test_world);
        assert!(
            !root.exists(),
            "the process-owned world test directory must be removed"
        );
    }

    #[test]
    fn process_lease_owner_probe() {
        let Some(root) = std::env::var_os(WORLD_AUTHORITY_OWNER_ENV) else {
            return;
        };
        let root = Path::new(&root);
        let lease = WorldAuthorityLease::acquire(root).unwrap();
        retain_world_authority_until_process_exit(&TEST_PROCESS_WORLD_AUTHORITY, lease).unwrap();

        let output = Command::new(std::env::current_exe().unwrap())
            .arg("--exact")
            .arg("java_bridge::world_directory_tests::world_authority_process_probe")
            .arg("--nocapture")
            .env(WORLD_AUTHORITY_PROBE_ENV, root)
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
        assert!(root.join(".rs-fabric-world-identity.json").is_file());
        #[cfg(target_os = "linux")]
        assert!(!root.join(".rs-fabric-authority.lock").exists());
        #[cfg(not(target_os = "linux"))]
        assert!(root.join(".rs-fabric-authority.lock").is_file());
        println!("RS_FABRIC_WORLD_AUTHORITY_OWNER_READY");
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

#[cfg(test)]
mod phase4_stop_lifecycle_tests {
    use std::sync::atomic::Ordering;

    use super::{
        expected_rust_world_time_finish_failure_stop, is_expected_fabric_server_class,
        Phase4CallbackState, EXPECTED_FABRIC_SERVER_CLASS,
        EXPECTED_INTERMEDIARY_FABRIC_SERVER_CLASS,
    };
    use crate::tick_authority::TickGateFault;

    #[test]
    fn expected_world_time_failure_stop_requires_exact_injected_fault_and_one_unacknowledged_grant()
    {
        assert!(expected_rust_world_time_finish_failure_stop(
            true,
            false,
            Some(TickGateFault::Cancelled),
            41,
            40,
            false,
        ));
        assert!(expected_rust_world_time_finish_failure_stop(
            true,
            true,
            Some(TickGateFault::WorldTimeStateDiverged),
            41,
            40,
            false,
        ));
        assert!(!expected_rust_world_time_finish_failure_stop(
            false,
            false,
            Some(TickGateFault::Cancelled),
            41,
            40,
            false,
        ));
        assert!(!expected_rust_world_time_finish_failure_stop(
            true,
            false,
            Some(TickGateFault::PermitDeadlineExpired),
            41,
            40,
            false,
        ));
        assert!(!expected_rust_world_time_finish_failure_stop(
            true,
            false,
            Some(TickGateFault::Cancelled),
            42,
            40,
            false,
        ));
        assert!(!expected_rust_world_time_finish_failure_stop(
            true,
            false,
            Some(TickGateFault::Cancelled),
            41,
            40,
            true,
        ));
    }

    #[test]
    fn stop_is_pending_until_the_post_cleanup_callback_completes() {
        let callbacks = Phase4CallbackState::new(false, false, false, false, false, None, None);

        assert!(!callbacks.server_stop_pending());
        callbacks.server_stopped.store(true, Ordering::Release);
        assert!(callbacks.server_stop_pending());
        assert!(!callbacks
            .server_stop_callback_complete
            .load(Ordering::Acquire));

        callbacks
            .server_stop_callback_complete
            .store(true, Ordering::Release);
        assert!(!callbacks.server_stop_pending());
    }

    #[test]
    fn rejected_startup_remains_pending_until_failure_is_published_after_shutdown() {
        let callbacks = Phase4CallbackState::new(false, false, false, false, false, None, None);

        callbacks.server_stopped.store(true, Ordering::Release);
        assert!(callbacks.server_stop_pending());
        assert!(callbacks.defer_startup_rejection(
            "M3 startup identity or live-world reconciliation failed".into()
        ));
        assert!(callbacks.server_stop_pending());

        callbacks
            .server_stop_callback_complete
            .store(true, Ordering::Release);
        assert!(callbacks.server_stop_pending());
        assert_eq!(callbacks.failure(), None);

        assert!(callbacks.finalize_deferred_startup_rejection());
        assert_eq!(
            callbacks.failure().as_deref(),
            Some("M3 startup identity or live-world reconciliation failed")
        );
        assert!(!callbacks.server_stop_pending());
        assert!(!callbacks.finalize_deferred_startup_rejection());
    }

    #[test]
    fn pinned_server_class_accepts_named_and_intermediary_namespaces_only() {
        assert!(is_expected_fabric_server_class(
            EXPECTED_FABRIC_SERVER_CLASS
        ));
        assert!(is_expected_fabric_server_class(
            EXPECTED_INTERMEDIARY_FABRIC_SERVER_CLASS
        ));
        assert!(!is_expected_fabric_server_class("net.minecraft.class_3174"));
        assert!(!is_expected_fabric_server_class("java.lang.Object"));
    }
}
