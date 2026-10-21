use uuid::Uuid;

const MAX_REGISTRY_KEY_BYTES: usize = 256;
const MAX_BLOCK_STATE_ID: i32 = 1_048_575;
const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;

/// Immutable, version-scoped observation read from the Java-owned live world.
///
/// This value is a read-only observation; it does not create a second writer
/// or make the Rust-side terrain generator authoritative for Java worlds.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3WorldSnapshot {
    world_id: Uuid,
    epoch: Uuid,
    idempotency_key: Uuid,
    sequence: u64,
    session_generation: u64,
    player_uuid: Uuid,
    dimension: String,
    x: i32,
    y: i32,
    z: i32,
    block_id: String,
    block_state_id: i32,
}

impl M3WorldSnapshot {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        world_id: Uuid,
        epoch: Uuid,
        idempotency_key: Uuid,
        sequence: u64,
        session_generation: u64,
        player_uuid: Uuid,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        block_id: String,
        block_state_id: i32,
    ) -> Result<Self, String> {
        if world_id.is_nil() || epoch.is_nil() || idempotency_key.is_nil() || player_uuid.is_nil() {
            return Err("M3 world snapshot contains a nil identity".into());
        }
        if sequence == 0 || session_generation == 0 {
            return Err(
                "M3 world snapshot sequence and session generation must be positive".into(),
            );
        }
        if !valid_resource_key(&dimension) || !valid_resource_key(&block_id) {
            return Err("M3 world snapshot has a non-canonical resource identifier".into());
        }
        if dimension.len() > MAX_REGISTRY_KEY_BYTES || block_id.len() > MAX_REGISTRY_KEY_BYTES {
            return Err("M3 world snapshot resource identifier exceeds its byte bound".into());
        }
        if !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&x)
            || !(-64..=319).contains(&y)
            || !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&z)
        {
            return Err("M3 world snapshot position is outside Minecraft 1.20.1 bounds".into());
        }
        if !(0..=MAX_BLOCK_STATE_ID).contains(&block_state_id) {
            return Err("M3 world snapshot block state ID is outside its protocol bound".into());
        }

        Ok(Self {
            world_id,
            epoch,
            idempotency_key,
            sequence,
            session_generation,
            player_uuid,
            dimension,
            x,
            y,
            z,
            block_id,
            block_state_id,
        })
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.idempotency_key
    }

    pub fn sequence(&self) -> u64 {
        self.sequence
    }

    pub fn session_generation(&self) -> u64 {
        self.session_generation
    }

    pub fn player_uuid(&self) -> Uuid {
        self.player_uuid
    }

    pub fn dimension(&self) -> &str {
        &self.dimension
    }

    pub fn position(&self) -> (i32, i32, i32) {
        (self.x, self.y, self.z)
    }

    pub fn block_id(&self) -> &str {
        &self.block_id
    }

    pub fn block_state_id(&self) -> i32 {
        self.block_state_id
    }
}

fn valid_resource_key(value: &str) -> bool {
    let Some((namespace, path)) = value.split_once(':') else {
        return false;
    };
    !namespace.is_empty()
        && !path.is_empty()
        && namespace.bytes().all(|byte| {
            byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_.-".contains(&byte)
        })
        && path.bytes().all(|byte| {
            byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_./-".contains(&byte)
        })
}

#[cfg(test)]
mod tests {
    use uuid::Uuid;

    use super::{M3WorldSnapshot, MAX_BLOCK_STATE_ID};

    fn snapshot() -> M3WorldSnapshot {
        M3WorldSnapshot::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(6),
            3,
            4,
            Uuid::from_u128(5),
            "minecraft:overworld".into(),
            -16,
            72,
            32,
            "minecraft:air".into(),
            0,
        )
        .unwrap()
    }

    #[test]
    fn world_snapshot_preserves_the_live_java_observation_identity_and_state() {
        let snapshot = snapshot();
        assert_eq!(snapshot.world_id(), Uuid::from_u128(1));
        assert_eq!(snapshot.epoch(), Uuid::from_u128(2));
        assert_eq!(snapshot.idempotency_key(), Uuid::from_u128(6));
        assert_eq!(snapshot.sequence(), 3);
        assert_eq!(snapshot.session_generation(), 4);
        assert_eq!(snapshot.player_uuid(), Uuid::from_u128(5));
        assert_eq!(snapshot.dimension(), "minecraft:overworld");
        assert_eq!(snapshot.position(), (-16, 72, 32));
        assert_eq!(snapshot.block_id(), "minecraft:air");
        assert_eq!(snapshot.block_state_id(), 0);
    }

    #[test]
    fn world_snapshot_rejects_stale_identities_invalid_resources_and_out_of_world_values() {
        let mut arguments = snapshot_arguments();
        arguments.world_id = Uuid::nil();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.epoch = Uuid::nil();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.idempotency_key = Uuid::nil();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.player_uuid = Uuid::nil();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.sequence = 0;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.session_generation = 0;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.dimension = "Minecraft:overworld".into();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.block_id = "Minecraft:Air".into();
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.block_id = format!("minecraft:{}", "a".repeat(247));
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.x = 30_000_000;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.y = -65;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.y = 320;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.z = -30_000_000;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.block_state_id = -1;
        assert_rejected(arguments);

        let mut arguments = snapshot_arguments();
        arguments.block_state_id = MAX_BLOCK_STATE_ID + 1;
        assert_rejected(arguments);
    }

    fn assert_rejected(arguments: SnapshotArguments) {
        assert!(arguments.build().is_err());
    }

    struct SnapshotArguments {
        world_id: Uuid,
        epoch: Uuid,
        idempotency_key: Uuid,
        sequence: u64,
        session_generation: u64,
        player_uuid: Uuid,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        block_id: String,
        block_state_id: i32,
    }

    impl SnapshotArguments {
        fn build(self) -> Result<M3WorldSnapshot, String> {
            M3WorldSnapshot::new(
                self.world_id,
                self.epoch,
                self.idempotency_key,
                self.sequence,
                self.session_generation,
                self.player_uuid,
                self.dimension,
                self.x,
                self.y,
                self.z,
                self.block_id,
                self.block_state_id,
            )
        }
    }

    fn snapshot_arguments() -> SnapshotArguments {
        SnapshotArguments {
            world_id: Uuid::from_u128(1),
            epoch: Uuid::from_u128(2),
            idempotency_key: Uuid::from_u128(6),
            sequence: 3,
            session_generation: 4,
            player_uuid: Uuid::from_u128(5),
            dimension: "minecraft:overworld".into(),
            x: -16,
            y: 72,
            z: 32,
            block_id: "minecraft:air".into(),
            block_state_id: 0,
        }
    }
}
