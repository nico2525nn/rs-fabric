pub mod contamination;
pub mod event_dispatch;
#[cfg(feature = "jvm-callback")]
pub mod java_bridge;
pub mod object_handles;
pub mod pumpkin_adapter;
pub mod tick;
pub mod type_ownership;
#[cfg(feature = "jvm-callback")]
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
