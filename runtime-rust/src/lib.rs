// Each `println!` in this crate writes one whole line per `write` call, so a line from the
// embedded JVM on the same stdout cannot land inside it. See `stdout_line`.
macro_rules! println {
    () => {
        $crate::stdout_line::write_line(format_args!(""))
    };
    ($($arg:tt)*) => {
        $crate::stdout_line::write_line(format_args!($($arg)*))
    };
}

mod bounded_io;
pub mod contamination;
pub mod event_dispatch;
pub mod execution_profile;
#[cfg(feature = "jvm-callback")]
pub mod java_bridge;
pub mod java_properties;
pub mod m3_player_action;
#[cfg(feature = "jvm-callback")]
pub mod m3_player_transport;
pub mod m3_playerdata;
pub mod m3_receipt_journal;
pub mod m3_scenario;
pub mod m3_tick_gate;
mod m3_world_authority_checkpoint;
pub mod m3_world_commit;
#[cfg(test)]
mod m3_world_durability_fault_tests;
pub mod m3_world_mutation;
pub mod m3_world_owner;
pub mod m3_world_snapshot;
pub mod m3_world_time;
pub mod object_handles;
#[cfg(target_os = "linux")]
pub(crate) mod phase8_lifecycle_evidence;
pub mod pumpkin_adapter;
pub mod readiness_protocol;
pub mod runtime_guard;
pub mod stdout_line;
#[cfg(test)]
mod test_support;
pub mod tick;
pub mod tick_authority;
pub mod type_ownership;
pub mod world_authority;

pub const TARGET_MINECRAFT_VERSION: &str = "1.20.1";
pub const TARGET_PROTOCOL_VERSION: i32 = 763;

#[cfg(test)]
mod tests {
    #[test]
    fn pinned_network_frontend_matches_the_target_protocol() {
        assert_eq!(valence::MINECRAFT_VERSION, super::TARGET_MINECRAFT_VERSION);
        assert_eq!(valence::PROTOCOL_VERSION, super::TARGET_PROTOCOL_VERSION);
    }
}
