//! Bounded identity for a real Protocol 763 player block-action pair.
//!
//! This authorizes one exact Java handler operation. Java remains the only
//! physical world writer, and this module does not assign tick-domain owner.

use std::time::{Duration, Instant};

use uuid::Uuid;
use valence::protocol::{
    packets::play::{player_action_c2s::PlayerAction, PlayerActionC2s},
    BlockPos, Direction,
};

pub const M3_PLAYER_ACTION_PROTOCOL_VERSION: u32 = 763;
pub const MAX_PLAYER_ACTION_AGE: Duration = Duration::from_secs(2);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3PlayerActionResult {
    Air,
    GoldBlock,
}

impl M3PlayerActionResult {
    pub fn block_id(self) -> &'static str {
        match self {
            Self::Air => "minecraft:air",
            Self::GoldBlock => "minecraft:gold_block",
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ActionPhase {
    Start,
    Stop,
    Abort,
}

impl ActionPhase {
    fn as_str(self) -> &'static str {
        match self {
            Self::Start => "start",
            Self::Stop => "stop",
            Self::Abort => "abort",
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
    direction: Direction,
    start_packet_sequence: u32,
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
}

impl M3PlayerActionPermit {
    /// The payload is canonical ASCII and remains below the mailbox's 2 KiB cap.
    pub fn encode(&self) -> String {
        format!(
            "RSFM|1|{}|{}|{}|{}|{}|{}|{}|minecraft:overworld|{}|{}|{}|{}|{}|{}|{}|minecraft:glass|{}|{}",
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
            self.result.block_id(),
            MAX_PLAYER_ACTION_AGE.as_millis(),
        )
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
}

/// Correlates one actual Rust-decoded START with its exact STOP or ABORT.
pub struct M3PlayerActionTracker {
    world_id: Uuid,
    epoch: Uuid,
    result: M3PlayerActionResult,
    next_operation_sequence: Option<u64>,
    pending: Option<PendingAction>,
}

impl M3PlayerActionTracker {
    pub fn new(world_id: Uuid, epoch: Uuid, result: M3PlayerActionResult) -> Result<Self, String> {
        if world_id.is_nil() || epoch.is_nil() {
            return Err("M3 player-action transaction requires non-nil world and epoch IDs".into());
        }
        Ok(Self {
            world_id,
            epoch,
            result,
            next_operation_sequence: Some(1),
            pending: None,
        })
    }

    pub fn observe(
        &mut self,
        session_generation: u64,
        player_uuid: Uuid,
        packet: PlayerActionC2s,
        now: Instant,
    ) -> Result<Option<M3PlayerActionPermit>, String> {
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
                if self.pending.is_some() {
                    return Err(
                        "M3 player-action START arrived before the prior action completed".into(),
                    );
                }
                let operation_sequence = self
                    .next_operation_sequence
                    .ok_or_else(|| "M3 player-action operation sequence exhausted".to_owned())?;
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
                    direction: packet.direction,
                    start_packet_sequence: packet_sequence,
                    deadline,
                };
                let permit = self.permit(&pending, ActionPhase::Start, packet_sequence);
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
                if pending.session_generation != session_generation
                    || pending.player_uuid != player_uuid
                    || pending.position != packet.position
                    || pending.direction != packet.direction
                {
                    self.pending = None;
                    return Err(
                        "M3 player-action completion changed session or target identity".into(),
                    );
                }
                if packet_sequence <= pending.start_packet_sequence {
                    self.pending = None;
                    return Err("M3 player-action completion sequence did not advance".into());
                }
                let permit = self.permit(pending, phase, packet_sequence);
                self.pending = None;
                Ok(Some(permit))
            }
        }
    }

    pub fn check_deadline(&mut self, now: Instant) -> Result<(), String> {
        if self
            .pending
            .as_ref()
            .is_some_and(|pending| now >= pending.deadline)
        {
            self.pending = None;
            return Err(
                "M3 player-action START expired before a matching completion packet".into(),
            );
        }
        Ok(())
    }

    fn permit(
        &self,
        pending: &PendingAction,
        phase: ActionPhase,
        packet_sequence: u32,
    ) -> M3PlayerActionPermit {
        M3PlayerActionPermit {
            world_id: self.world_id,
            epoch: self.epoch,
            operation_sequence: pending.operation_sequence,
            idempotency_key: pending.idempotency_key,
            session_generation: pending.session_generation,
            player_uuid: pending.player_uuid,
            position: pending.position,
            direction: pending.direction,
            start_packet_sequence: pending.start_packet_sequence,
            phase,
            packet_sequence,
            result: self.result,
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
    use super::{M3PlayerActionResult, M3PlayerActionTracker, MAX_PLAYER_ACTION_AGE};
    use std::time::{Duration, Instant};
    use uuid::Uuid;
    use valence::protocol::{
        packets::play::{player_action_c2s::PlayerAction, PlayerActionC2s},
        BlockPos, Direction, VarInt,
    };

    fn tracker(result: M3PlayerActionResult) -> M3PlayerActionTracker {
        M3PlayerActionTracker::new(
            Uuid::parse_str("a3dc97a6-00bb-49b6-a8b2-30c723400001").unwrap(),
            Uuid::parse_str("a3dc97a6-00bb-49b6-a8b2-30c723400002").unwrap(),
            result,
        )
        .unwrap()
    }

    fn packet(action: PlayerAction, position: BlockPos, sequence: i32) -> PlayerActionC2s {
        PlayerActionC2s {
            action,
            position,
            direction: Direction::Up,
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
            .contains("|minecraft:glass|minecraft:air|2000"));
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
            .contains("|minecraft:glass|minecraft:gold_block|2000"));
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
}
