use uuid::Uuid;

const MAX_REGISTRY_KEY_BYTES: usize = 256;
const MAX_BLOCK_STATE_ID: i32 = 1_048_575;
const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;

/// A bounded acknowledgement that one Rust-issued world mutation became visible
/// in the live Java world. This is an applied revision, not a durable receipt;
/// only the Java persistence participant may establish durability.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3WorldCommitReceipt {
    world_id: Uuid,
    epoch: Uuid,
    idempotency_key: Uuid,
    sequence: u64,
    revision: u64,
    dimension: String,
    x: i32,
    y: i32,
    z: i32,
    before_block_id: String,
    before_block_state_id: i32,
    after_block_id: String,
    after_block_state_id: i32,
}

impl M3WorldCommitReceipt {
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn new(
        world_id: Uuid,
        epoch: Uuid,
        idempotency_key: Uuid,
        sequence: u64,
        revision: u64,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        before_block_id: String,
        before_block_state_id: i32,
        after_block_id: String,
        after_block_state_id: i32,
    ) -> Result<Self, String> {
        if world_id.is_nil() || epoch.is_nil() || idempotency_key.is_nil() {
            return Err("M3 world commit receipt contains a nil identity".into());
        }
        if sequence == 0 || revision == 0 {
            return Err("M3 world commit receipt sequence and revision must be positive".into());
        }
        if !valid_resource_key(&dimension)
            || !valid_resource_key(&before_block_id)
            || !valid_resource_key(&after_block_id)
        {
            return Err("M3 world commit receipt has a non-canonical resource identifier".into());
        }
        if dimension.len() > MAX_REGISTRY_KEY_BYTES
            || before_block_id.len() > MAX_REGISTRY_KEY_BYTES
            || after_block_id.len() > MAX_REGISTRY_KEY_BYTES
        {
            return Err(
                "M3 world commit receipt resource identifier exceeds its byte bound".into(),
            );
        }
        if !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&x)
            || !(-64..=319).contains(&y)
            || !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&z)
        {
            return Err(
                "M3 world commit receipt position is outside Minecraft 1.20.1 bounds".into(),
            );
        }
        if !(0..=MAX_BLOCK_STATE_ID).contains(&before_block_state_id)
            || !(0..=MAX_BLOCK_STATE_ID).contains(&after_block_state_id)
        {
            return Err(
                "M3 world commit receipt block state ID is outside its protocol bound".into(),
            );
        }

        Ok(Self {
            world_id,
            epoch,
            idempotency_key,
            sequence,
            revision,
            dimension,
            x,
            y,
            z,
            before_block_id,
            before_block_state_id,
            after_block_id,
            after_block_state_id,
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

    pub fn revision(&self) -> u64 {
        self.revision
    }

    pub fn dimension(&self) -> &str {
        &self.dimension
    }

    pub fn position(&self) -> (i32, i32, i32) {
        (self.x, self.y, self.z)
    }

    pub fn before_block(&self) -> (&str, i32) {
        (&self.before_block_id, self.before_block_state_id)
    }

    pub fn after_block(&self) -> (&str, i32) {
        (&self.after_block_id, self.after_block_state_id)
    }
}

fn valid_resource_key(value: &str) -> bool {
    let Some((namespace, path)) = value.split_once(':') else {
        return false;
    };
    !namespace.is_empty()
        && !path.is_empty()
        && !namespace.contains(':')
        && !path.contains(':')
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

    use super::M3WorldCommitReceipt;

    #[test]
    fn receipt_preserves_bounded_applied_revision_without_claiming_durability() {
        let receipt = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            4,
            7,
            "minecraft:overworld".into(),
            -16,
            72,
            32,
            "minecraft:glass".into(),
            519,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();

        assert_eq!(receipt.world_id(), Uuid::from_u128(1));
        assert_eq!(receipt.epoch(), Uuid::from_u128(2));
        assert_eq!(receipt.idempotency_key(), Uuid::from_u128(3));
        assert_eq!(receipt.sequence(), 4);
        assert_eq!(receipt.revision(), 7);
        assert_eq!(receipt.dimension(), "minecraft:overworld");
        assert_eq!(receipt.position(), (-16, 72, 32));
        assert_eq!(receipt.before_block(), ("minecraft:glass", 519));
        assert_eq!(receipt.after_block(), ("minecraft:gold_block", 2091));
    }

    #[test]
    fn receipt_rejects_nil_identity_noncanonical_keys_and_out_of_world_values() {
        assert!(M3WorldCommitReceipt::new(
            Uuid::nil(),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            1,
            1,
            "minecraft:overworld".into(),
            0,
            64,
            0,
            "minecraft:air".into(),
            0,
            "minecraft:gold_block".into(),
            2091,
        )
        .is_err());
        assert!(M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            0,
            1,
            "minecraft:overworld".into(),
            0,
            64,
            0,
            "minecraft:air".into(),
            0,
            "minecraft:gold_block".into(),
            2091,
        )
        .is_err());
        assert!(M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            1,
            1,
            "Minecraft:overworld".into(),
            0,
            64,
            0,
            "minecraft:air".into(),
            0,
            "minecraft:gold_block".into(),
            2091,
        )
        .is_err());
        assert!(M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            1,
            1,
            "minecraft:overworld".into(),
            30_000_000,
            64,
            0,
            "minecraft:air".into(),
            0,
            "minecraft:gold_block".into(),
            2091,
        )
        .is_err());
        assert!(M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            1,
            1,
            "minecraft:overworld".into(),
            0,
            64,
            0,
            "minecraft:air".into(),
            0,
            "minecraft:gold_block".into(),
            1_048_576,
        )
        .is_err());
    }
}
