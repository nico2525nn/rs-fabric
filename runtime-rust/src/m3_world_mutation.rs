use std::collections::BTreeMap;

use uuid::Uuid;

use crate::m3_world_authority_checkpoint::{
    M3WorldAuthorityCheckpoint, M3WorldCellKey, MAX_TRACKED_M3_WORLD_CELLS,
};
use crate::m3_world_commit::M3WorldCommitReceipt;

const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;
const MAX_RESOURCE_KEY_BYTES: usize = 256;
pub(crate) const M3_OVERWORLD_DIMENSION: &str = "minecraft:overworld";
pub(crate) const M3_NETHER_DIMENSION: &str = "minecraft:the_nether";
pub(crate) const M3_END_DIMENSION: &str = "minecraft:the_end";
pub(crate) const M3_PLAYER_BLOCK_BREAK_CALLBACK_ID: &str = "rsfabric:player-block-break-after";

pub(crate) fn is_supported_m3_dimension(dimension: &str) -> bool {
    matches!(
        dimension,
        M3_OVERWORLD_DIMENSION | M3_NETHER_DIMENSION | M3_END_DIMENSION
    )
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct M3PlayerActionStartObservation {
    pub(crate) world_id: Uuid,
    pub(crate) epoch: Uuid,
    pub(crate) operation_sequence: u64,
    pub(crate) idempotency_key: Uuid,
    pub(crate) session_generation: u64,
    pub(crate) player_uuid: Uuid,
    pub(crate) dimension: String,
    pub(crate) position: (i32, i32, i32),
    pub(crate) start_packet_sequence: u32,
    pub(crate) result_block_id: String,
    pub(crate) block_id: String,
    pub(crate) block_state_id: i32,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct M3WorldBlockState {
    pub(crate) world_id: Uuid,
    pub(crate) dimension: String,
    pub(crate) position: (i32, i32, i32),
    pub(crate) block_id: String,
    pub(crate) block_state_id: i32,
    pub(crate) revision: u64,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct M3WorldBlockMutation {
    pub(crate) tick_sequence: u64,
    pub(crate) epoch: Uuid,
    pub(crate) tick_idempotency_key: Uuid,
    pub(crate) operation_sequence: u64,
    pub(crate) idempotency_key: Uuid,
    /// Global durable revision observed before this cell mutation was prepared.
    pub(crate) expected_world_revision: u64,
    pub(crate) before: M3WorldBlockState,
    pub(crate) vanilla_after: M3WorldBlockState,
    pub(crate) after: M3WorldBlockState,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum M3WorldMutationError {
    InvalidIdentity,
    InvalidPosition,
    InvalidBlockState,
    UnsupportedTransition,
    StartObservationMismatch,
    ExistingStateMismatch,
    MutationAlreadyPending,
    RevisionMismatch,
    IncompleteCheckpoint,
    CapacityExceeded,
    CheckpointExceeded,
    ReceiptMismatch,
}

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub(crate) struct M3WorldBlockAuthority {
    /// Rust-owned states for cells changed through this bounded mutation path.
    cells: BTreeMap<M3WorldCellKey, M3WorldBlockState>,
    /// Most recently applied state, retained as a logging view of `cells`.
    current: Option<M3WorldBlockState>,
    start: Option<M3PlayerActionStartObservation>,
    /// Exact target state bound to `start`; a known cell comes from Rust's cell map.
    start_state: Option<M3WorldBlockState>,
    start_world_revision: Option<u64>,
    pending: Option<M3WorldBlockMutation>,
    write_authorized: bool,
    callback_write_authorized: bool,
    applied_world_revision: u64,
    durable_world_revision: u64,
    /// Legacy receipt-only saves cannot prove that every previously Rust-mutated cell is restored.
    checkpoint_incomplete: bool,
}

impl M3WorldBlockAuthority {
    pub(crate) fn is_pristine_empty(&self) -> bool {
        self.cells.is_empty()
            && self.current.is_none()
            && self.start.is_none()
            && self.start_state.is_none()
            && self.start_world_revision.is_none()
            && self.pending.is_none()
            && !self.write_authorized
            && !self.callback_write_authorized
            && self.applied_world_revision == 0
            && self.durable_world_revision == 0
            && !self.checkpoint_incomplete
    }

    #[cfg(any(test, feature = "jvm-callback"))]
    pub(crate) fn observe_player_action_start(
        &mut self,
        observation: M3PlayerActionStartObservation,
        durable_revision: u64,
    ) -> Result<(), M3WorldMutationError> {
        validate_identity(
            observation.world_id,
            observation.epoch,
            observation.operation_sequence,
            observation.idempotency_key,
            observation.session_generation,
            observation.player_uuid,
        )?;
        validate_position(observation.position)?;
        validate_block_state(&observation.block_id, observation.block_state_id)?;
        let supported_baseline = match observation.result_block_id.as_str() {
            "minecraft:air" | "minecraft:gold_block" => {
                observation.block_id == "minecraft:glass" && observation.block_state_id > 0
            }
            "minecraft:stone" => {
                observation.block_id == "minecraft:air" && observation.block_state_id == 0
            }
            _ => false,
        };
        if !is_supported_m3_dimension(&observation.dimension)
            || observation.start_packet_sequence == u32::MAX
            || !supported_baseline
        {
            return Err(M3WorldMutationError::UnsupportedTransition);
        }
        if self.start.is_some() || self.pending.is_some() {
            return Err(M3WorldMutationError::MutationAlreadyPending);
        }
        if self.checkpoint_incomplete {
            return Err(M3WorldMutationError::IncompleteCheckpoint);
        }
        if durable_revision != self.durable_world_revision
            || self.applied_world_revision != self.durable_world_revision
            || self
                .cells
                .values()
                .any(|cell| cell.world_id != observation.world_id)
        {
            return Err(M3WorldMutationError::RevisionMismatch);
        }

        let key = M3WorldCellKey::new(
            observation.world_id,
            observation.dimension.clone(),
            observation.position,
        );
        let observed_state = if let Some(current) = self.cells.get(&key) {
            if current.block_id != observation.block_id
                || current.block_state_id != observation.block_state_id
                || current.revision > durable_revision
            {
                return Err(M3WorldMutationError::ExistingStateMismatch);
            }
            current.clone()
        } else {
            if self.cells.len() >= MAX_TRACKED_M3_WORLD_CELLS {
                return Err(M3WorldMutationError::CapacityExceeded);
            }
            M3WorldBlockState {
                world_id: observation.world_id,
                dimension: observation.dimension.clone(),
                position: observation.position,
                block_id: observation.block_id.clone(),
                block_state_id: observation.block_state_id,
                revision: durable_revision,
            }
        };
        self.start = Some(observation);
        self.start_state = Some(observed_state);
        self.start_world_revision = Some(durable_revision);
        Ok(())
    }

    /// Computes the only mutation this bounded owner currently supports: a verified,
    /// empty-hand Survival break of the exact observed vanilla-dimension glass block.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn prepare_vanilla_glass_break(
        &mut self,
        tick_sequence: u64,
        tick_idempotency_key: Uuid,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        before_block_id: &str,
        before_block_state_id: i32,
        main_hand_empty: bool,
        off_hand_empty: bool,
        survival_mode: bool,
        result_block_id: &str,
        result_block_state_id: i32,
        revision: u64,
    ) -> Result<M3WorldBlockMutation, M3WorldMutationError> {
        if self.pending.is_some() {
            return Err(M3WorldMutationError::MutationAlreadyPending);
        }
        let start = self
            .start
            .as_ref()
            .ok_or(M3WorldMutationError::StartObservationMismatch)?;
        let before = self
            .start_state
            .as_ref()
            .ok_or(M3WorldMutationError::ExistingStateMismatch)?;
        let valid = tick_sequence > 0
            && start.operation_sequence == operation_sequence
            && start.idempotency_key == idempotency_key
            && start.session_generation == session_generation
            && start.player_uuid == player_uuid
            && start.position == position
            && start.start_packet_sequence == start_packet_sequence
            && completion_packet_sequence > start_packet_sequence
            && before.world_id == start.world_id
            && before.dimension == start.dimension
            && before.position == position
            && before.block_id == before_block_id
            && before.block_state_id == before_block_state_id
            && before.block_id == "minecraft:glass"
            && before.block_state_id > 0
            && start.result_block_id == result_block_id
            && main_hand_empty
            && off_hand_empty
            && survival_mode
            && matches!(result_block_id, "minecraft:air" | "minecraft:gold_block")
            && (0..=1_048_575).contains(&result_block_state_id)
            && if result_block_id == "minecraft:air" {
                result_block_state_id == 0
            } else {
                result_block_state_id > 0
            }
            && self
                .start_world_revision
                .is_some_and(|world_revision| world_revision.checked_add(1) == Some(revision));
        if !valid {
            return Err(M3WorldMutationError::UnsupportedTransition);
        }

        let vanilla_after = M3WorldBlockState {
            world_id: before.world_id,
            dimension: before.dimension.clone(),
            position: before.position,
            block_id: "minecraft:air".into(),
            block_state_id: 0,
            revision,
        };
        let mutation = M3WorldBlockMutation {
            tick_sequence,
            epoch: start.epoch,
            tick_idempotency_key,
            operation_sequence,
            idempotency_key,
            expected_world_revision: self
                .start_world_revision
                .ok_or(M3WorldMutationError::RevisionMismatch)?,
            before: before.clone(),
            vanilla_after,
            after: M3WorldBlockState {
                world_id: before.world_id,
                dimension: before.dimension.clone(),
                position: before.position,
                block_id: result_block_id.to_owned(),
                block_state_id: result_block_state_id,
                revision,
            },
        };
        self.pending = Some(mutation.clone());
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(mutation)
    }

    /// Prepares one Vanilla Stone placement into an exact Rust-observed Air cell.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn prepare_vanilla_stone_placement(
        &mut self,
        tick_sequence: u64,
        tick_idempotency_key: Uuid,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        packet_sequence: u32,
        before_block_id: &str,
        before_block_state_id: i32,
        main_hand_item_id: &str,
        main_hand_count: u8,
        off_hand_item_id: &str,
        off_hand_count: u8,
        survival_mode: bool,
        result_block_id: &str,
        result_block_state_id: i32,
        revision: u64,
    ) -> Result<M3WorldBlockMutation, M3WorldMutationError> {
        if self.pending.is_some() {
            return Err(M3WorldMutationError::MutationAlreadyPending);
        }
        let start = self
            .start
            .as_ref()
            .ok_or(M3WorldMutationError::StartObservationMismatch)?;
        let before = self
            .start_state
            .as_ref()
            .ok_or(M3WorldMutationError::ExistingStateMismatch)?;
        let valid = tick_sequence > 0
            && start.operation_sequence == operation_sequence
            && start.idempotency_key == idempotency_key
            && start.session_generation == session_generation
            && start.player_uuid == player_uuid
            && start.position == position
            && start.start_packet_sequence == packet_sequence
            && before.world_id == start.world_id
            && before.dimension == start.dimension
            && before.position == position
            && before.block_id == before_block_id
            && before.block_state_id == before_block_state_id
            && before.block_id == "minecraft:air"
            && before.block_state_id == 0
            && start.result_block_id == "minecraft:stone"
            && main_hand_item_id == "minecraft:stone"
            && main_hand_count == 1
            && off_hand_item_id == "minecraft:air"
            && off_hand_count == 0
            && survival_mode
            && result_block_id == "minecraft:stone"
            && (1..=1_048_575).contains(&result_block_state_id)
            && self
                .start_world_revision
                .is_some_and(|world_revision| world_revision.checked_add(1) == Some(revision));
        if !valid {
            return Err(M3WorldMutationError::UnsupportedTransition);
        }

        let after = M3WorldBlockState {
            world_id: before.world_id,
            dimension: before.dimension.clone(),
            position: before.position,
            block_id: "minecraft:stone".into(),
            block_state_id: result_block_state_id,
            revision,
        };
        let mutation = M3WorldBlockMutation {
            tick_sequence,
            epoch: start.epoch,
            tick_idempotency_key,
            operation_sequence,
            idempotency_key,
            expected_world_revision: self
                .start_world_revision
                .ok_or(M3WorldMutationError::RevisionMismatch)?,
            before: before.clone(),
            vanilla_after: after.clone(),
            after,
        };
        self.pending = Some(mutation.clone());
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(mutation)
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn authorize_pending_write(
        &mut self,
        tick_sequence: u64,
        world_id: Uuid,
        epoch: Uuid,
        dimension: &str,
        position: (i32, i32, i32),
        before_block_id: &str,
        before_block_state_id: i32,
        after_block_id: &str,
        after_block_state_id: i32,
    ) -> Result<(), M3WorldMutationError> {
        let Some(pending) = self.pending.as_ref() else {
            return Err(M3WorldMutationError::ReceiptMismatch);
        };
        let key = M3WorldCellKey::from_state(&pending.before);
        let cell_baseline_matches = self.cells.get(&key).map_or(
            self.cells.len() < MAX_TRACKED_M3_WORLD_CELLS
                && pending.before.revision == pending.expected_world_revision,
            |current| {
                current.world_id == pending.before.world_id
                    && current.dimension == pending.before.dimension
                    && current.position == pending.before.position
                    && current.block_id == pending.before.block_id
                    && current.block_state_id == pending.before.block_state_id
                    && current.revision <= pending.expected_world_revision
            },
        );
        let baseline_matches = !self.checkpoint_incomplete
            && self.durable_world_revision == pending.expected_world_revision
            && self.applied_world_revision == pending.expected_world_revision
            && self.start_world_revision == Some(pending.expected_world_revision)
            && cell_baseline_matches;
        if self.write_authorized
            || !baseline_matches
            || pending.tick_sequence != tick_sequence
            || pending.before.world_id != world_id
            || pending.epoch != epoch
            || pending.before.dimension != dimension
            || pending.before.position != position
            || pending.before.block_id != before_block_id
            || pending.before.block_state_id != before_block_state_id
            || pending.vanilla_after.block_id != after_block_id
            || pending.vanilla_after.block_state_id != after_block_state_id
            || self.start_state.as_ref() != Some(&pending.before)
        {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        let mut candidate_cells = self.cells.clone();
        candidate_cells.insert(key.clone(), pending.after.clone());
        M3WorldAuthorityCheckpoint::new(
            pending.after.world_id,
            pending.after.revision,
            true,
            candidate_cells.values().cloned().collect(),
        )
        .map_err(|_| M3WorldMutationError::CheckpointExceeded)?;
        // This method is called by the exact Java projection boundary before the
        // vanilla setter body is allowed to run. Advance Rust's canonical cell
        // before Java materializes the committed result. The candidate map has also
        // passed the persisted-byte bound, so an oversized checkpoint is rejected
        // before the Java setter can change a chunk or enqueue its region write.
        self.cells.insert(key, pending.after.clone());
        self.current = Some(pending.after.clone());
        self.applied_world_revision = pending.after.revision;
        self.write_authorized = true;
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) fn authorize_pending_callback_write(
        &mut self,
        tick_sequence: u64,
        world_id: Uuid,
        epoch: Uuid,
        dimension: &str,
        position: (i32, i32, i32),
        callback_id: &str,
        before_block_id: &str,
        before_block_state_id: i32,
        after_block_id: &str,
        after_block_state_id: i32,
    ) -> Result<(), M3WorldMutationError> {
        let pending = self
            .pending
            .as_ref()
            .ok_or(M3WorldMutationError::ReceiptMismatch)?;
        if !self.write_authorized
            || self.callback_write_authorized
            || callback_id != M3_PLAYER_BLOCK_BREAK_CALLBACK_ID
            || pending.after.block_id != "minecraft:gold_block"
            || pending.tick_sequence != tick_sequence
            || pending.before.world_id != world_id
            || pending.epoch != epoch
            || pending.before.dimension != dimension
            || pending.before.position != position
            || pending.vanilla_after.block_id != before_block_id
            || pending.vanilla_after.block_state_id != before_block_state_id
            || pending.after.block_id != after_block_id
            || pending.after.block_state_id != after_block_state_id
            || self.start_state.as_ref() != Some(&pending.before)
        {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        self.callback_write_authorized = true;
        Ok(())
    }

    pub(crate) fn record_applied_receipt(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        if !self.write_authorized {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        let pending = self
            .pending
            .as_ref()
            .ok_or(M3WorldMutationError::ReceiptMismatch)?;
        let matches = receipt.world_id() == pending.before.world_id
            && receipt.epoch() == pending.epoch
            && receipt.sequence() == pending.tick_sequence
            && receipt.revision() == pending.after.revision
            && receipt.idempotency_key() == pending.tick_idempotency_key
            && receipt.dimension() == pending.before.dimension
            && receipt.position() == pending.before.position
            && receipt.before_block()
                == (
                    pending.before.block_id.as_str(),
                    pending.before.block_state_id,
                )
            && receipt.after_block()
                == (
                    pending.after.block_id.as_str(),
                    pending.after.block_state_id,
                );
        let callback_authorization_matches =
            pending.after.block_id != "minecraft:gold_block" || self.callback_write_authorized;
        if !matches || !callback_authorization_matches {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        if self.current.as_ref() != Some(&pending.after)
            || self.cells.get(&M3WorldCellKey::from_state(&pending.after)) != Some(&pending.after)
            || self.applied_world_revision != receipt.revision()
        {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        self.pending = None;
        self.start = None;
        self.start_state = None;
        self.start_world_revision = None;
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(())
    }

    pub(crate) fn cancel_player_action_start(
        &mut self,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
    ) -> Result<(), M3WorldMutationError> {
        let start = self
            .start
            .as_ref()
            .ok_or(M3WorldMutationError::StartObservationMismatch)?;
        if self.pending.is_some()
            || start.operation_sequence != operation_sequence
            || start.idempotency_key != idempotency_key
            || start.session_generation != session_generation
            || start.player_uuid != player_uuid
            || start.position != position
            || start.start_packet_sequence != start_packet_sequence
        {
            return Err(M3WorldMutationError::StartObservationMismatch);
        }
        self.start = None;
        self.start_state = None;
        self.start_world_revision = None;
        self.write_authorized = false;
        Ok(())
    }

    pub(crate) fn restore_durable_baseline(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        let state = self.validated_durable_baseline_state(receipt)?;
        self.cells.clear();
        self.cells
            .insert(M3WorldCellKey::from_state(&state), state.clone());
        self.current = Some(state);
        self.applied_world_revision = receipt.revision();
        self.durable_world_revision = receipt.revision();
        self.checkpoint_incomplete = true;
        self.start = None;
        self.start_state = None;
        self.start_world_revision = None;
        self.pending = None;
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(())
    }

    /// Restores only the durable revision after Java owns subsequent world writes. The receipt
    /// remains a commit baseline, but its cell is deliberately not admitted into the Rust map.
    pub(crate) fn restore_java_owned_baseline(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        let _receipt_state = self.validated_durable_baseline_state(receipt)?;
        self.cells.clear();
        self.current = None;
        self.applied_world_revision = receipt.revision();
        self.durable_world_revision = receipt.revision();
        self.checkpoint_incomplete = true;
        self.start = None;
        self.start_state = None;
        self.start_world_revision = None;
        self.pending = None;
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(())
    }

    fn validated_durable_baseline_state(
        &self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<M3WorldBlockState, M3WorldMutationError> {
        if receipt.world_id().is_nil()
            || receipt.epoch().is_nil()
            || receipt.sequence() == 0
            || receipt.revision() == 0
            || receipt.idempotency_key().is_nil()
        {
            return Err(M3WorldMutationError::InvalidIdentity);
        }
        validate_position(receipt.position())?;
        let (block_id, block_state_id) = receipt.after_block();
        validate_block_state(block_id, block_state_id)?;
        if !is_supported_m3_dimension(receipt.dimension()) || self.pending.is_some() {
            return Err(M3WorldMutationError::UnsupportedTransition);
        }
        Ok(M3WorldBlockState {
            world_id: receipt.world_id(),
            dimension: receipt.dimension().to_owned(),
            position: receipt.position(),
            block_id: block_id.to_owned(),
            block_state_id,
            revision: receipt.revision(),
        })
    }

    pub(crate) fn restore_checkpoint(
        &mut self,
        checkpoint: &M3WorldAuthorityCheckpoint,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        if self.start.is_some()
            || self.pending.is_some()
            || self.applied_world_revision != receipt.revision()
            || self.durable_world_revision != receipt.revision()
            || checkpoint.world_id() != receipt.world_id()
            || checkpoint.world_revision() > receipt.revision()
        {
            return Err(M3WorldMutationError::RevisionMismatch);
        }
        let receipt_state = M3WorldBlockState {
            world_id: receipt.world_id(),
            dimension: receipt.dimension().to_owned(),
            position: receipt.position(),
            block_id: receipt.after_block().0.to_owned(),
            block_state_id: receipt.after_block().1,
            revision: receipt.revision(),
        };
        let receipt_key = M3WorldCellKey::from_state(&receipt_state);
        let mut cells = checkpoint
            .cells()
            .iter()
            .cloned()
            .map(|cell| (M3WorldCellKey::from_state(&cell), cell))
            .collect::<BTreeMap<_, _>>();
        let mut complete = checkpoint.is_complete();
        if checkpoint.world_revision() == receipt.revision() {
            if cells.get(&receipt_key) != Some(&receipt_state) {
                return Err(M3WorldMutationError::ReceiptMismatch);
            }
        } else if complete && checkpoint.world_revision().checked_add(1) == Some(receipt.revision())
        {
            if let Some(previous) = cells.get(&receipt_key) {
                if previous.block_id != receipt.before_block().0
                    || previous.block_state_id != receipt.before_block().1
                {
                    return Err(M3WorldMutationError::ExistingStateMismatch);
                }
            }
            if cells.len() >= MAX_TRACKED_M3_WORLD_CELLS && !cells.contains_key(&receipt_key) {
                return Err(M3WorldMutationError::CapacityExceeded);
            }
            cells.insert(receipt_key.clone(), receipt_state.clone());
        } else {
            return Err(M3WorldMutationError::RevisionMismatch);
        }
        if !complete && cells.get(&receipt_key) != Some(&receipt_state) {
            // A receipt-only migration can establish only the newest cell; it must not imply
            // that older Rust-owned cells were restored.
            cells.clear();
            cells.insert(receipt_key.clone(), receipt_state.clone());
            complete = false;
        }
        M3WorldAuthorityCheckpoint::new(
            receipt.world_id(),
            receipt.revision(),
            complete,
            cells.values().cloned().collect(),
        )
        .map_err(|_| M3WorldMutationError::CheckpointExceeded)?;
        self.cells = cells;
        self.current = self
            .cells
            .values()
            .max_by_key(|cell| cell.revision)
            .cloned();
        self.applied_world_revision = receipt.revision();
        self.durable_world_revision = receipt.revision();
        self.checkpoint_incomplete = !complete;
        Ok(())
    }

    /// Reconstructs the only complete receipt-only baseline that can be proven: revision 1
    /// has no earlier M3 world commits, so its exact committed cell is the complete initial map.
    /// This is used after a crash between the first forced region write and participant
    /// checkpoint promotion. Later receipt-only baselines remain fail-closed because they may
    /// omit earlier Rust-owned cells.
    pub(crate) fn reconstruct_initial_checkpoint(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<String, M3WorldMutationError> {
        if receipt.revision() != 1
            || self.start.is_some()
            || self.pending.is_some()
            || self.applied_world_revision != receipt.revision()
            || self.durable_world_revision != receipt.revision()
            || !self.checkpoint_incomplete
        {
            return Err(M3WorldMutationError::RevisionMismatch);
        }
        let key = M3WorldCellKey::new(
            receipt.world_id(),
            receipt.dimension().to_owned(),
            receipt.position(),
        );
        let state_matches = self.cells.get(&key).is_some_and(|cell| {
            cell.world_id == receipt.world_id()
                && cell.dimension == receipt.dimension()
                && cell.position == receipt.position()
                && cell.block_id == receipt.after_block().0
                && cell.block_state_id == receipt.after_block().1
                && cell.revision == receipt.revision()
        });
        if self.cells.len() != 1 || !state_matches || self.current.as_ref() != self.cells.get(&key)
        {
            return Err(M3WorldMutationError::ReceiptMismatch);
        }
        let checkpoint = M3WorldAuthorityCheckpoint::new(
            receipt.world_id(),
            receipt.revision(),
            true,
            self.cells.values().cloned().collect(),
        )
        .map_err(|_| M3WorldMutationError::CheckpointExceeded)?;
        self.checkpoint_incomplete = false;
        Ok(checkpoint.encode_persisted())
    }

    pub(crate) fn encode_checkpoint_for_receipt(
        &self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<String, String> {
        let key = M3WorldCellKey::new(
            receipt.world_id(),
            receipt.dimension().to_owned(),
            receipt.position(),
        );
        let latest_state_matches = self.cells.get(&key).is_some_and(|cell| {
            cell.block_id == receipt.after_block().0
                && cell.block_state_id == receipt.after_block().1
                && cell.revision == receipt.revision()
        });
        if self.checkpoint_incomplete
            || self.pending.is_some()
            || self.start.is_some()
            || self.applied_world_revision != receipt.revision()
            || self.durable_world_revision >= receipt.revision()
            || !latest_state_matches
        {
            return Err("M3 Rust world authority cannot checkpoint this applied receipt".into());
        }
        M3WorldAuthorityCheckpoint::new(
            receipt.world_id(),
            receipt.revision(),
            true,
            self.cells.values().cloned().collect(),
        )
        .map(|checkpoint| checkpoint.encode_persisted())
    }

    pub(crate) fn record_durable_receipt(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        if self.checkpoint_incomplete {
            if self.pending.is_some()
                || self.start.is_some()
                || receipt.revision() != self.applied_world_revision
                || receipt.revision() <= self.durable_world_revision
            {
                return Err(M3WorldMutationError::RevisionMismatch);
            }
            self.durable_world_revision = receipt.revision();
            return Ok(());
        }
        let key = M3WorldCellKey::new(
            receipt.world_id(),
            receipt.dimension().to_owned(),
            receipt.position(),
        );
        let cell_matches = self.cells.get(&key).is_some_and(|cell| {
            cell.block_id == receipt.after_block().0
                && cell.block_state_id == receipt.after_block().1
                && cell.revision == receipt.revision()
        });
        if self.checkpoint_incomplete
            || receipt.revision() != self.applied_world_revision
            || receipt.revision() <= self.durable_world_revision
            || !cell_matches
        {
            return Err(M3WorldMutationError::RevisionMismatch);
        }
        self.durable_world_revision = receipt.revision();
        Ok(())
    }

    pub(crate) fn invalidate_checkpoint_for_java_write(
        &mut self,
    ) -> Result<(), M3WorldMutationError> {
        if self.pending.is_some() || self.start.is_some() {
            return Err(M3WorldMutationError::MutationAlreadyPending);
        }
        self.cells.clear();
        self.current = None;
        self.checkpoint_incomplete = true;
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(())
    }

    pub(crate) fn record_java_owned_receipt(
        &mut self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<(), M3WorldMutationError> {
        if self.pending.is_some()
            || self.start.is_some()
            || !is_supported_m3_dimension(receipt.dimension())
            || receipt.revision() != self.applied_world_revision.checked_add(1).unwrap_or(0)
            || receipt.revision() <= self.durable_world_revision
        {
            return Err(M3WorldMutationError::RevisionMismatch);
        }
        validate_position(receipt.position())?;
        let (block_id, block_state_id) = receipt.after_block();
        validate_block_state(block_id, block_state_id)?;
        self.cells.clear();
        self.current = Some(M3WorldBlockState {
            world_id: receipt.world_id(),
            dimension: receipt.dimension().to_owned(),
            position: receipt.position(),
            block_id: block_id.to_owned(),
            block_state_id,
            revision: receipt.revision(),
        });
        self.applied_world_revision = receipt.revision();
        self.checkpoint_incomplete = true;
        self.write_authorized = false;
        self.callback_write_authorized = false;
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn durable_revision(&self) -> u64 {
        self.durable_world_revision
    }

    #[cfg(test)]
    pub(crate) fn encode_checkpoint(&self) -> Result<String, String> {
        if self.checkpoint_incomplete {
            return Err("M3 Rust world authority checkpoint is incomplete".into());
        }
        M3WorldAuthorityCheckpoint::new(
            self.current
                .as_ref()
                .map(|current| current.world_id)
                .or_else(|| self.cells.values().next().map(|cell| cell.world_id))
                .ok_or_else(|| {
                    "M3 Rust world authority checkpoint has no world identity".to_owned()
                })?,
            self.applied_world_revision,
            true,
            self.cells.values().cloned().collect(),
        )
        .map(|checkpoint| checkpoint.encode_persisted())
    }

    pub(crate) fn current(&self) -> Option<&M3WorldBlockState> {
        self.current.as_ref()
    }

    pub(crate) fn pending_dimension_for_tick(&self, tick_sequence: u64) -> Option<&str> {
        self.pending
            .as_ref()
            .filter(|mutation| mutation.tick_sequence == tick_sequence)
            .map(|mutation| mutation.before.dimension.as_str())
    }
}

#[cfg(any(test, feature = "jvm-callback"))]
fn validate_identity(
    world_id: Uuid,
    epoch: Uuid,
    operation_sequence: u64,
    idempotency_key: Uuid,
    session_generation: u64,
    player_uuid: Uuid,
) -> Result<(), M3WorldMutationError> {
    if world_id.is_nil()
        || epoch.is_nil()
        || operation_sequence == 0
        || idempotency_key.is_nil()
        || session_generation == 0
        || player_uuid.is_nil()
    {
        return Err(M3WorldMutationError::InvalidIdentity);
    }
    Ok(())
}

fn validate_position(position: (i32, i32, i32)) -> Result<(), M3WorldMutationError> {
    if !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&position.0)
        || !(-64..=319).contains(&position.1)
        || !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&position.2)
    {
        return Err(M3WorldMutationError::InvalidPosition);
    }
    Ok(())
}

fn validate_block_state(block_id: &str, state_id: i32) -> Result<(), M3WorldMutationError> {
    let valid_id = block_id.len() <= MAX_RESOURCE_KEY_BYTES
        && block_id.split_once(':').is_some_and(|(namespace, path)| {
            !namespace.is_empty()
                && !path.is_empty()
                && namespace.bytes().all(|byte| {
                    byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_.-".contains(&byte)
                })
                && path.bytes().all(|byte| {
                    byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_./-".contains(&byte)
                })
        });
    if !valid_id || !(0..=1_048_575).contains(&state_id) {
        return Err(M3WorldMutationError::InvalidBlockState);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::{
        M3PlayerActionStartObservation, M3WorldBlockAuthority, M3WorldMutationError,
        M3_END_DIMENSION, M3_NETHER_DIMENSION, M3_OVERWORLD_DIMENSION,
    };
    use crate::m3_world_authority_checkpoint::{
        M3WorldAuthorityCheckpoint, MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES,
    };
    use crate::m3_world_commit::M3WorldCommitReceipt;
    use uuid::Uuid;

    const POSITION: (i32, i32, i32) = (7, 70, -11);
    const GLASS_STATE_ID: i32 = 21;

    fn observation() -> M3PlayerActionStartObservation {
        M3PlayerActionStartObservation {
            world_id: Uuid::from_u128(1),
            epoch: Uuid::from_u128(2),
            operation_sequence: 1,
            idempotency_key: Uuid::from_u128(3),
            session_generation: 4,
            player_uuid: Uuid::from_u128(5),
            dimension: "minecraft:overworld".into(),
            position: POSITION,
            start_packet_sequence: 6,
            result_block_id: "minecraft:air".into(),
            block_id: "minecraft:glass".into(),
            block_state_id: GLASS_STATE_ID,
        }
    }

    fn observation_at(
        position: (i32, i32, i32),
        operation_sequence: u64,
        idempotency_key: u128,
        start_packet_sequence: u32,
    ) -> M3PlayerActionStartObservation {
        M3PlayerActionStartObservation {
            position,
            operation_sequence,
            idempotency_key: Uuid::from_u128(idempotency_key),
            start_packet_sequence,
            ..observation()
        }
    }

    fn placement_observation() -> M3PlayerActionStartObservation {
        M3PlayerActionStartObservation {
            result_block_id: "minecraft:stone".into(),
            block_id: "minecraft:air".into(),
            block_state_id: 0,
            ..observation()
        }
    }

    fn prepare(authority: &mut M3WorldBlockAuthority) -> super::M3WorldBlockMutation {
        authority
            .observe_player_action_start(observation(), 0)
            .unwrap();
        authority
            .prepare_vanilla_glass_break(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                7,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                1,
            )
            .unwrap()
    }

    fn prepare_callback(authority: &mut M3WorldBlockAuthority) -> super::M3WorldBlockMutation {
        let mut start = observation();
        start.result_block_id = "minecraft:gold_block".into();
        authority.observe_player_action_start(start, 0).unwrap();
        authority
            .prepare_vanilla_glass_break(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                7,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:gold_block",
                2_091,
                1,
            )
            .unwrap()
    }

    #[test]
    fn pending_mutation_dimension_comes_from_the_observed_cell() {
        let mut authority = M3WorldBlockAuthority::default();
        let mut start = observation();
        start.dimension = super::M3_NETHER_DIMENSION.into();
        authority.observe_player_action_start(start, 0).unwrap();
        authority
            .prepare_vanilla_glass_break(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                7,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                1,
            )
            .unwrap();

        assert_eq!(
            authority.pending_dimension_for_tick(9),
            Some(super::M3_NETHER_DIMENSION)
        );
        assert_eq!(authority.pending_dimension_for_tick(10), None);
    }

    fn receipt(mutation: &super::M3WorldBlockMutation) -> M3WorldCommitReceipt {
        M3WorldCommitReceipt::new(
            mutation.before.world_id,
            mutation.epoch,
            mutation.tick_idempotency_key,
            mutation.tick_sequence,
            mutation.after.revision,
            mutation.before.dimension.clone(),
            mutation.before.position.0,
            mutation.before.position.1,
            mutation.before.position.2,
            mutation.before.block_id.clone(),
            mutation.before.block_state_id,
            mutation.after.block_id.clone(),
            mutation.after.block_state_id,
        )
        .unwrap()
    }

    fn revision_one_receipt(position: (i32, i32, i32)) -> M3WorldCommitReceipt {
        M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            1,
            1,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:air".into(),
            0,
        )
        .unwrap()
    }

    fn checkpoint_near_byte_limit() -> M3WorldAuthorityCheckpoint {
        let world_id = Uuid::from_u128(1);
        let baseline_receipt = revision_one_receipt(POSITION);
        for block_id_len in (1..=200).rev() {
            let block_id = format!("mod:{}", "a".repeat(block_id_len));
            let mut cells = (0..510)
                .map(|index| super::M3WorldBlockState {
                    world_id,
                    dimension: "minecraft:overworld".into(),
                    position: (index + 100, 70, 3),
                    block_id: block_id.clone(),
                    block_state_id: 1,
                    revision: 1,
                })
                .collect::<Vec<_>>();
            cells.push(super::M3WorldBlockState {
                world_id,
                dimension: baseline_receipt.dimension().into(),
                position: baseline_receipt.position(),
                block_id: "minecraft:air".into(),
                block_state_id: 0,
                revision: 1,
            });
            let Ok(checkpoint) = M3WorldAuthorityCheckpoint::new(world_id, 1, true, cells.clone())
            else {
                continue;
            };
            assert!(checkpoint.encode_persisted().len() <= MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES);
            let new_position = (900, 70, 9);
            cells.push(super::M3WorldBlockState {
                world_id,
                dimension: "minecraft:overworld".into(),
                position: new_position,
                block_id: "minecraft:air".into(),
                block_state_id: 0,
                revision: 2,
            });
            if M3WorldAuthorityCheckpoint::new(world_id, 2, true, cells).is_err() {
                return checkpoint;
            }
        }
        panic!("could not construct a valid checkpoint whose next cell exceeds the byte bound");
    }

    fn commit(
        authority: &mut M3WorldBlockAuthority,
        mutation: &super::M3WorldBlockMutation,
    ) -> String {
        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
            )
            .unwrap();
        if mutation.after.block_id == "minecraft:gold_block" {
            authority
                .authorize_pending_callback_write(
                    mutation.tick_sequence,
                    mutation.before.world_id,
                    mutation.epoch,
                    &mutation.before.dimension,
                    mutation.before.position,
                    super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                    &mutation.vanilla_after.block_id,
                    mutation.vanilla_after.block_state_id,
                    &mutation.after.block_id,
                    mutation.after.block_state_id,
                )
                .unwrap();
        }
        let receipt = receipt(mutation);
        authority.record_applied_receipt(&receipt).unwrap();
        let checkpoint = authority.encode_checkpoint_for_receipt(&receipt).unwrap();
        authority.record_durable_receipt(&receipt).unwrap();
        checkpoint
    }

    #[test]
    fn exact_glass_break_commits_in_rust_before_projection_receipt_arrives() {
        let mut authority = M3WorldBlockAuthority::default();
        let mutation = prepare(&mut authority);

        assert_eq!(mutation.before.block_id, "minecraft:glass");
        assert_eq!(mutation.after.block_id, "minecraft:air");
        assert_eq!(mutation.after.block_state_id, 0);
        assert_eq!(mutation.after.revision, 1);
        assert_eq!(authority.current(), None);

        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
            )
            .unwrap();
        assert_eq!(
            authority.current(),
            Some(&mutation.after),
            "Rust owns the committed result before Java projects it"
        );

        authority
            .record_applied_receipt(&receipt(&mutation))
            .unwrap();
        assert_eq!(authority.current(), Some(&mutation.after));
    }

    #[test]
    fn same_coordinates_in_all_vanilla_dimensions_have_distinct_cells_and_global_revisions() {
        let mut authority = M3WorldBlockAuthority::default();
        let first = prepare(&mut authority);
        let first_checkpoint = commit(&mut authority, &first);
        assert_eq!(first.after.dimension, M3_OVERWORLD_DIMENSION);

        let nether_observation = M3PlayerActionStartObservation {
            dimension: M3_NETHER_DIMENSION.to_owned(),
            operation_sequence: 2,
            idempotency_key: Uuid::from_u128(9),
            start_packet_sequence: 10,
            ..observation()
        };
        authority
            .observe_player_action_start(nether_observation, first.after.revision)
            .unwrap();
        let second = authority
            .prepare_vanilla_glass_break(
                10,
                Uuid::from_u128(8),
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                POSITION,
                10,
                11,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                2,
            )
            .unwrap();
        assert_eq!(second.before.dimension, M3_NETHER_DIMENSION);
        assert_eq!(second.before.position, first.before.position);
        assert_eq!(second.before.revision, first.after.revision);
        assert_eq!(second.after.revision, first.after.revision + 1);

        let second_checkpoint = commit(&mut authority, &second);

        let end_observation = M3PlayerActionStartObservation {
            dimension: M3_END_DIMENSION.to_owned(),
            operation_sequence: 3,
            idempotency_key: Uuid::from_u128(10),
            start_packet_sequence: 12,
            ..observation()
        };
        authority
            .observe_player_action_start(end_observation, second.after.revision)
            .unwrap();
        let third = authority
            .prepare_vanilla_glass_break(
                11,
                Uuid::from_u128(18),
                3,
                Uuid::from_u128(10),
                4,
                Uuid::from_u128(5),
                POSITION,
                12,
                13,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                3,
            )
            .unwrap();
        assert_eq!(third.before.dimension, M3_END_DIMENSION);
        assert_eq!(third.before.position, first.before.position);
        assert_eq!(third.before.revision, second.after.revision);
        assert_eq!(third.after.revision, second.after.revision + 1);

        let third_checkpoint = commit(&mut authority, &third);
        let first_checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&first_checkpoint).unwrap();
        let second_checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&second_checkpoint).unwrap();
        let third_checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&third_checkpoint).unwrap();
        assert_eq!(first_checkpoint.cells().len(), 1);
        assert_eq!(second_checkpoint.cells().len(), 2);
        assert_eq!(third_checkpoint.world_revision(), 3);
        assert_eq!(third_checkpoint.cells().len(), 3);
        for dimension in [
            M3_OVERWORLD_DIMENSION,
            M3_NETHER_DIMENSION,
            M3_END_DIMENSION,
        ] {
            assert!(third_checkpoint.cells().iter().any(|cell| {
                cell.dimension == dimension
                    && cell.position == POSITION
                    && cell.block_id == "minecraft:air"
                    && cell.block_state_id == 0
            }));
        }

        let final_receipt = receipt(&third);
        let mut recovered = M3WorldBlockAuthority::default();
        recovered.restore_durable_baseline(&final_receipt).unwrap();
        recovered
            .restore_checkpoint(&third_checkpoint, &final_receipt)
            .unwrap();
        assert_eq!(recovered.durable_revision(), 3);
        let recovered_checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&recovered.encode_checkpoint().unwrap())
                .unwrap();
        assert_eq!(recovered_checkpoint.cells().len(), 3);
        for dimension in [
            M3_OVERWORLD_DIMENSION,
            M3_NETHER_DIMENSION,
            M3_END_DIMENSION,
        ] {
            assert!(recovered_checkpoint.cells().iter().any(|cell| {
                cell.dimension == dimension
                    && cell.position == POSITION
                    && cell.block_id == "minecraft:air"
                    && cell.block_state_id == 0
            }));
        }
    }

    #[test]
    fn exact_stone_placement_requires_the_rust_observed_air_cell_and_one_main_hand_stone() {
        let mut authority = M3WorldBlockAuthority::default();
        authority
            .observe_player_action_start(placement_observation(), 0)
            .unwrap();
        let mutation = authority
            .prepare_vanilla_stone_placement(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                "minecraft:air",
                0,
                "minecraft:stone",
                1,
                "minecraft:air",
                0,
                true,
                "minecraft:stone",
                1,
                1,
            )
            .unwrap();

        assert_eq!(mutation.before.block_id, "minecraft:air");
        assert_eq!(mutation.before.block_state_id, 0);
        assert_eq!(mutation.vanilla_after.block_id, "minecraft:stone");
        assert_eq!(mutation.vanilla_after.block_state_id, 1);
        assert_eq!(mutation.after, mutation.vanilla_after);
        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                "minecraft:air",
                0,
                "minecraft:stone",
                1,
            )
            .unwrap();
        let receipt = M3WorldCommitReceipt::new(
            mutation.before.world_id,
            mutation.epoch,
            mutation.tick_idempotency_key,
            mutation.tick_sequence,
            mutation.after.revision,
            mutation.before.dimension.clone(),
            POSITION.0,
            POSITION.1,
            POSITION.2,
            "minecraft:air".into(),
            0,
            "minecraft:stone".into(),
            1,
        )
        .unwrap();
        authority.record_applied_receipt(&receipt).unwrap();
        authority.record_durable_receipt(&receipt).unwrap();
        assert_eq!(authority.current(), Some(&mutation.after));
    }

    #[test]
    fn stone_placement_rejects_non_exact_items_game_mode_state_and_packet_target() {
        let invalid_facts = [
            ("minecraft:air", 0, "minecraft:air", 0, true, 6, POSITION),
            ("minecraft:stone", 2, "minecraft:air", 0, true, 6, POSITION),
            (
                "minecraft:stone",
                1,
                "minecraft:stone",
                1,
                true,
                6,
                POSITION,
            ),
            ("minecraft:stone", 1, "minecraft:air", 0, false, 6, POSITION),
            ("minecraft:stone", 1, "minecraft:air", 0, true, 7, POSITION),
            (
                "minecraft:stone",
                1,
                "minecraft:air",
                0,
                true,
                6,
                (POSITION.0 + 1, POSITION.1, POSITION.2),
            ),
        ];
        for (main_id, main_count, off_id, off_count, survival, packet_sequence, position) in
            invalid_facts
        {
            let mut authority = M3WorldBlockAuthority::default();
            authority
                .observe_player_action_start(placement_observation(), 0)
                .unwrap();
            assert_eq!(
                authority.prepare_vanilla_stone_placement(
                    9,
                    Uuid::from_u128(8),
                    1,
                    Uuid::from_u128(3),
                    4,
                    Uuid::from_u128(5),
                    position,
                    packet_sequence,
                    "minecraft:air",
                    0,
                    main_id,
                    main_count,
                    off_id,
                    off_count,
                    survival,
                    "minecraft:stone",
                    1,
                    1,
                ),
                Err(M3WorldMutationError::UnsupportedTransition)
            );
        }
    }

    #[test]
    fn callback_result_requires_ordered_exact_rust_write_grants_before_commit() {
        let mut authority = M3WorldBlockAuthority::default();
        let mutation = prepare_callback(&mut authority);

        assert_eq!(mutation.vanilla_after.block_id, "minecraft:air");
        assert_eq!(mutation.after.block_id, "minecraft:gold_block");
        assert_eq!(mutation.after.block_state_id, 2_091);
        assert_eq!(
            authority.authorize_pending_callback_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            ),
            Err(M3WorldMutationError::ReceiptMismatch),
            "callback cannot authorize a write before Vanilla's exact Glass-to-Air write"
        );

        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
            )
            .unwrap();
        assert_eq!(
            authority.record_applied_receipt(&receipt(&mutation)),
            Err(M3WorldMutationError::ReceiptMismatch),
            "the final callback result cannot commit without a callback write grant"
        );
        for (sequence, callback_id, before_id, before_state, after_id, after_state) in [
            (
                mutation.tick_sequence + 1,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                "minecraft:air",
                0,
                "minecraft:gold_block",
                2_091,
            ),
            (
                mutation.tick_sequence,
                "modded:forged-callback",
                "minecraft:air",
                0,
                "minecraft:gold_block",
                2_091,
            ),
            (
                mutation.tick_sequence,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                "minecraft:glass",
                GLASS_STATE_ID,
                "minecraft:gold_block",
                2_091,
            ),
            (
                mutation.tick_sequence,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                "minecraft:air",
                0,
                "minecraft:gold_block",
                0,
            ),
        ] {
            assert_eq!(
                authority.authorize_pending_callback_write(
                    sequence,
                    mutation.before.world_id,
                    mutation.epoch,
                    &mutation.before.dimension,
                    mutation.before.position,
                    callback_id,
                    before_id,
                    before_state,
                    after_id,
                    after_state,
                ),
                Err(M3WorldMutationError::ReceiptMismatch)
            );
        }
        for (world_id, epoch, dimension, position) in [
            (
                Uuid::from_u128(44),
                mutation.epoch,
                mutation.before.dimension.as_str(),
                mutation.before.position,
            ),
            (
                mutation.before.world_id,
                Uuid::from_u128(45),
                mutation.before.dimension.as_str(),
                mutation.before.position,
            ),
            (
                mutation.before.world_id,
                mutation.epoch,
                "minecraft:the_nether",
                mutation.before.position,
            ),
            (
                mutation.before.world_id,
                mutation.epoch,
                mutation.before.dimension.as_str(),
                (POSITION.0 + 1, POSITION.1, POSITION.2),
            ),
        ] {
            assert_eq!(
                authority.authorize_pending_callback_write(
                    mutation.tick_sequence,
                    world_id,
                    epoch,
                    dimension,
                    position,
                    super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                    &mutation.vanilla_after.block_id,
                    mutation.vanilla_after.block_state_id,
                    &mutation.after.block_id,
                    mutation.after.block_state_id,
                ),
                Err(M3WorldMutationError::ReceiptMismatch)
            );
        }
        authority
            .authorize_pending_callback_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            )
            .unwrap();
        assert_eq!(
            authority.authorize_pending_callback_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                super::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            ),
            Err(M3WorldMutationError::ReceiptMismatch),
            "the callback grant is single-use"
        );
        authority
            .record_applied_receipt(&receipt(&mutation))
            .unwrap();
        assert_eq!(authority.current(), Some(&mutation.after));
    }

    #[test]
    fn callback_result_rejects_a_state_id_outside_the_registry_bound() {
        let mut authority = M3WorldBlockAuthority::default();
        let mut start = observation();
        start.result_block_id = "minecraft:gold_block".into();
        authority.observe_player_action_start(start, 0).unwrap();

        assert_eq!(
            authority.prepare_vanilla_glass_break(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                7,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:gold_block",
                1_048_576,
                1,
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
    }

    #[test]
    fn accepts_a_new_target_only_after_the_previous_world_revision_is_durable() {
        let mut authority = M3WorldBlockAuthority::default();
        let first = prepare(&mut authority);
        commit(&mut authority, &first);
        assert_eq!(authority.current(), Some(&first.after));

        let second_position = (31, 70, -12);
        let second_observation = observation_at(second_position, 2, 9, 10);
        assert_eq!(
            authority.observe_player_action_start(second_observation.clone(), 0),
            Err(M3WorldMutationError::RevisionMismatch)
        );
        assert_eq!(authority.current(), Some(&first.after));

        authority
            .observe_player_action_start(second_observation, first.after.revision)
            .unwrap();
        // The durable receipt remains the revision anchor until the new target commits.
        assert_eq!(authority.current(), Some(&first.after));
        let second = authority
            .prepare_vanilla_glass_break(
                10,
                Uuid::from_u128(8),
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                second_position,
                10,
                11,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                2,
            )
            .unwrap();
        assert_eq!(second.before.position, second_position);
        assert_eq!(second.before.revision, first.after.revision);
        assert_eq!(second.after.revision, first.after.revision + 1);

        commit(&mut authority, &second);
        assert_eq!(authority.current(), Some(&second.after));
    }

    #[test]
    fn cancelling_a_new_target_keeps_the_last_committed_receipt_as_the_revision_anchor() {
        let mut authority = M3WorldBlockAuthority::default();
        let first = prepare(&mut authority);
        commit(&mut authority, &first);

        let second_position = (31, 70, -12);
        authority
            .observe_player_action_start(observation_at(second_position, 2, 9, 10), 1)
            .unwrap();
        authority
            .cancel_player_action_start(
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                second_position,
                10,
            )
            .unwrap();

        assert_eq!(authority.current(), Some(&first.after));
        assert_eq!(
            authority.observe_player_action_start(observation_at(second_position, 2, 9, 10), 0,),
            Err(M3WorldMutationError::RevisionMismatch)
        );
        assert_eq!(authority.current(), Some(&first.after));
    }

    #[test]
    fn rejects_wrong_live_state_inventory_mode_result_and_revision_before_mutation() {
        let mut authority = M3WorldBlockAuthority::default();
        authority
            .observe_player_action_start(observation(), 0)
            .unwrap();
        let reject = |authority: &mut M3WorldBlockAuthority,
                      before: &str,
                      state_id: i32,
                      main_empty: bool,
                      off_empty: bool,
                      survival: bool,
                      after: &str,
                      revision: u64| {
            authority.prepare_vanilla_glass_break(
                9,
                Uuid::from_u128(8),
                1,
                Uuid::from_u128(3),
                4,
                Uuid::from_u128(5),
                POSITION,
                6,
                7,
                before,
                state_id,
                main_empty,
                off_empty,
                survival,
                after,
                if after == "minecraft:air" { 0 } else { 2_091 },
                revision,
            )
        };

        assert_eq!(
            reject(
                &mut authority,
                "minecraft:glass",
                GLASS_STATE_ID + 1,
                true,
                true,
                true,
                "minecraft:air",
                1
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(
            reject(
                &mut authority,
                "minecraft:stone",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                1
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(
            reject(
                &mut authority,
                "minecraft:glass",
                GLASS_STATE_ID,
                false,
                true,
                true,
                "minecraft:air",
                1
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(
            reject(
                &mut authority,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                false,
                "minecraft:air",
                1
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(
            reject(
                &mut authority,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:gold_block",
                1
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(
            reject(
                &mut authority,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                2
            ),
            Err(M3WorldMutationError::UnsupportedTransition)
        );
        assert_eq!(authority.current(), None);
    }

    #[test]
    fn receipt_mismatch_preserves_the_rust_commit_and_pending_projection() {
        let mut authority = M3WorldBlockAuthority::default();
        let mutation = prepare(&mut authority);
        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            )
            .unwrap();
        let wrong = M3WorldCommitReceipt::new(
            mutation.before.world_id,
            mutation.epoch,
            mutation.tick_idempotency_key,
            mutation.tick_sequence,
            mutation.after.revision,
            mutation.before.dimension.clone(),
            POSITION.0,
            POSITION.1,
            POSITION.2,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:gold_block".into(),
            2_091,
        )
        .unwrap();

        assert_eq!(
            authority.record_applied_receipt(&wrong),
            Err(M3WorldMutationError::ReceiptMismatch)
        );
        assert_eq!(
            authority.current(),
            Some(&mutation.after),
            "a Java receipt cannot roll back the already committed Rust state"
        );
        assert!(authority
            .record_applied_receipt(&receipt(&mutation))
            .is_ok());
    }

    #[test]
    fn requires_one_exact_world_setter_authorization_before_accepting_a_receipt() {
        let mut authority = M3WorldBlockAuthority::default();
        let mutation = prepare(&mut authority);

        assert_eq!(
            authority.record_applied_receipt(&receipt(&mutation)),
            Err(M3WorldMutationError::ReceiptMismatch)
        );
        assert_eq!(
            authority.authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                "minecraft:gold_block",
                2_091,
            ),
            Err(M3WorldMutationError::ReceiptMismatch)
        );
        authority
            .authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            )
            .unwrap();
        assert_eq!(
            authority.authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.after.block_id,
                mutation.after.block_state_id,
            ),
            Err(M3WorldMutationError::ReceiptMismatch)
        );
        authority
            .record_applied_receipt(&receipt(&mutation))
            .unwrap();
    }

    #[test]
    fn durable_baseline_restores_the_applied_state_and_revision() {
        let mut source = M3WorldBlockAuthority::default();
        let mutation = prepare(&mut source);
        let receipt = receipt(&mutation);
        let checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&commit(&mut source, &mutation)).unwrap();
        let mut authority = M3WorldBlockAuthority::default();
        authority.restore_durable_baseline(&receipt).unwrap();
        authority.restore_checkpoint(&checkpoint, &receipt).unwrap();

        let current = authority.current().unwrap();
        assert_eq!(current.block_id, "minecraft:air");
        assert_eq!(current.block_state_id, 0);
        assert_eq!(current.revision, 1);
        assert_eq!(authority.durable_revision(), 1);
        assert_eq!(
            authority.encode_checkpoint().unwrap(),
            checkpoint.encode_persisted()
        );
    }

    #[test]
    fn java_owned_baseline_restores_revision_without_restoring_rust_cells() {
        let first = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            2,
            2,
            "minecraft:overworld".into(),
            POSITION.0,
            POSITION.1,
            POSITION.2,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:stone".into(),
            1,
        )
        .unwrap();
        let next = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(4),
            3,
            3,
            "minecraft:overworld".into(),
            POSITION.0 + 1,
            POSITION.1,
            POSITION.2,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let mut authority = M3WorldBlockAuthority::default();

        authority.restore_java_owned_baseline(&first).unwrap();
        assert_eq!(authority.applied_world_revision, 2);
        assert_eq!(authority.durable_revision(), 2);
        assert!(authority.cells.is_empty());
        assert!(authority.current().is_none());
        assert!(authority.checkpoint_incomplete);
        assert!(authority.encode_checkpoint().is_err());

        authority.record_java_owned_receipt(&next).unwrap();
        authority.record_durable_receipt(&next).unwrap();
        assert_eq!(authority.applied_world_revision, 3);
        assert_eq!(authority.durable_revision(), 3);
        assert!(authority.cells.is_empty());
        assert!(authority.checkpoint_incomplete);
        assert!(authority.encode_checkpoint().is_err());
    }

    #[test]
    fn receipt_only_legacy_baseline_fails_closed_without_a_complete_checkpoint() {
        let mut source = M3WorldBlockAuthority::default();
        let mutation = prepare(&mut source);
        commit(&mut source, &mutation);
        let receipt = receipt(&mutation);
        let mut restored = M3WorldBlockAuthority::default();
        restored.restore_durable_baseline(&receipt).unwrap();

        assert_eq!(
            restored.observe_player_action_start(observation_at(POSITION, 2, 9, 10), 1),
            Err(M3WorldMutationError::IncompleteCheckpoint)
        );
        assert!(restored.encode_checkpoint().is_err());
    }

    #[test]
    fn java_owned_receipts_keep_world_revisions_monotonic_after_authority_downgrade() {
        let mut authority = M3WorldBlockAuthority::default();
        let first = revision_one_receipt(POSITION);
        authority.invalidate_checkpoint_for_java_write().unwrap();
        authority.record_java_owned_receipt(&first).unwrap();
        authority.record_durable_receipt(&first).unwrap();
        assert_eq!(authority.applied_world_revision, 1);
        assert_eq!(authority.durable_revision(), 1);
        assert!(authority.checkpoint_incomplete);
        assert!(authority.cells.is_empty());

        let second = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(4),
            2,
            2,
            "minecraft:overworld".into(),
            31,
            70,
            -12,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        authority.record_java_owned_receipt(&second).unwrap();
        authority.record_durable_receipt(&second).unwrap();
        assert_eq!(authority.applied_world_revision, 2);
        assert_eq!(authority.durable_revision(), 2);
        assert!(authority.checkpoint_incomplete);
        assert_eq!(
            authority.observe_player_action_start(observation_at((31, 70, -12), 3, 9, 12), 2),
            Err(M3WorldMutationError::IncompleteCheckpoint)
        );
    }

    #[test]
    fn first_receipt_only_revision_reconstructs_a_complete_single_cell_checkpoint() {
        let receipt = revision_one_receipt(POSITION);
        let mut restored = M3WorldBlockAuthority::default();
        restored.restore_durable_baseline(&receipt).unwrap();

        let encoded = restored.reconstruct_initial_checkpoint(&receipt).unwrap();
        let checkpoint = M3WorldAuthorityCheckpoint::decode_persisted(&encoded).unwrap();
        assert!(checkpoint.is_complete());
        assert_eq!(checkpoint.world_revision(), 1);
        assert_eq!(checkpoint.cells().len(), 1);
        assert_eq!(checkpoint.cells()[0].position, POSITION);
        assert_eq!(checkpoint.cells()[0].block_id, "minecraft:air");
        assert_eq!(restored.encode_checkpoint().unwrap(), encoded);
        assert_eq!(
            restored.observe_player_action_start(observation_at(POSITION, 2, 9, 10), 1),
            Err(M3WorldMutationError::ExistingStateMismatch),
            "the reconstructed cell may only resume from its exact durable state"
        );
        let mut exact = observation_at(POSITION, 2, 9, 10);
        exact.result_block_id = "minecraft:stone".into();
        exact.block_id = "minecraft:air".into();
        exact.block_state_id = 0;
        restored.observe_player_action_start(exact, 1).unwrap();
    }

    #[test]
    fn new_cell_checkpoint_byte_overflow_is_rejected_before_projection_admission() {
        let checkpoint = checkpoint_near_byte_limit();
        let baseline = revision_one_receipt(POSITION);
        let mut authority = M3WorldBlockAuthority::default();
        authority.restore_durable_baseline(&baseline).unwrap();
        authority
            .restore_checkpoint(&checkpoint, &baseline)
            .unwrap();

        let new_position = (900, 70, 9);
        let mut start = observation_at(new_position, 2, 9, 10);
        start.block_id = "minecraft:glass".into();
        start.block_state_id = GLASS_STATE_ID;
        authority.observe_player_action_start(start, 1).unwrap();
        let mutation = authority
            .prepare_vanilla_glass_break(
                10,
                Uuid::from_u128(8),
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                new_position,
                10,
                11,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                2,
            )
            .unwrap();

        assert_eq!(
            authority.authorize_pending_write(
                mutation.tick_sequence,
                mutation.before.world_id,
                mutation.epoch,
                &mutation.before.dimension,
                mutation.before.position,
                &mutation.before.block_id,
                mutation.before.block_state_id,
                &mutation.vanilla_after.block_id,
                mutation.vanilla_after.block_state_id,
            ),
            Err(M3WorldMutationError::CheckpointExceeded)
        );
        assert_eq!(authority.applied_world_revision, 1);
        assert_eq!(authority.cells.len(), 511);
        assert!(!authority
            .cells
            .values()
            .any(|cell| cell.position == new_position));
        assert!(checkpoint.encode_persisted().len() <= MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES);
    }

    #[test]
    fn one_receipt_recovery_merge_rejects_a_checkpoint_over_the_byte_bound() {
        let checkpoint = checkpoint_near_byte_limit();
        let latest = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(9),
            2,
            2,
            "minecraft:overworld".into(),
            900,
            70,
            9,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let mut restored = M3WorldBlockAuthority::default();
        restored.restore_durable_baseline(&latest).unwrap();

        assert_eq!(
            restored.restore_checkpoint(&checkpoint, &latest),
            Err(M3WorldMutationError::CheckpointExceeded)
        );
        assert_eq!(restored.cells.len(), 1);
        assert_eq!(restored.current().unwrap().position, latest.position());
        assert_eq!(restored.durable_revision(), 2);
    }

    #[test]
    fn checkpoint_reconciles_exactly_one_durable_receipt_after_a_crash() {
        let mut source = M3WorldBlockAuthority::default();
        let first = prepare(&mut source);
        let first_checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&commit(&mut source, &first)).unwrap();

        let second_position = (31, 70, -12);
        let second_observation = observation_at(second_position, 2, 9, 10);
        source
            .observe_player_action_start(second_observation.clone(), 1)
            .unwrap();
        let second = source
            .prepare_vanilla_glass_break(
                10,
                Uuid::from_u128(8),
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                second_position,
                10,
                11,
                "minecraft:glass",
                GLASS_STATE_ID,
                true,
                true,
                true,
                "minecraft:air",
                0,
                2,
            )
            .unwrap();
        commit(&mut source, &second);
        let second_receipt = receipt(&second);

        let mut restored = M3WorldBlockAuthority::default();
        restored.restore_durable_baseline(&second_receipt).unwrap();
        restored
            .restore_checkpoint(&first_checkpoint, &second_receipt)
            .unwrap();
        assert_eq!(restored.durable_revision(), 2);

        assert_eq!(
            restored.observe_player_action_start(observation_at(POSITION, 3, 10, 12), 2),
            Err(M3WorldMutationError::ExistingStateMismatch),
            "a prior Rust-owned cell cannot be silently reseeded from a divergent Java state"
        );
        let mut revisited_first = observation_at(POSITION, 3, 10, 12);
        revisited_first.result_block_id = "minecraft:stone".into();
        revisited_first.block_id = "minecraft:air".into();
        revisited_first.block_state_id = 0;
        restored
            .observe_player_action_start(revisited_first, 2)
            .unwrap();
        restored
            .cancel_player_action_start(3, Uuid::from_u128(10), 4, Uuid::from_u128(5), POSITION, 12)
            .unwrap();

        let mut revisited_second = observation_at(second_position, 2, 9, 10);
        revisited_second.result_block_id = "minecraft:stone".into();
        revisited_second.block_id = "minecraft:air".into();
        revisited_second.block_state_id = 0;
        restored
            .observe_player_action_start(revisited_second, 2)
            .unwrap();
        restored
            .cancel_player_action_start(
                2,
                Uuid::from_u128(9),
                4,
                Uuid::from_u128(5),
                second_position,
                10,
            )
            .unwrap();
        assert_eq!(restored.current().unwrap().position, second_position);
    }

    #[test]
    fn checkpoint_rejects_receipt_that_is_more_than_one_revision_ahead() {
        let mut source = M3WorldBlockAuthority::default();
        let first = prepare(&mut source);
        let checkpoint =
            M3WorldAuthorityCheckpoint::decode_persisted(&commit(&mut source, &first)).unwrap();
        let first_receipt = receipt(&first);

        let fake_latest = M3WorldCommitReceipt::new(
            first_receipt.world_id(),
            first_receipt.epoch(),
            Uuid::from_u128(22),
            2,
            3,
            first_receipt.dimension().to_owned(),
            first_receipt.position().0,
            first_receipt.position().1,
            first_receipt.position().2,
            "minecraft:glass".into(),
            GLASS_STATE_ID,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let mut restored = M3WorldBlockAuthority::default();
        restored.restore_durable_baseline(&fake_latest).unwrap();
        assert_eq!(
            restored.restore_checkpoint(&checkpoint, &fake_latest),
            Err(M3WorldMutationError::RevisionMismatch)
        );
    }
}
