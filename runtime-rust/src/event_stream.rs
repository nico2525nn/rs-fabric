//! Typed evidence events appended as JSON lines to `RS_FABRIC_EVENTS` (docs/goal/SIMPLIFY_EVENTS.md).
//! The schema is the dataclass union in scripts/rs_events.py; scripts/test_rs_events.py checks this enum.

use serde::Serialize;
use std::io::Write;

pub const EVENTS_ENV: &str = "RS_FABRIC_EVENTS";

#[derive(Debug, Serialize)]
#[serde(tag = "event")]
pub enum Event<'a> {
    RuntimeStarted,
    HybridTimeAuthority {
        rust_time_profile_admitted: bool,
        modpack_fingerprint_sha256: &'a str,
        classpath_profile_sha256: &'a str,
        observer_agent_sha256: &'a str,
        world_authority_native_agent_sha256: &'a str,
        server_jar_sha256: &'a str,
    },
    RuntimeTimeAdmission {
        evidence_verified: bool,
    },
}

/// Appends one line in one `write`; a failure goes to stderr, which every verifier rejects.
pub fn emit(event: &Event<'_>) {
    let Some(path) = std::env::var_os(EVENTS_ENV) else {
        return;
    };
    let written = serde_json::to_string(event)
        .map_err(std::io::Error::other)
        .and_then(|line| {
            let line = format!("{line}\n");
            let file = std::fs::OpenOptions::new()
                .create(true)
                .append(true)
                .open(path);
            match file?.write(line.as_bytes())? {
                count if count == line.len() => Ok(()),
                _ => Err(std::io::Error::other("short write")),
            }
        });
    if let Err(error) = written {
        eprintln!("rs-fabric event stream write failed: {error}");
    }
}
