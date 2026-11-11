use std::time::Instant;

use uuid::Uuid;

const MAX_REGISTRY_KEY_BYTES: usize = 256;
const MAX_BLOCK_STATE_ID: i32 = 1_048_575;
const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;
pub const M3_PLAYER_ACTION_WORLD_RECEIPT_VERSION: u32 = 1;
pub const M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION: u32 = 2;
pub const M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION: u32 = 3;
pub const M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION: u32 = 4;
pub const M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION: u32 = 1;
pub const M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION: u32 = 2;
pub const M3_PLAYER_INVENTORY_CALLBACK_ID: &str =
    "rsfabric_m3_inventory_probe:player_block_break_after";
pub const M3_PLAYER_INVENTORY_PLACEMENT_ID: &str = "minecraft:vanilla_block_placement";
pub const M3_PLAYER_INVENTORY_DOMAIN_ID: &str = "player_inventory";

/// One allowlisted Java-owned inventory mutation observed beside its Rust action receipt.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3PlayerInventoryCallbackReceipt {
    version: u32,
    callback_id: String,
    domain_id: String,
    slot: u8,
    before_item_id: String,
    before_count: u8,
    after_item_id: String,
    after_count: u8,
}

impl M3PlayerInventoryCallbackReceipt {
    pub fn new_optional(
        version: u32,
        callback_id: String,
        domain_id: String,
        slot: u8,
        before_item_id: String,
        before_count: u8,
        after_item_id: String,
        after_count: u8,
    ) -> Result<Option<Self>, String> {
        if version == 0 {
            if callback_id.is_empty()
                && domain_id.is_empty()
                && slot == 0
                && before_item_id.is_empty()
                && before_count == 0
                && after_item_id.is_empty()
                && after_count == 0
            {
                return Ok(None);
            }
            return Err(
                "M3 inventory callback receipt fields must be empty when version is zero".into(),
            );
        }
        Self::new(
            version,
            callback_id,
            domain_id,
            slot,
            before_item_id,
            before_count,
            after_item_id,
            after_count,
        )
        .map(Some)
    }

    pub fn new(
        version: u32,
        callback_id: String,
        domain_id: String,
        slot: u8,
        before_item_id: String,
        before_count: u8,
        after_item_id: String,
        after_count: u8,
    ) -> Result<Self, String> {
        let callback_transition = version == M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION
            && callback_id == M3_PLAYER_INVENTORY_CALLBACK_ID
            && before_item_id == "minecraft:air"
            && before_count == 0
            && after_item_id == "minecraft:diamond"
            && after_count == 1;
        let placement_transition = version == M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION
            && callback_id == M3_PLAYER_INVENTORY_PLACEMENT_ID
            && before_item_id == "minecraft:stone"
            && before_count == 1
            && after_item_id == "minecraft:air"
            && after_count == 0;
        if (!callback_transition && !placement_transition)
            || domain_id != M3_PLAYER_INVENTORY_DOMAIN_ID
            || slot != 0
        {
            return Err(
                "M3 player inventory callback receipt is outside its versioned exact allowlist"
                    .into(),
            );
        }
        Ok(Self {
            version,
            callback_id,
            domain_id,
            slot,
            before_item_id,
            before_count,
            after_item_id,
            after_count,
        })
    }

    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn callback_id(&self) -> &str {
        &self.callback_id
    }

    pub fn domain_id(&self) -> &str {
        &self.domain_id
    }

    pub fn slot(&self) -> u8 {
        self.slot
    }

    pub fn before_item_id(&self) -> &str {
        &self.before_item_id
    }

    pub fn before_count(&self) -> u8 {
        self.before_count
    }

    pub fn after_item_id(&self) -> &str {
        &self.after_item_id
    }

    pub fn after_count(&self) -> u8 {
        self.after_count
    }
}

/// Rust action identity echoed with the result read back from the live Java world.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3PlayerActionWorldReceipt {
    version: u32,
    operation_sequence: u64,
    idempotency_key: Uuid,
    start_packet_sequence: u32,
    completion_packet_sequence: u32,
    before_block_id: String,
    before_block_state_id: i32,
    inventory_callback_receipt: Option<M3PlayerInventoryCallbackReceipt>,
}

