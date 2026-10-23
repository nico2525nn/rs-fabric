//! Bounded transactions for the pinned Minecraft 1.20.1 world-time domain.
//!
//! Rust computes the two vanilla counter transitions. The Java adapter applies those
//! values to the one live `ServerWorld` / `LevelProperties` instance and keeps the
//! vanilla scheduled-event callback between the two transitions.

use uuid::Uuid;

const MAX_DIMENSION_ID_BYTES: usize = 256;
const MAX_ENCODED_BYTES: usize = 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3WorldTimePhase {
    GameTime,
    DayTime,
    Skipped,
}

impl M3WorldTimePhase {
    fn as_str(self) -> &'static str {
        match self {
            Self::GameTime => "game",
            Self::DayTime => "day",
            Self::Skipped => "skip",
        }
    }

    pub(crate) fn parse(value: &str) -> Result<Self, String> {
        match value {
            "game" => Ok(Self::GameTime),
            "day" => Ok(Self::DayTime),
            "skip" => Ok(Self::Skipped),
            _ => Err("M3 world-time transaction has an unknown phase".into()),
        }
    }
}

/// One identity-bound time value transition, not a second copy of Minecraft world state.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3WorldTimeTransaction {
    world_id: Uuid,
    epoch: Uuid,
    idempotency_key: Uuid,
    sequence: u64,
    dimension: String,
    phase: M3WorldTimePhase,
    before: i64,
    after: i64,
}

impl M3WorldTimeTransaction {
    pub fn new(
        world_id: Uuid,
        epoch: Uuid,
        idempotency_key: Uuid,
        sequence: u64,
        dimension: String,
        phase: M3WorldTimePhase,
        before: i64,
        after: i64,
    ) -> Result<Self, String> {
        if world_id.is_nil() || epoch.is_nil() || idempotency_key.is_nil() || sequence == 0 {
            return Err("M3 world-time transaction has an invalid authority identity".into());
        }
        if !valid_resource_id(&dimension) || dimension.len() > MAX_DIMENSION_ID_BYTES {
            return Err("M3 world-time transaction has an invalid dimension identifier".into());
        }
        let transition_is_valid = match phase {
            M3WorldTimePhase::GameTime => after == before.wrapping_add(1),
            M3WorldTimePhase::DayTime => after == before || after == before.wrapping_add(1),
            M3WorldTimePhase::Skipped => after == before,
        };
        if !transition_is_valid {
            return Err("M3 world-time transaction does not match its transition rule".into());
        }
        Ok(Self {
            world_id,
            epoch,
            idempotency_key,
            sequence,
            dimension,
            phase,
            before,
            after,
        })
    }

    /// Computes the same signed-long wraparound used by the pinned JVM bytecode.
    pub fn advance_game_time(current: i64) -> i64 {
        current.wrapping_add(1)
    }

