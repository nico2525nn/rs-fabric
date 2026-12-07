//! Bounded identity for a real Protocol 763 player block-action pair.
//!
//! This authorizes one exact Java handler operation. Java remains the only
//! physical world writer, and this module does not assign tick-domain owner.

use std::time::{Duration, Instant};

use crate::m3_world_mutation::is_supported_m3_dimension;
use crate::m3_world_snapshot::{
    M3WorldSnapshot, M3_PLAYER_INVENTORY_CALLBACK_ID, M3_PLAYER_INVENTORY_DOMAIN_ID,
    M3_PLAYER_INVENTORY_PLACEMENT_ID,
};
use uuid::Uuid;
use valence::protocol::{
    packets::play::{player_action_c2s::PlayerAction, PlayerActionC2s, PlayerInteractBlockC2s},
    BlockPos, Direction, Hand,
};

pub const M3_PLAYER_ACTION_PROTOCOL_VERSION: u32 = 763;
pub const MAX_PLAYER_ACTION_AGE: Duration = Duration::from_secs(2);
pub const MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE: Duration = Duration::from_secs(30);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3PlayerActionResult {
    Air,
    GoldBlock,
    Stone,
}

impl M3PlayerActionResult {
    pub fn block_id(self) -> &'static str {
        match self {
            Self::Air => "minecraft:air",
            Self::GoldBlock => "minecraft:gold_block",
            Self::Stone => "minecraft:stone",
        }
    }

    fn matches_snapshot(self, snapshot: &M3WorldSnapshot) -> bool {
        match self {
            Self::Air => snapshot.block_id() == "minecraft:air" && snapshot.block_state_id() == 0,
            Self::GoldBlock => {
                snapshot.block_id() == "minecraft:gold_block" && snapshot.block_state_id() > 0
            }
            Self::Stone => {
                snapshot.block_id() == "minecraft:stone" && snapshot.block_state_id() > 0
            }
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ActionPhase {
    Start,
    Stop,
    Abort,
    Place,
}

impl ActionPhase {
    fn as_str(self) -> &'static str {
        match self {
            Self::Start => "start",
            Self::Stop => "stop",
            Self::Abort => "abort",
            Self::Place => "place",
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct PendingAction {
    operation_sequence: u64,
    idempotency_key: Uuid,
    session_generation: u64,
    player_uuid: Uuid,
    position: BlockPos,
    start_packet_sequence: u32,
    completion_packet_sequence: Option<u32>,
    deadline: Instant,
}

/// Exact per-packet permit copied beside the original authenticated packet.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3PlayerActionPermit {
    world_id: Uuid,
    epoch: Uuid,
    operation_sequence: u64,
    idempotency_key: Uuid,
    session_generation: u64,
    player_uuid: Uuid,
    position: BlockPos,
    direction: Direction,
    start_packet_sequence: u32,
    phase: ActionPhase,
    packet_sequence: u32,
    result: M3PlayerActionResult,
    deadline: Instant,
    inventory_callback_required: bool,
    world_receipt_max_age: Duration,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3PlayerActionWorldExpectation {
    world_id: Uuid,
    epoch: Uuid,
    operation_sequence: u64,
    idempotency_key: Uuid,
    session_generation: u64,
    player_uuid: Uuid,
    position: BlockPos,
    start_packet_sequence: u32,
    completion_packet_sequence: u32,
    result: M3PlayerActionResult,
    deadline: Instant,
    inventory_callback_required: bool,
}

impl M3PlayerActionWorldExpectation {
    pub(crate) fn deadline(&self) -> Instant {
        self.deadline
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn operation_sequence(&self) -> u64 {
        self.operation_sequence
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

    pub fn matches_dispatch(
        &self,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
    ) -> bool {
        self.operation_sequence == operation_sequence
            && self.idempotency_key == idempotency_key
            && self.session_generation == session_generation
            && self.player_uuid == player_uuid
            && (self.position.x, self.position.y, self.position.z) == position
            && self.start_packet_sequence == start_packet_sequence
            && self.completion_packet_sequence == completion_packet_sequence
    }

    pub fn matches_snapshot(&self, snapshot: &M3WorldSnapshot) -> bool {
        let Some(receipt) = snapshot.player_action_receipt() else {
            return false;
        };
        let placement = self.result == M3PlayerActionResult::Stone;
        let java_fallback = receipt.is_block_break_java_fallback();
        snapshot.world_id() == self.world_id
            && snapshot.epoch() == self.epoch
            && receipt.operation_sequence() == self.operation_sequence
            && receipt.idempotency_key() == self.idempotency_key
            && receipt.start_packet_sequence() == self.start_packet_sequence
            && receipt.completion_packet_sequence() == self.completion_packet_sequence
            && snapshot.session_generation() == self.session_generation
            && snapshot.player_uuid() == self.player_uuid
            && is_supported_m3_dimension(snapshot.dimension())
            && snapshot.position() == (self.position.x, self.position.y, self.position.z)
            && (receipt.version() == if placement { 2 } else { 1 }
                || (java_fallback
                    && self.result == M3PlayerActionResult::Air
                    && !self.inventory_callback_required))
            && (if placement {
                receipt.before_block_id() == "minecraft:air"
            } else if java_fallback {
                receipt.has_valid_block_break_java_fallback_baseline()
            } else {
                receipt.before_block_id() == "minecraft:glass"
            })
            && receipt.inventory_callback_receipt().is_some() == self.inventory_callback_required
            && if placement {
                receipt.start_packet_sequence() == receipt.completion_packet_sequence()
                    && receipt
                        .inventory_callback_receipt()
                        .is_some_and(|inventory| inventory.version() == 2)
            } else {
                receipt.completion_packet_sequence() > receipt.start_packet_sequence()
            }
            && self.result.matches_snapshot(snapshot)
    }

    pub fn result_block_id(&self) -> &'static str {
        self.result.block_id()
    }
}

impl M3PlayerActionPermit {
    /// The payload is canonical ASCII and remains below the mailbox's 2 KiB cap.
    pub fn encode(&self) -> String {
        let is_placement = self.phase == ActionPhase::Place;
        let version = if is_placement {
            4
        } else if self.inventory_callback_required {
            3
        } else {
            2
        };
        let mut encoded = format!(
            "RSFM|{version}|{}|{}|{}|{}|{}|{}|{}|minecraft:overworld|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
            M3_PLAYER_ACTION_PROTOCOL_VERSION,
            self.world_id,
            self.epoch,
            self.operation_sequence,
            self.idempotency_key,
            self.session_generation,
            self.player_uuid,
            self.position.x,
            self.position.y,
            self.position.z,
            direction_name(self.direction),
            self.start_packet_sequence,
            self.phase.as_str(),
            self.packet_sequence,
            if is_placement { "minecraft:air" } else { "minecraft:glass" },
            self.result.block_id(),
            MAX_PLAYER_ACTION_AGE.as_millis(),
            self.world_receipt_max_age.as_millis(),
        );
        if is_placement {
            encoded.push_str(&format!(
                "|{M3_PLAYER_INVENTORY_PLACEMENT_ID}|{M3_PLAYER_INVENTORY_DOMAIN_ID}|0|minecraft:stone|1|minecraft:air|0"
            ));
        } else if self.inventory_callback_required {
            encoded.push_str(&format!(
                "|{M3_PLAYER_INVENTORY_CALLBACK_ID}|{M3_PLAYER_INVENTORY_DOMAIN_ID}|0|minecraft:air|0|minecraft:diamond|1"
            ));
        }
        encoded
    }

    pub fn operation_sequence(&self) -> u64 {
        self.operation_sequence
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.idempotency_key
    }

    pub fn phase(&self) -> &'static str {
        self.phase.as_str()
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn session_generation(&self) -> u64 {
        self.session_generation
    }

    pub fn player_uuid(&self) -> Uuid {
        self.player_uuid
    }

    pub fn position(&self) -> (i32, i32, i32) {
        (self.position.x, self.position.y, self.position.z)
    }

    pub fn packet_sequence(&self) -> u32 {
        self.packet_sequence
    }

    pub fn start_packet_sequence(&self) -> u32 {
        self.start_packet_sequence
    }

    pub fn world_commit_expectation(&self) -> Option<M3PlayerActionWorldExpectation> {
        matches!(self.phase, ActionPhase::Stop | ActionPhase::Place).then_some(
            M3PlayerActionWorldExpectation {
                world_id: self.world_id,
                epoch: self.epoch,
                operation_sequence: self.operation_sequence,
                idempotency_key: self.idempotency_key,
                session_generation: self.session_generation,
                player_uuid: self.player_uuid,
                position: self.position,
                start_packet_sequence: self.start_packet_sequence,
                completion_packet_sequence: self.packet_sequence,
                result: self.result,
                deadline: self.deadline,
                inventory_callback_required: self.inventory_callback_required,
            },
        )
    }
}

/// Correlates one actual Rust-decoded START with its exact STOP or ABORT.
pub struct M3PlayerActionTracker {
    world_id: Uuid,
    epoch: Uuid,
    result: M3PlayerActionResult,
    next_operation_sequence: Option<u64>,
    pending: Option<PendingAction>,
    pending_world_receipt: Option<PendingAction>,
    require_world_receipt: bool,
    require_inventory_callback_receipt: bool,
    accepted_world_receipts: u64,
    maximum_operation_count: Option<u64>,
    failed: bool,
    placement_only: bool,
}

impl M3PlayerActionTracker {
    pub fn new(world_id: Uuid, epoch: Uuid, result: M3PlayerActionResult) -> Result<Self, String> {
        Self::new_with_world_receipt(world_id, epoch, result, false)
    }

    pub fn new_with_world_receipt(
        world_id: Uuid,
        epoch: Uuid,
        result: M3PlayerActionResult,
        require_world_receipt: bool,
    ) -> Result<Self, String> {
        Self::new_with_operation_limit(world_id, epoch, result, require_world_receipt, false, None)
    }

    /// Cancels state for a Java-confirmed closed session whose commit packet was never dispatched.
    /// The caller must retain world-action ownership until the matching Java close is confirmed.
    pub(crate) fn cancel_uncommitted_session(
        &mut self,
        session_generation: u64,
    ) -> Result<bool, String> {
        if self.failed {
            return Err("M3 player-action tracker is closed after a failed transaction".into());
        }
        if self
            .pending
            .as_ref()
            .is_some_and(|pending| pending.session_generation == session_generation)
        {
            self.pending = None;
            return Ok(true);
        }
        if self
            .pending_world_receipt
            .as_ref()
            .is_some_and(|pending| pending.session_generation == session_generation)
        {
            self.pending_world_receipt = None;
            return Ok(true);
        }
        if self.pending.is_some() || self.pending_world_receipt.is_some() {
            return Err(format!(
                "M3 player-action close for generation {session_generation} did not match the pending tracker owner"
            ));
        }
        Ok(false)
    }

    pub fn new_with_world_receipt_limit(
        world_id: Uuid,
        epoch: Uuid,
        result: M3PlayerActionResult,
        require_world_receipt: bool,
        maximum_operation_count: u64,
    ) -> Result<Self, String> {
        if maximum_operation_count == 0 {
            return Err("M3 player-action operation limit must be positive".into());
        }
        Self::new_with_operation_limit(
            world_id,
            epoch,
            result,
            require_world_receipt,
            false,
            Some(maximum_operation_count),
        )
    }

    pub fn new_with_inventory_callback_receipt_limit(
        world_id: Uuid,
        epoch: Uuid,
        result: M3PlayerActionResult,
        maximum_operation_count: u64,
    ) -> Result<Self, String> {
        if maximum_operation_count == 0 {
            return Err("M3 player-action operation limit must be positive".into());
        }
        Self::new_with_operation_limit(
            world_id,
            epoch,
            result,
            true,
            true,
            Some(maximum_operation_count),
        )
    }

    fn new_with_operation_limit(
        world_id: Uuid,
        epoch: Uuid,
        result: M3PlayerActionResult,
        require_world_receipt: bool,
        require_inventory_callback_receipt: bool,
        maximum_operation_count: Option<u64>,
    ) -> Result<Self, String> {
        if world_id.is_nil() || epoch.is_nil() {
            return Err("M3 player-action transaction requires non-nil world and epoch IDs".into());
        }
        if result == M3PlayerActionResult::Stone {
            return Err(
                "Stone is only available through the single-placement receipt tracker".into(),
            );
        }
        Ok(Self {
            world_id,
            epoch,
            result,
            next_operation_sequence: Some(1),
            pending: None,
            pending_world_receipt: None,
            require_world_receipt,
            require_inventory_callback_receipt,
            accepted_world_receipts: 0,
            maximum_operation_count,
            failed: false,
            placement_only: false,
        })
    }

    /// Creates a tracker restricted to exactly one protocol 763 Stone placement path.
    pub fn new_with_single_stone_placement_receipts(
        world_id: Uuid,
        epoch: Uuid,
        maximum_operation_count: u64,
    ) -> Result<Self, String> {
        if maximum_operation_count == 0 {
            return Err("M3 player-placement operation limit must be positive".into());
        }
        let mut tracker = Self::new_with_operation_limit(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
            true,
            Some(maximum_operation_count),
        )?;
        tracker.result = M3PlayerActionResult::Stone;
        tracker.placement_only = true;
        Ok(tracker)
    }

    pub fn observe(
        &mut self,
        session_generation: u64,
        player_uuid: Uuid,
        packet: PlayerActionC2s,
        now: Instant,
    ) -> Result<Option<M3PlayerActionPermit>, String> {
        if self.failed {
            return Err("M3 player-action tracker is closed after a failed transaction".into());
        }
        if self.placement_only {
            self.failed = true;
            return Err("M3 placement tracker rejected a block-break packet".into());
        }
        if session_generation == 0 || player_uuid.is_nil() {
            return Err("M3 player-action packet has no authenticated generation or UUID".into());
        }
        let Some(phase) = phase(packet.action) else {
            return Ok(None);
        };
        let packet_sequence = u32::try_from(packet.sequence.0)
            .map_err(|_| "M3 player-action packet has a negative protocol sequence".to_owned())?;
        validate_position(packet.position)?;

        match phase {
            ActionPhase::Start => {
                self.ensure_start_has_no_unresolved_action()?;
                let operation_sequence = self
                    .next_operation_sequence
                    .ok_or_else(|| "M3 player-action operation sequence exhausted".to_owned())?;
                if self
                    .maximum_operation_count
                    .is_some_and(|maximum| operation_sequence > maximum)
                {
                    self.failed = true;
                    return Err("M3 player-action exceeded its configured operation limit".into());
                }
                self.next_operation_sequence = operation_sequence.checked_add(1);
                let deadline = now
                    .checked_add(MAX_PLAYER_ACTION_AGE)
                    .ok_or_else(|| "M3 player-action monotonic deadline overflowed".to_owned())?;
                let pending = PendingAction {
                    operation_sequence,
                    idempotency_key: Uuid::new_v4(),
                    session_generation,
                    player_uuid,
                    position: packet.position,
                    start_packet_sequence: packet_sequence,
                    completion_packet_sequence: None,
                    deadline,
                };
                let permit = self.permit(
                    &pending,
                    ActionPhase::Start,
                    packet_sequence,
                    packet.direction,
                );
                self.pending = Some(pending);
                Ok(Some(permit))
            }
            ActionPhase::Stop | ActionPhase::Abort => {
                let Some(pending) = self.pending.as_ref() else {
                    return if phase == ActionPhase::Abort {
                        Ok(None)
                    } else {
                        Err("M3 player-action completion has no matching START".into())
                    };
                };
                if now >= pending.deadline {
                    self.pending = None;
                    return Err(
                        "M3 player-action transaction exceeded its monotonic deadline".into(),
                    );
                }
                let session_generation_matches = pending.session_generation == session_generation;
                let player_uuid_matches = pending.player_uuid == player_uuid;
                let position_matches = pending.position == packet.position;
                if !session_generation_matches || !player_uuid_matches || !position_matches {
                    self.pending = None;
                    return Err(format!(
                        "M3 player-action completion changed identity: session_generation_matches={session_generation_matches} player_uuid_matches={player_uuid_matches} position_matches={position_matches}"
                    ));
                }
                if packet_sequence <= pending.start_packet_sequence {
                    self.pending = None;
                    return Err("M3 player-action completion sequence did not advance".into());
                }
                let mut permit = self.permit(pending, phase, packet_sequence, packet.direction);
                if phase == ActionPhase::Stop && self.require_world_receipt {
                    let mut committed = pending.clone();
                    committed.completion_packet_sequence = Some(packet_sequence);
                    let receipt_deadline = now
                        .checked_add(MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE)
                        .ok_or_else(|| {
                            "M3 player-action world receipt deadline overflowed".to_owned()
                        })?;
                    committed.deadline = receipt_deadline;
                    permit.deadline = receipt_deadline;
                    self.pending_world_receipt = Some(committed);
                }
                self.pending = None;
                Ok(Some(permit))
            }
            ActionPhase::Place => unreachable!("block-break packet cannot be a placement"),
        }
    }

    /// Issues a one-packet permit for placing one Stone in the adjacent Overworld cell.
    pub fn observe_placement(
        &mut self,
        session_generation: u64,
        player_uuid: Uuid,
        packet: PlayerInteractBlockC2s,
        now: Instant,
    ) -> Result<Option<M3PlayerActionPermit>, String> {
        if !self.placement_only {
            return Ok(None);
        }
        if self.failed {
            return Err("M3 player-placement tracker is closed after a failed transaction".into());
        }
        if session_generation == 0 || player_uuid.is_nil() {
            self.failed = true;
            return Err(
                "M3 player-placement packet has no authenticated generation or UUID".into(),
            );
        }
        if packet.hand != Hand::Main {
            self.failed = true;
            return Err("M3 player placement only permits the main hand".into());
        }
        validate_position(packet.position)?;
        let target = packet.position.get_in_direction(packet.face);
        validate_position(target)?;
        let packet_sequence = match u32::try_from(packet.sequence.0) {
            Ok(sequence) => sequence,
            Err(_) => {
                self.failed = true;
                return Err("M3 player-placement packet has a negative protocol sequence".into());
            }
        };
        if self.pending.is_some() || self.pending_world_receipt.is_some() {
            self.failed = true;
            return Err(
                "M3 player placement arrived before the prior operation was read back".into(),
            );
        }
        let operation_sequence = self
            .next_operation_sequence
            .ok_or_else(|| "M3 player-placement operation sequence exhausted".to_owned())?;
        if self
            .maximum_operation_count
            .is_some_and(|maximum| operation_sequence > maximum)
        {
            self.failed = true;
            return Err("M3 player-placement exceeded its configured operation limit".into());
        }
        self.next_operation_sequence = operation_sequence.checked_add(1);
        let deadline = now
            .checked_add(MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE)
            .ok_or_else(|| "M3 player-placement receipt deadline overflowed".to_owned())?;
        let pending = PendingAction {
            operation_sequence,
            idempotency_key: Uuid::new_v4(),
            session_generation,
            player_uuid,
            position: target,
            start_packet_sequence: packet_sequence,
            completion_packet_sequence: Some(packet_sequence),
            deadline,
        };
        let permit = self.permit(&pending, ActionPhase::Place, packet_sequence, packet.face);
        self.pending_world_receipt = Some(pending);
        Ok(Some(permit))
    }

    /// Expires only an unmatched START, which no world commit has been dispatched for. The
    /// owning player session is rejected by the caller; the tracker itself stays usable.
    pub(crate) fn expire_pending_start(&mut self, now: Instant) -> Option<u64> {
        if self.failed {
            return None;
        }
        let expired = self
            .pending
            .as_ref()
            .is_some_and(|pending| now >= pending.deadline);
        if !expired {
            return None;
        }
        let generation = self.pending.take()?.session_generation;
        Some(generation)
    }

    /// Whether an unmatched START has outlived its age bound at `now`, and if so its session.
    pub(crate) fn pending_start_expired_at(&self, now: Instant) -> Option<u64> {
        self.pending
            .as_ref()
            .filter(|pending| now >= pending.deadline)
            .map(|pending| pending.session_generation)
    }

    pub fn check_deadline(&mut self, now: Instant) -> Result<(), String> {
        if self
            .pending
            .as_ref()
            .is_some_and(|pending| now >= pending.deadline)
        {
            self.pending = None;
            self.failed = true;
            return Err(
                "M3 player-action START expired before a matching completion packet".into(),
            );
        }
        if self
            .pending_world_receipt
            .as_ref()
            .is_some_and(|pending| now >= pending.deadline)
        {
            self.pending_world_receipt = None;
            self.failed = true;
            return Err(
                "M3 player-action result was not read back before its monotonic deadline".into(),
            );
        }
        Ok(())
    }

    /// Accepts only the exact live-world state produced by this Rust-issued STOP operation.
    pub fn confirm_world_snapshot(&mut self, snapshot: &M3WorldSnapshot) -> Result<(), String> {
        let Some(pending) = self.pending_world_receipt.as_ref() else {
            return if self.require_world_receipt {
                self.failed = true;
                Err("M3 player-action world snapshot has no pending Rust STOP operation".into())
            } else {
                Ok(())
            };
        };
        if snapshot.recorded_at() >= pending.deadline {
            self.pending_world_receipt = None;
            self.failed = true;
            return Err("M3 player-action result arrived after its monotonic deadline".into());
        }
        let Some(receipt) = snapshot.player_action_receipt() else {
            self.pending_world_receipt = None;
            self.failed = true;
            return Err("M3 player-action world snapshot omitted its versioned receipt".into());
        };
        let placement = self.placement_only;
        let java_fallback = receipt.is_block_break_java_fallback();
        let matches = snapshot.world_id() == self.world_id
            && snapshot.epoch() == self.epoch
            && receipt.operation_sequence() == pending.operation_sequence
            && receipt.idempotency_key() == pending.idempotency_key
            && receipt.start_packet_sequence() == pending.start_packet_sequence
            && Some(receipt.completion_packet_sequence()) == pending.completion_packet_sequence
            && snapshot.session_generation() == pending.session_generation
            && snapshot.player_uuid() == pending.player_uuid
            && is_supported_m3_dimension(snapshot.dimension())
            && snapshot.position() == (pending.position.x, pending.position.y, pending.position.z)
            && (receipt.version() == if placement { 2 } else { 1 }
                || (java_fallback
                    && self.result == M3PlayerActionResult::Air
                    && !self.require_inventory_callback_receipt))
            && (if placement {
                receipt.before_block_id() == "minecraft:air"
            } else if java_fallback {
                receipt.has_valid_block_break_java_fallback_baseline()
            } else {
                receipt.before_block_id() == "minecraft:glass"
            })
            && receipt.inventory_callback_receipt().is_some()
                == self.require_inventory_callback_receipt
            && if placement {
                receipt.start_packet_sequence() == receipt.completion_packet_sequence()
                    && receipt
                        .inventory_callback_receipt()
                        .is_some_and(|inventory| inventory.version() == 2)
            } else {
                receipt.completion_packet_sequence() > receipt.start_packet_sequence()
            }
            && self.result.matches_snapshot(snapshot);
        if !matches {
            self.pending_world_receipt = None;
            self.failed = true;
            return Err(
                "M3 live-world receipt does not match the exact Rust player-action operation"
                    .into(),
            );
        }
        self.pending_world_receipt = None;
        let Some(accepted_world_receipts) = self.accepted_world_receipts.checked_add(1) else {
            self.failed = true;
            return Err("M3 player-action world receipt counter exhausted".into());
        };
        self.accepted_world_receipts = accepted_world_receipts;
        Ok(())
    }

    pub fn accepted_world_receipts(&self) -> u64 {
        self.accepted_world_receipts
    }

    pub(crate) fn has_unresolved_action(&self) -> bool {
        self.pending.is_some() || self.pending_world_receipt.is_some()
    }

    pub(crate) fn ensure_start_has_no_unresolved_action(&self) -> Result<(), String> {
        if self.has_unresolved_action() {
            Err("M3 player-action START arrived before the prior action completed and was read back".into())
        } else {
            Ok(())
        }
    }

    pub fn expects_single_stone_placement(&self) -> bool {
        self.placement_only
    }

    fn permit(
        &self,
        pending: &PendingAction,
        phase: ActionPhase,
        packet_sequence: u32,
        direction: Direction,
    ) -> M3PlayerActionPermit {
        M3PlayerActionPermit {
            world_id: self.world_id,
            epoch: self.epoch,
            operation_sequence: pending.operation_sequence,
            idempotency_key: pending.idempotency_key,
            session_generation: pending.session_generation,
            player_uuid: pending.player_uuid,
            position: pending.position,
            direction,
            start_packet_sequence: pending.start_packet_sequence,
            phase,
            packet_sequence,
            result: self.result,
            deadline: pending.deadline,
            inventory_callback_required: self.require_inventory_callback_receipt,
            world_receipt_max_age: if self.require_world_receipt {
                MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE
            } else {
                MAX_PLAYER_ACTION_AGE
            },
        }
    }
}

fn phase(action: PlayerAction) -> Option<ActionPhase> {
    match action {
        PlayerAction::StartDestroyBlock => Some(ActionPhase::Start),
        PlayerAction::StopDestroyBlock => Some(ActionPhase::Stop),
        PlayerAction::AbortDestroyBlock => Some(ActionPhase::Abort),
        PlayerAction::DropAllItems
        | PlayerAction::DropItem
        | PlayerAction::ReleaseUseItem
        | PlayerAction::SwapItemWithOffhand => None,
    }
}

fn validate_position(position: BlockPos) -> Result<(), String> {
    const MAX_COORDINATE: i32 = 29_999_984;
    if position.x.abs_diff(0) > MAX_COORDINATE as u32
        || position.z.abs_diff(0) > MAX_COORDINATE as u32
        || !(-64..=319).contains(&position.y)
    {
        return Err("M3 player-action target is outside the bounded Overworld block range".into());
    }
    Ok(())
}

fn direction_name(direction: Direction) -> &'static str {
    match direction {
        Direction::Down => "down",
        Direction::Up => "up",
        Direction::North => "north",
        Direction::South => "south",
        Direction::West => "west",
        Direction::East => "east",
    }
}

#[cfg(test)]
mod tests {
    use super::{
        M3PlayerActionResult, M3PlayerActionTracker, M3PlayerActionWorldExpectation,
        MAX_PLAYER_ACTION_AGE, MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE,
    };
    use crate::m3_world_snapshot::{
        M3PlayerActionWorldReceipt, M3PlayerInventoryCallbackReceipt, M3WorldSnapshot,
        M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
        M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION, M3_PLAYER_INVENTORY_CALLBACK_ID,
        M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION, M3_PLAYER_INVENTORY_DOMAIN_ID,
    };
    use std::time::{Duration, Instant};
    use uuid::Uuid;
    use valence::protocol::{
        packets::play::{player_action_c2s::PlayerAction, PlayerActionC2s, PlayerInteractBlockC2s},
        BlockPos, Direction, Hand, VarInt,
    };

    fn placement_tracker() -> M3PlayerActionTracker {
        M3PlayerActionTracker::new_with_single_stone_placement_receipts(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            1,
        )
        .unwrap()
    }

    fn placement_packet(hand: Hand, sequence: i32) -> PlayerInteractBlockC2s {
        PlayerInteractBlockC2s {
            hand,
            position: BlockPos::new(20, 63, -10),
            face: Direction::Up,
            cursor_pos: Default::default(),
            head_inside_block: false,
            sequence: VarInt(sequence),
        }
    }

    #[test]
    fn stone_placement_permit_binds_the_adjacent_cell_and_single_packet_receipt() {
        let mut tracker = placement_tracker();
        let permit = tracker
            .observe_placement(
                7,
                Uuid::from_u128(3),
                placement_packet(Hand::Main, 41),
                Instant::now(),
            )
            .unwrap()
            .unwrap();

        assert_eq!(permit.phase(), "place");
        assert_eq!(permit.position(), (20, 64, -10));
        assert_eq!(permit.start_packet_sequence(), 41);
        assert_eq!(permit.packet_sequence(), 41);
        let fields: Vec<_> = permit.encode().split('|').map(str::to_owned).collect();
        assert_eq!(fields.len(), 28);
        assert_eq!(fields[1], "4");
        assert_eq!(fields[14], "41");
        assert_eq!(fields[15], "place");
        assert_eq!(fields[16], "41");
        assert_eq!(fields[17], "minecraft:air");
        assert_eq!(fields[18], "minecraft:stone");
        assert_eq!(fields[21], "minecraft:vanilla_block_placement");
        assert_eq!(fields[24], "minecraft:stone");
        assert_eq!(fields[25], "1");
        assert_eq!(fields[26], "minecraft:air");
        assert_eq!(fields[27], "0");
        let expectation = permit.world_commit_expectation().unwrap();
        assert!(expectation.matches_dispatch(
            permit.operation_sequence(),
            permit.idempotency_key(),
            permit.session_generation(),
            permit.player_uuid(),
            permit.position(),
            41,
            41,
        ));
    }

    #[test]
    fn stone_placement_tracker_rejects_wrong_hand_replay_and_break_packets_closed() {
        let mut wrong_hand = placement_tracker();
        assert!(wrong_hand
            .observe_placement(
                7,
                Uuid::from_u128(3),
                placement_packet(Hand::Off, 41),
                Instant::now(),
            )
            .is_err());
        assert!(wrong_hand
            .observe_placement(
                7,
                Uuid::from_u128(3),
                placement_packet(Hand::Main, 42),
                Instant::now(),
            )
            .is_err());

        let mut pending_receipt = placement_tracker();
        pending_receipt
            .observe_placement(
                7,
                Uuid::from_u128(3),
                placement_packet(Hand::Main, 41),
                Instant::now(),
            )
            .unwrap();
        assert!(pending_receipt
            .observe_placement(
                7,
                Uuid::from_u128(3),
                placement_packet(Hand::Main, 42),
                Instant::now(),
            )
            .is_err());

        let mut wrong_packet_kind = placement_tracker();
        assert!(wrong_packet_kind
            .observe(
                7,
                Uuid::from_u128(3),
                PlayerActionC2s {
                    action: PlayerAction::StartDestroyBlock,
                    position: BlockPos::new(20, 63, -10),
                    direction: Direction::Up,
                    sequence: VarInt(41),
                },
                Instant::now(),
            )
            .is_err());
    }

    fn tracker(result: M3PlayerActionResult) -> M3PlayerActionTracker {
        M3PlayerActionTracker::new(
            Uuid::parse_str("a3dc97a6-00bb-49b6-a8b2-30c723400001").unwrap(),
            Uuid::parse_str("a3dc97a6-00bb-49b6-a8b2-30c723400002").unwrap(),
            result,
        )
        .unwrap()
    }

    fn receipt_snapshot(
        world_id: Uuid,
        epoch: Uuid,
        player: Uuid,
        position: BlockPos,
        operation_sequence: u64,
        action_idempotency_key: Uuid,
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        before_block_id: &str,
        after_block_id: &str,
        after_block_state_id: i32,
    ) -> M3WorldSnapshot {
        let receipt = M3PlayerActionWorldReceipt::new(
            1,
            operation_sequence,
            action_idempotency_key,
            start_packet_sequence,
            completion_packet_sequence,
            before_block_id.to_owned(),
            21,
        )
        .unwrap();
        M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(99),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            after_block_id.into(),
            after_block_state_id,
            receipt,
        )
        .unwrap()
    }

    fn packet(action: PlayerAction, position: BlockPos, sequence: i32) -> PlayerActionC2s {
        packet_with_direction(action, position, Direction::Up, sequence)
    }

    fn packet_with_direction(
        action: PlayerAction,
        position: BlockPos,
        direction: Direction,
        sequence: i32,
    ) -> PlayerActionC2s {
        PlayerActionC2s {
            action,
            position,
            direction,
            sequence: VarInt(sequence),
        }
    }

    #[test]
    fn emits_one_identity_bound_permit_for_matching_start_and_stop() {
        let now = Instant::now();
        let position = BlockPos::new(-16, 70, 32);
        let player = Uuid::new_v4();
        let mut tracker = tracker(M3PlayerActionResult::Air);
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 1),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 2),
                now + Duration::from_millis(750),
            )
            .unwrap()
            .unwrap();

        assert_eq!(start.operation_sequence(), 1);
        assert_eq!(start.idempotency_key(), stop.idempotency_key());
        assert_eq!(start.phase(), "start");
        assert_eq!(stop.phase(), "stop");
        assert!(start.encode().is_ascii());
        assert!(start.encode().len() <= 2048);
        assert!(start
            .encode()
            .contains("|minecraft:glass|minecraft:air|2000|2000"));
    }

    #[test]
    fn operation_limit_allows_second_action_after_first_session_aborts() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let position = BlockPos::new(128, 64, 265);
        let first_player = Uuid::from_u128(3);
        let second_player = Uuid::from_u128(4);
        let mut tracker = M3PlayerActionTracker::new_with_inventory_callback_receipt_limit(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            2,
        )
        .unwrap();

        let first_start = tracker
            .observe(
                1,
                first_player,
                packet(PlayerAction::StartDestroyBlock, position, 2),
                now,
            )
            .unwrap()
            .unwrap();
        let first_abort = tracker
            .observe(
                1,
                first_player,
                packet(PlayerAction::AbortDestroyBlock, position, 3),
                now + Duration::from_millis(10),
            )
            .unwrap()
            .unwrap();
        let promoted_start = tracker
            .observe(
                2,
                second_player,
                packet(PlayerAction::StartDestroyBlock, position, 2),
                now + Duration::from_millis(20),
            )
            .unwrap()
            .unwrap();

        assert_eq!(first_start.operation_sequence(), 1);
        assert_eq!(first_abort.operation_sequence(), 1);
        assert_eq!(promoted_start.operation_sequence(), 2);
        assert_eq!(promoted_start.session_generation(), 2);
        assert_eq!(promoted_start.player_uuid(), second_player);
    }

    #[test]
    fn accepts_a_face_change_while_preserving_each_exact_packet_face() {
        let now = Instant::now();
        let position = BlockPos::new(8, 70, -3);
        let player = Uuid::new_v4();
        let mut tracker = tracker(M3PlayerActionResult::Air);
        let start = tracker
            .observe(
                7,
                player,
                packet_with_direction(PlayerAction::StartDestroyBlock, position, Direction::Up, 10),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet_with_direction(
                    PlayerAction::StopDestroyBlock,
                    position,
                    Direction::North,
                    11,
                ),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();

        assert!(start
            .encode()
            .contains("|minecraft:overworld|8|70|-3|up|10|start|10|"));
        assert!(stop
            .encode()
            .contains("|minecraft:overworld|8|70|-3|north|10|stop|11|"));
    }

    #[test]
    fn rejects_a_completion_for_a_different_block_position() {
        let now = Instant::now();
        let position = BlockPos::new(8, 70, -3);
        let player = Uuid::new_v4();
        let mut tracker = tracker(M3PlayerActionResult::Air);
        tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 10),
                now,
            )
            .unwrap();

        let error = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, BlockPos::new(9, 70, -3), 11),
                now + Duration::from_millis(100),
            )
            .unwrap_err();

        assert!(error.contains("position_matches=false"));
    }

    #[test]
    fn inventory_callback_mode_issues_v3_permits_and_requires_its_exact_world_receipt() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(11);
        let epoch = Uuid::from_u128(12);
        let player = Uuid::from_u128(13);
        let position = BlockPos::new(4, 70, -3);
        let mut tracker = M3PlayerActionTracker::new_with_inventory_callback_receipt_limit(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            1,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 10),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 11),
                now + Duration::from_millis(1),
            )
            .unwrap()
            .unwrap();
        for permit in [&start, &stop] {
            assert!(permit.encode().starts_with("RSFM|3|763|"));
            assert!(permit
                .encode()
                .contains("|minecraft:glass|minecraft:air|2000|30000|"));
            assert!(permit.encode().contains(
                "|rsfabric_m3_inventory_probe:player_block_break_after|player_inventory|0|minecraft:air|0|minecraft:diamond|1"
            ));
            assert!(permit.encode().is_ascii());
            assert!(permit.encode().len() <= 2048);
        }

        let inventory_receipt = M3PlayerInventoryCallbackReceipt::new(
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
        let action_receipt = M3PlayerActionWorldReceipt::new_with_inventory_callback(
            1,
            stop.operation_sequence(),
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass".into(),
            21,
            Some(inventory_receipt),
        )
        .unwrap();
        let snapshot = M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(14),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            action_receipt,
        )
        .unwrap();
        assert!(stop
            .world_commit_expectation()
            .unwrap()
            .matches_snapshot(&snapshot));
        tracker.confirm_world_snapshot(&snapshot).unwrap();
        assert_eq!(tracker.accepted_world_receipts(), 1);
    }

    #[test]
    fn abort_closes_the_pair_without_authorizing_a_later_stop() {
        let now = Instant::now();
        let position = BlockPos::new(16, 70, -32);
        let player = Uuid::new_v4();
        let mut tracker = tracker(M3PlayerActionResult::GoldBlock);
        tracker
            .observe(
                3,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 5),
                now,
            )
            .unwrap();
        let abort = tracker
            .observe(
                3,
                player,
                packet(PlayerAction::AbortDestroyBlock, position, 6),
                now + Duration::from_millis(1),
            )
            .unwrap()
            .unwrap();
        assert_eq!(abort.phase(), "abort");
        assert!(tracker
            .observe(
                3,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 7),
                now + Duration::from_millis(2),
            )
            .is_err());
        assert!(abort
            .encode()
            .contains("|minecraft:glass|minecraft:gold_block|2000|2000"));
    }

    #[test]
    fn rejects_stale_duplicate_reordered_and_expired_completions() {
        let now = Instant::now();
        let position = BlockPos::new(1, 70, 2);
        let player = Uuid::new_v4();

        let mut duplicate = tracker(M3PlayerActionResult::Air);
        duplicate
            .observe(
                1,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 1),
                now,
            )
            .unwrap();
        assert!(duplicate
            .observe(
                1,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 2),
                now,
            )
            .is_err());

        let mut reordered = tracker(M3PlayerActionResult::Air);
        assert!(reordered
            .observe(
                1,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 1),
                now,
            )
            .is_err());

        let mut stale = tracker(M3PlayerActionResult::Air);
        stale
            .observe(
                1,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 1),
                now,
            )
            .unwrap();
        assert!(stale
            .observe(
                2,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 2),
                now,
            )
            .is_err());

        let mut expired = tracker(M3PlayerActionResult::Air);
        expired
            .observe(
                1,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 1),
                now,
            )
            .unwrap();
        assert!(expired
            .observe(
                1,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 2),
                now + MAX_PLAYER_ACTION_AGE,
            )
            .is_err());
        assert!(expired.check_deadline(now + MAX_PLAYER_ACTION_AGE).is_ok());
    }

    #[test]
    fn accepts_only_the_exact_rust_action_receipt_and_consumes_it_once() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();
        assert!(stop
            .encode()
            .contains("|minecraft:glass|minecraft:air|2000|30000"));
        let snapshot = receipt_snapshot(
            world_id,
            epoch,
            player,
            position,
            stop.operation_sequence(),
            stop.idempotency_key(),
            start.packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass",
            "minecraft:air",
            0,
        );

        assert_eq!(tracker.accepted_world_receipts(), 0);
        tracker.confirm_world_snapshot(&snapshot).unwrap();
        assert_eq!(tracker.accepted_world_receipts(), 1);
        assert!(tracker.confirm_world_snapshot(&snapshot).is_err());
        assert_eq!(tracker.accepted_world_receipts(), 1);
    }

    #[test]
    fn accepts_an_exact_java_fallback_receipt_for_a_non_glass_vanilla_break() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();
        let receipt = M3PlayerActionWorldReceipt::new(
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
            stop.operation_sequence(),
            stop.idempotency_key(),
            start.packet_sequence(),
            stop.packet_sequence(),
            "minecraft:gold_block".into(),
            34,
        )
        .unwrap()
        .unwrap();
        let snapshot = M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(99),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            Some(receipt),
        )
        .unwrap();

        assert!(stop
            .world_commit_expectation()
            .is_some_and(|expectation| expectation.matches_snapshot(&snapshot)));
        let wrong_result = M3PlayerActionWorldExpectation {
            world_id,
            epoch,
            operation_sequence: stop.operation_sequence(),
            idempotency_key: stop.idempotency_key(),
            session_generation: 7,
            player_uuid: player,
            position,
            start_packet_sequence: start.packet_sequence(),
            completion_packet_sequence: stop.packet_sequence(),
            result: M3PlayerActionResult::GoldBlock,
            deadline: now + Duration::from_secs(1),
            inventory_callback_required: false,
        };
        assert!(!wrong_result.matches_snapshot(&snapshot));
        tracker.confirm_world_snapshot(&snapshot).unwrap();
        assert_eq!(tracker.accepted_world_receipts(), 1);
    }

    #[test]
    fn accepts_callback_interest_java_fallback_receipt_for_the_exact_glass_baseline() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();
        let receipt = M3PlayerActionWorldReceipt::new(
            M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION,
            stop.operation_sequence(),
            stop.idempotency_key(),
            start.packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass".into(),
            21,
        )
        .unwrap()
        .unwrap();
        let snapshot = M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(99),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            Some(receipt),
        )
        .unwrap();
        tracker.confirm_world_snapshot(&snapshot).unwrap();
        assert_eq!(tracker.accepted_world_receipts(), 1);
    }

    #[test]
    fn java_fallback_receipt_cannot_replace_a_fabric_callback_receipt() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_inventory_callback_receipt_limit(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            1,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();
        let receipt = M3PlayerActionWorldReceipt::new(
            M3_PLAYER_ACTION_JAVA_FALLBACK_RECEIPT_VERSION,
            stop.operation_sequence(),
            stop.idempotency_key(),
            start.packet_sequence(),
            stop.packet_sequence(),
            "minecraft:gold_block".into(),
            34,
        )
        .unwrap()
        .unwrap();
        let snapshot = M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(99),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            Some(receipt),
        )
        .unwrap();

        assert!(tracker.confirm_world_snapshot(&snapshot).is_err());
        assert_eq!(tracker.accepted_world_receipts(), 0);
    }

    #[test]
    fn enforces_operation_limit_after_accepting_the_exact_world_receipt() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt_limit(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
            1,
        )
        .unwrap();
        let start = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap()
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();
        let snapshot = receipt_snapshot(
            world_id,
            epoch,
            player,
            position,
            stop.operation_sequence(),
            stop.idempotency_key(),
            start.packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass",
            "minecraft:air",
            0,
        );

        tracker.confirm_world_snapshot(&snapshot).unwrap();
        assert_eq!(tracker.accepted_world_receipts(), 1);
        assert!(tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 35),
                now + Duration::from_millis(200),
            )
            .unwrap_err()
            .contains("operation limit"));
    }

    #[test]
    fn rejects_player_action_receipts_with_wrong_operation_or_live_world_result() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 33),
                now,
            )
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 34),
                now + Duration::from_millis(100),
            )
            .unwrap()
            .unwrap();

        let wrong_operation = receipt_snapshot(
            world_id,
            epoch,
            player,
            position,
            stop.operation_sequence() + 1,
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass",
            "minecraft:air",
            0,
        );
        assert!(tracker.confirm_world_snapshot(&wrong_operation).is_err());

        let wrong_after_state = receipt_snapshot(
            world_id,
            epoch,
            player,
            position,
            stop.operation_sequence(),
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass",
            "minecraft:gold_block",
            2091,
        );
        assert!(tracker.confirm_world_snapshot(&wrong_after_state).is_err());

        let wrong_position = receipt_snapshot(
            world_id,
            epoch,
            player,
            BlockPos::new(position.x + 1, position.y, position.z),
            stop.operation_sequence(),
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass",
            "minecraft:air",
            0,
        );
        assert!(tracker.confirm_world_snapshot(&wrong_position).is_err());
    }

    #[test]
    fn tracker_accepts_snapshot_recorded_before_deadline_even_if_confirmed_afterward() {
        let started_at = Instant::now() - Duration::from_secs(10);
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(1, 70, 2);
        let idempotency_key = Uuid::from_u128(4);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 10),
                started_at,
            )
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 11),
                started_at + Duration::from_millis(10),
            )
            .unwrap()
            .unwrap();
        let receipt = M3PlayerActionWorldReceipt::new(
            1,
            stop.operation_sequence(),
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass".into(),
            21,
        )
        .unwrap();
        let receipt_recorded_at =
            started_at + Duration::from_millis(10) + MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE
                - Duration::from_nanos(1);
        let snapshot = M3WorldSnapshot::new_at(
            world_id,
            epoch,
            idempotency_key,
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            receipt,
            receipt_recorded_at,
        )
        .unwrap();

        assert!(Instant::now() >= started_at + MAX_PLAYER_ACTION_AGE);
        tracker
            .confirm_world_snapshot(&snapshot)
            .expect("a timely gate receipt must not expire while transport is scheduled later");
    }

    #[test]
    fn unmatched_start_expiry_is_session_scoped_and_leaves_the_tracker_usable() {
        let now = Instant::now();
        let position = BlockPos::new(1, 70, 2);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                Uuid::from_u128(3),
                packet(PlayerAction::StartDestroyBlock, position, 10),
                now,
            )
            .unwrap();
        assert_eq!(
            tracker.pending_start_expired_at(now + MAX_PLAYER_ACTION_AGE - Duration::from_nanos(1)),
            None
        );
        assert_eq!(
            tracker.pending_start_expired_at(now + MAX_PLAYER_ACTION_AGE),
            Some(7)
        );

        // The owning session is named, its START is cleared, and no tracker-wide failure is set.
        assert_eq!(
            tracker.expire_pending_start(now + MAX_PLAYER_ACTION_AGE),
            Some(7)
        );
        assert!(tracker.check_deadline(now + MAX_PLAYER_ACTION_AGE).is_ok());
        assert!(tracker
            .observe(
                8,
                Uuid::from_u128(4),
                packet(PlayerAction::StartDestroyBlock, position, 11),
                now + MAX_PLAYER_ACTION_AGE + Duration::from_millis(1),
            )
            .unwrap()
            .is_some());
    }

    #[test]
    fn missing_action_world_receipt_expires_and_blocks_the_next_operation() {
        let now = Instant::now();
        let position = BlockPos::new(1, 70, 2);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                Uuid::from_u128(3),
                packet(PlayerAction::StartDestroyBlock, position, 10),
                now,
            )
            .unwrap();
        tracker
            .observe(
                7,
                Uuid::from_u128(3),
                packet(PlayerAction::StopDestroyBlock, position, 11),
                now + Duration::from_millis(10),
            )
            .unwrap();
        let receipt_deadline =
            now + Duration::from_millis(10) + MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE;
        assert!(tracker.check_deadline(now + MAX_PLAYER_ACTION_AGE).is_ok());
        assert!(tracker.check_deadline(receipt_deadline).is_err());
        let next_operation = tracker
            .observe(
                7,
                Uuid::from_u128(3),
                packet(PlayerAction::StartDestroyBlock, position, 12),
                now + Duration::from_millis(20),
            )
            .expect_err("expired required receipt must close the tracker");
        assert!(next_operation.contains("closed after a failed transaction"));
    }

    #[test]
    fn missing_action_world_receipt_fails_the_tracker_immediately() {
        let now = Instant::now();
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(1, 70, 2);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 10),
                now,
            )
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StopDestroyBlock, position, 11),
                now + Duration::from_millis(10),
            )
            .unwrap()
            .unwrap();
        let snapshot = M3WorldSnapshot::new(
            world_id,
            epoch,
            Uuid::from_u128(99),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            None,
        )
        .unwrap();

        let missing_receipt = tracker
            .confirm_world_snapshot(&snapshot)
            .expect_err("a strict action transaction must require its exact receipt");
        assert!(missing_receipt.contains("omitted its versioned receipt"));
        let next_operation = tracker
            .observe(
                7,
                player,
                packet(PlayerAction::StartDestroyBlock, position, 12),
                now + Duration::from_millis(20),
            )
            .expect_err("a missing receipt must fail the tracker closed immediately");
        assert!(next_operation.contains("closed after a failed transaction"));
        assert_eq!(stop.operation_sequence(), 1);
    }
}