impl M3PlayerActionWorldReceipt {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        version: u32,
        operation_sequence: u64,
        idempotency_key: Uuid,
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        before_block_id: String,
        before_block_state_id: i32,
    ) -> Result<Option<Self>, String> {
        Self::new_with_inventory_callback(
            version,
            operation_sequence,
            idempotency_key,
            start_packet_sequence,
            completion_packet_sequence,
            before_block_id,
            before_block_state_id,
            None,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new_with_inventory_callback(
        version: u32,
        operation_sequence: u64,
        idempotency_key: Uuid,
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        before_block_id: String,
        before_block_state_id: i32,
        inventory_callback_receipt: Option<M3PlayerInventoryCallbackReceipt>,
    ) -> Result<Option<Self>, String> {
        if version == 0 {
            if operation_sequence == 0
                && idempotency_key.is_nil()
                && start_packet_sequence == 0
                && completion_packet_sequence == 0
                && before_block_id.is_empty()
                && before_block_state_id == -1
                && inventory_callback_receipt.is_none()
            {
                return Ok(None);
            }
            return Err(
                "M3 player-action receipt fields must be empty when receipt version is zero".into(),
            );
        }
        if !matches!(
            version,
            M3_PLAYER_ACTION_WORLD_RECEIPT_VERSION
                | M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION
                | M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION
                | M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION
        ) {
            return Err("M3 player-action world receipt has an unsupported version".into());
        }
        let packet_sequence_matches = match version {
            M3_PLAYER_ACTION_WORLD_RECEIPT_VERSION => {
                completion_packet_sequence > start_packet_sequence
                    && inventory_callback_receipt.as_ref().is_none_or(|receipt| {
                        receipt.version() == M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION
                    })
            }
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION => {
                completion_packet_sequence > start_packet_sequence
                    && before_block_id != "minecraft:air"
                    && before_block_id != "minecraft:glass"
                    && before_block_state_id > 0
                    && inventory_callback_receipt.is_none()
            }
            M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION => {
                completion_packet_sequence > start_packet_sequence
                    && before_block_id == "minecraft:glass"
                    && before_block_state_id > 0
                    && inventory_callback_receipt.is_none()
            }
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION => {
                completion_packet_sequence == start_packet_sequence
                    && before_block_id == "minecraft:air"
                    && before_block_state_id == 0
                    && inventory_callback_receipt.as_ref().is_some_and(|receipt| {
                        receipt.version() == M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION
                    })
            }
            _ => false,
        };
        if operation_sequence == 0 || idempotency_key.is_nil() || !packet_sequence_matches {
            return Err(
                "M3 player-action receipt has an invalid identity or packet sequence".into(),
            );
        }
        if !valid_resource_key(&before_block_id) || before_block_id.len() > MAX_REGISTRY_KEY_BYTES {
            return Err("M3 player-action receipt has an invalid before-block identifier".into());
        }
        if !(0..=MAX_BLOCK_STATE_ID).contains(&before_block_state_id) {
            return Err(
                "M3 player-action receipt has an out-of-range before-block state ID".into(),
            );
        }
        Ok(Some(Self {
            version,
            operation_sequence,
            idempotency_key,
            start_packet_sequence,
            completion_packet_sequence,
            before_block_id,
            before_block_state_id,
            inventory_callback_receipt,
        }))
    }

    pub fn operation_sequence(&self) -> u64 {
        self.operation_sequence
    }

    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.idempotency_key
    }

    pub fn start_packet_sequence(&self) -> u32 {
        self.start_packet_sequence
    }

    pub fn completion_packet_sequence(&self) -> u32 {
        self.completion_packet_sequence
    }

    pub fn before_block_id(&self) -> &str {
        &self.before_block_id
    }

    pub fn before_block_state_id(&self) -> i32 {
        self.before_block_state_id
    }

    pub fn is_block_break_java_fallback(&self) -> bool {
        matches!(
            self.version,
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION
                | M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION
        )
    }

    pub fn has_valid_block_break_java_fallback_baseline(&self) -> bool {
        match self.version {
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION => {
                self.before_block_id != "minecraft:air"
                    && self.before_block_id != "minecraft:glass"
                    && self.before_block_state_id > 0
            }
            M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION => {
                self.before_block_id == "minecraft:glass" && self.before_block_state_id > 0
            }
            _ => false,
        }
    }

    pub fn inventory_callback_receipt(&self) -> Option<&M3PlayerInventoryCallbackReceipt> {
        self.inventory_callback_receipt.as_ref()
    }
}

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
    player_action_receipt: Option<M3PlayerActionWorldReceipt>,
    recorded_at: Instant,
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
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
    ) -> Result<Self, String> {
        Self::new_at(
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
            player_action_receipt,
            Instant::now(),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn new_at(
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
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
        recorded_at: Instant,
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
            player_action_receipt,
            recorded_at,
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

    pub fn player_action_receipt(&self) -> Option<&M3PlayerActionWorldReceipt> {
        self.player_action_receipt.as_ref()
    }

    pub(crate) fn recorded_at(&self) -> Instant {
        self.recorded_at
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

    use super::{
        M3PlayerActionWorldReceipt, M3PlayerInventoryCallbackReceipt, M3WorldSnapshot,
        M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION, M3_PLAYER_ACTION_WORLD_RECEIPT_VERSION,
        M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION,
        M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION, M3_PLAYER_INVENTORY_CALLBACK_ID,
        M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION, M3_PLAYER_INVENTORY_DOMAIN_ID,
        M3_PLAYER_INVENTORY_PLACEMENT_ID, M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
        MAX_BLOCK_STATE_ID,
    };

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
            None,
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
        assert_eq!(snapshot.player_action_receipt(), None);
    }

    #[test]
    fn action_receipt_is_versioned_and_retains_the_exact_rust_operation_identity() {
        let action = M3PlayerActionWorldReceipt::new(
            1,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            21,
        )
        .unwrap()
        .unwrap();
        let mut arguments = snapshot_arguments();
        arguments.player_action_receipt = Some(action);
        let snapshot = arguments.build().unwrap();
        let receipt = snapshot.player_action_receipt().unwrap();
        assert_eq!(receipt.operation_sequence(), 12);
        assert_eq!(receipt.idempotency_key(), Uuid::from_u128(7));
        assert_eq!(receipt.start_packet_sequence(), 33);
        assert_eq!(receipt.completion_packet_sequence(), 34);
        assert_eq!(receipt.before_block_id(), "minecraft:glass");
        assert_eq!(receipt.before_block_state_id(), 21);
    }

    #[test]
    fn java_fallback_receipt_requires_its_reason_specific_baseline_and_no_inventory_callback() {
        let receipt = M3PlayerActionWorldReceipt::new(
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:gold_block".into(),
            34,
        )
        .unwrap()
        .unwrap();
        assert_eq!(receipt.before_block_id(), "minecraft:gold_block");

        for (block_id, state_id) in [("minecraft:air", 0), ("minecraft:glass", 21)] {
            assert!(M3PlayerActionWorldReceipt::new(
                M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
                12,
                Uuid::from_u128(7),
                33,
                34,
                block_id.into(),
                state_id,
            )
            .is_err());
        }
        assert!(M3PlayerActionWorldReceipt::new(
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:gold_block".into(),
            34,
        )
        .unwrap()
        .is_some());

        let callback_fallback = M3PlayerActionWorldReceipt::new(
            M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION,
            13,
            Uuid::from_u128(8),
            35,
            36,
            "minecraft:glass".into(),
            21,
        )
        .unwrap()
        .unwrap();
        assert!(callback_fallback.is_block_break_java_fallback());
        assert!(callback_fallback.has_valid_block_break_java_fallback_baseline());
        for (block_id, state_id) in [("minecraft:air", 0), ("minecraft:gold_block", 34)] {
            assert!(M3PlayerActionWorldReceipt::new(
                M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION,
                13,
                Uuid::from_u128(8),
                35,
                36,
                block_id.into(),
                state_id,
            )
            .is_err());
        }
        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION,
            13,
            Uuid::from_u128(8),
            35,
            36,
            "minecraft:glass".into(),
            21,
            Some(
                M3PlayerInventoryCallbackReceipt::new(
                    M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION,
                    M3_PLAYER_INVENTORY_CALLBACK_ID.into(),
                    M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
                    0,
                    "minecraft:air".into(),
                    0,
                    "minecraft:diamond".into(),
                    1,
                )
                .unwrap()
            ),
        )
        .is_err());
    }

    #[test]
    fn inventory_callback_receipt_accepts_only_its_versioned_single_slot_transition() {
        let inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_CALLBACK_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:air".into(),
            0,
            "minecraft:diamond".into(),
            1,
        )
        .unwrap();
        let action = M3PlayerActionWorldReceipt::new_with_inventory_callback(
            1,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            21,
            Some(inventory),
        )
        .unwrap()
        .unwrap();
        let receipt = action.inventory_callback_receipt().unwrap();
        assert_eq!(
            receipt.version(),
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION
        );
        assert_eq!(receipt.callback_id(), M3_PLAYER_INVENTORY_CALLBACK_ID);
        assert_eq!(receipt.domain_id(), M3_PLAYER_INVENTORY_DOMAIN_ID);
        assert_eq!(receipt.slot(), 0);
        assert_eq!(receipt.before_item_id(), "minecraft:air");
        assert_eq!(receipt.before_count(), 0);
        assert_eq!(receipt.after_item_id(), "minecraft:diamond");
        assert_eq!(receipt.after_count(), 1);
    }

    #[test]
    fn inventory_callback_receipt_rejects_version_callback_domain_slot_and_stack_changes() {
        let mut cases = vec![
            (
                0,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1,
            ),
            (
                2,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1,
            ),
            (
                1,
                "rsfabric:other_callback",
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1,
            ),
            (
                1,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                "player_xp",
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1,
            ),
            (
                1,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                1,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1,
            ),
            (
                1,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:glass",
                1,
                "minecraft:diamond",
                1,
            ),
            (
                1,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                2,
            ),
            (
                1,
                M3_PLAYER_INVENTORY_CALLBACK_ID,
                M3_PLAYER_INVENTORY_DOMAIN_ID,
                0,
                "minecraft:air",
                0,
                "minecraft:gold_ingot",
                1,
            ),
        ];
        for (version, callback, domain, slot, before, before_count, after, after_count) in
            cases.drain(..)
        {
            assert!(M3PlayerInventoryCallbackReceipt::new(
                version,
                callback.into(),
                domain.into(),
                slot,
                before.into(),
                before_count,
                after.into(),
                after_count,
            )
            .is_err());
        }
    }

    #[test]
    fn placement_receipt_requires_one_exact_stone_consumption_and_same_packet_sequence() {
        let inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_PLACEMENT_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:stone".into(),
            1,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let action = M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            44,
            "minecraft:air".into(),
            0,
            Some(inventory),
        )
        .unwrap()
        .unwrap();

        assert_eq!(action.version(), M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION);
        assert_eq!(action.start_packet_sequence(), 44);
        assert_eq!(action.completion_packet_sequence(), 44);
        assert_eq!(action.before_block_id(), "minecraft:air");
        let inventory = action.inventory_callback_receipt().unwrap();
        assert_eq!(
            inventory.version(),
            M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION
        );
        assert_eq!(inventory.callback_id(), M3_PLAYER_INVENTORY_PLACEMENT_ID);
        assert_eq!(inventory.before_item_id(), "minecraft:stone");
        assert_eq!(inventory.before_count(), 1);
        assert_eq!(inventory.after_item_id(), "minecraft:air");
        assert_eq!(inventory.after_count(), 0);
    }

    #[test]
    fn placement_receipt_rejects_missing_inventory_wrong_baseline_and_two_packet_sequences() {
        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            44,
            "minecraft:air".into(),
            0,
            None,
        )
        .is_err());

        let inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_PLACEMENT_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:stone".into(),
            1,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            45,
            "minecraft:air".into(),
            0,
            Some(inventory.clone()),
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            44,
            "minecraft:glass".into(),
            21,
            Some(inventory.clone()),
        )
        .is_err());

        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_ACTION_WORLD_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            45,
            "minecraft:glass".into(),
            21,
            Some(inventory.clone()),
        )
        .is_err());

        let break_inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_CALLBACK_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:air".into(),
            0,
            "minecraft:diamond".into(),
            1,
        )
        .unwrap();
        assert!(M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            12,
            Uuid::from_u128(7),
            44,
            44,
            "minecraft:air".into(),
            0,
            Some(break_inventory),
        )
        .is_err());
    }

    #[test]
    fn action_receipt_rejects_unknown_versions_incomplete_identity_and_reordered_packets() {
        assert!(M3PlayerActionWorldReceipt::new(
            2,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            21
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            1,
            0,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            21
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            1,
            12,
            Uuid::nil(),
            33,
            34,
            "minecraft:glass".into(),
            21
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            1,
            12,
            Uuid::from_u128(7),
            34,
            34,
            "minecraft:glass".into(),
            21
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            1,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "Minecraft:glass".into(),
            21
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            1,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            MAX_BLOCK_STATE_ID + 1
        )
        .is_err());
        assert!(M3PlayerActionWorldReceipt::new(
            0,
            12,
            Uuid::from_u128(7),
            33,
            34,
            "minecraft:glass".into(),
            21
        )
        .is_err());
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
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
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
                self.player_action_receipt,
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
            player_action_receipt: None,
        }
    }
}