    /// Advances time of day only when `doDaylightCycle` is enabled.
    pub fn advance_day_time(current: i64, do_daylight_cycle: bool) -> i64 {
        if do_daylight_cycle {
            current.wrapping_add(1)
        } else {
            current
        }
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

    pub fn dimension(&self) -> &str {
        &self.dimension
    }

    pub fn phase(&self) -> M3WorldTimePhase {
        self.phase
    }

    pub fn before(&self) -> i64 {
        self.before
    }

    pub fn after(&self) -> i64 {
        self.after
    }

    /// Produces the bounded canonical JNI response consumed by Java before any write.
    pub fn encode(&self) -> String {
        format!(
            "RSFWT|1|{}|{}|{}|{}|{}|{}|{}|{}",
            self.world_id,
            self.epoch,
            self.idempotency_key,
            self.sequence,
            self.dimension,
            self.phase.as_str(),
            self.before,
            self.after,
        )
    }

    pub fn decode(encoded: &str) -> Result<Self, String> {
        if encoded.len() > MAX_ENCODED_BYTES || !encoded.is_ascii() {
            return Err("M3 world-time transaction exceeds its bound or is non-ASCII".into());
        }
        let fields: Vec<_> = encoded.split('|').collect();
        if fields.len() != 10 || fields[0] != "RSFWT" || fields[1] != "1" {
            return Err(
                "M3 world-time transaction has an unsupported header or field count".into(),
            );
        }
        let parse_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
            let parsed = Uuid::parse_str(value).map_err(|error| {
                format!("M3 world-time transaction {field} is invalid: {error}")
            })?;
            if parsed.is_nil() || parsed.to_string() != value {
                return Err(format!(
                    "M3 world-time transaction {field} is not canonical"
                ));
            }
            Ok(parsed)
        };
        let parse_u64 = |value: &str, field: &str| -> Result<u64, String> {
            let parsed = value.parse::<u64>().map_err(|error| {
                format!("M3 world-time transaction {field} is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != value {
                return Err(format!(
                    "M3 world-time transaction {field} is not canonical"
                ));
            }
            Ok(parsed)
        };
        let parse_i64 = |value: &str, field: &str| -> Result<i64, String> {
            let parsed = value.parse::<i64>().map_err(|error| {
                format!("M3 world-time transaction {field} is invalid: {error}")
            })?;
            if parsed.to_string() != value {
                return Err(format!(
                    "M3 world-time transaction {field} is not canonical"
                ));
            }
            Ok(parsed)
        };
        let transaction = Self::new(
            parse_uuid(fields[2], "world ID")?,
            parse_uuid(fields[3], "epoch")?,
            parse_uuid(fields[4], "idempotency key")?,
            parse_u64(fields[5], "sequence")?,
            fields[6].to_owned(),
            M3WorldTimePhase::parse(fields[7])?,
            parse_i64(fields[8], "before value")?,
            parse_i64(fields[9], "after value")?,
        )?;
        if transaction.encode() != encoded {
            return Err("M3 world-time transaction is not canonically encoded".into());
        }
        Ok(transaction)
    }
}

fn valid_resource_id(value: &str) -> bool {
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

    use super::{M3WorldTimePhase, M3WorldTimeTransaction};

    #[test]
    fn preserves_the_exact_java_world_time_identity_and_signed_values() {
        let transaction = M3WorldTimeTransaction::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            4,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            -2,
            -1,
        )
        .unwrap();
        assert_eq!(
            M3WorldTimeTransaction::decode(&transaction.encode()).unwrap(),
            transaction
        );
        assert_eq!(transaction.phase(), M3WorldTimePhase::GameTime);
        assert_eq!(transaction.before(), -2);
        assert_eq!(transaction.after(), -1);
    }

    #[test]
    fn matches_java_signed_long_wraparound_and_daylight_rule() {
        assert_eq!(
            M3WorldTimeTransaction::advance_game_time(i64::MAX),
            i64::MIN
        );
        assert_eq!(
            M3WorldTimeTransaction::advance_day_time(i64::MAX, true),
            i64::MIN
        );
        assert_eq!(M3WorldTimeTransaction::advance_day_time(6000, false), 6000);
    }

    #[test]
    fn rejects_noncanonical_or_impossible_world_time_transactions() {
        let valid = M3WorldTimeTransaction::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            4,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            6000,
            6000,
        )
        .unwrap()
        .encode();
        for encoded in [
            valid.replace("|6000|6000", "|06000|6000"),
            valid.replace("|day|", "|unknown|"),
            valid.replace("|6000|6000", "|6000|6002"),
            valid.replacen("RSFWT|1|", "RSFWT|01|", 1),
            valid.replace("minecraft:overworld", "Minecraft:overworld"),
            format!("{valid}|extra"),
        ] {
            assert!(
                M3WorldTimeTransaction::decode(&encoded).is_err(),
                "{encoded}"
            );
        }
    }
}
