use sha2::{Digest, Sha256};
use uuid::Uuid;

const MAX_REGISTRY_KEY_BYTES: usize = 256;
const MAX_BLOCK_STATE_ID: i32 = 1_048_575;
const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;
const MAX_PERSISTED_RECEIPT_BYTES: usize = 4096;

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

    /// Encodes the bounded applied-world snapshot stored by the Java persistence participant.
    /// The checksum covers every identity, revision, position, and before/after value.
    pub fn encode_persisted(&self) -> String {
        let payload = self.persisted_payload();
        format!("{payload}|{}", sha256_hex(payload.as_bytes()))
    }

    /// Decodes a canonical, checksummed persistence participant record.
    pub fn decode_persisted(encoded: &str) -> Result<Self, String> {
        if encoded.len() > MAX_PERSISTED_RECEIPT_BYTES || !encoded.is_ascii() {
            return Err("M3 persisted world receipt is oversized or non-ASCII".into());
        }
        let fields: Vec<_> = encoded.split('|').collect();
        if fields.len() != 16 || fields[0] != "RSFCP" || fields[1] != "1" {
            return Err(
                "M3 persisted world receipt has an unsupported header or field count".into(),
            );
        }
        let parse_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
            let parsed = Uuid::parse_str(value).map_err(|error| {
                format!("M3 persisted world receipt {field} is invalid: {error}")
            })?;
            if parsed.is_nil() || parsed.to_string() != value {
                return Err(format!(
                    "M3 persisted world receipt {field} is not canonical"
                ));
            }
            Ok(parsed)
        };
        let parse_u64 = |value: &str, field: &str| -> Result<u64, String> {
            let parsed = value.parse::<u64>().map_err(|error| {
                format!("M3 persisted world receipt {field} is invalid: {error}")
            })?;
            if parsed == 0 || parsed.to_string() != value {
                return Err(format!(
                    "M3 persisted world receipt {field} is not a positive canonical integer"
                ));
            }
            Ok(parsed)
        };
        let parse_i32 = |value: &str, field: &str| -> Result<i32, String> {
            let parsed = value.parse::<i32>().map_err(|error| {
                format!("M3 persisted world receipt {field} is invalid: {error}")
            })?;
            if parsed.to_string() != value {
                return Err(format!(
                    "M3 persisted world receipt {field} is not canonical"
                ));
            }
            Ok(parsed)
        };
        let receipt = Self::new(
            parse_uuid(fields[2], "world ID")?,
            parse_uuid(fields[3], "epoch")?,
            parse_uuid(fields[4], "idempotency key")?,
            parse_u64(fields[5], "sequence")?,
            parse_u64(fields[6], "revision")?,
            fields[7].to_owned(),
            parse_i32(fields[8], "x")?,
            parse_i32(fields[9], "y")?,
            parse_i32(fields[10], "z")?,
            fields[11].to_owned(),
            parse_i32(fields[12], "before state ID")?,
            fields[13].to_owned(),
            parse_i32(fields[14], "after state ID")?,
        )?;
        if receipt.encode_persisted() != encoded {
            return Err(
                "M3 persisted world receipt checksum or canonical encoding does not match".into(),
            );
        }
        Ok(receipt)
    }

    fn persisted_payload(&self) -> String {
        format!(
            "RSFCP|1|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
            self.world_id,
            self.epoch,
            self.idempotency_key,
            self.sequence,
            self.revision,
            self.dimension,
            self.x,
            self.y,
            self.z,
            self.before_block_id,
            self.before_block_state_id,
            self.after_block_id,
            self.after_block_state_id,
        )
    }
}

fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut encoded = String::with_capacity(digest.len() * 2);
    for byte in digest {
        use std::fmt::Write as _;
        write!(encoded, "{byte:02x}").expect("writing to String cannot fail");
    }
    encoded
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

    use super::{M3WorldCommitReceipt, MAX_PERSISTED_RECEIPT_BYTES};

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

    #[test]
    fn persisted_receipt_round_trips_and_rejects_tampering() {
        let receipt = M3WorldCommitReceipt::new(
            Uuid::from_u128(1),
            Uuid::from_u128(2),
            Uuid::from_u128(3),
            4,
            19,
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
        let encoded = receipt.encode_persisted();

        assert_eq!(
            M3WorldCommitReceipt::decode_persisted(&encoded),
            Ok(receipt)
        );
        assert_eq!(
            encoded,
            "RSFCP|1|00000000-0000-0000-0000-000000000001|00000000-0000-0000-0000-000000000002|00000000-0000-0000-0000-000000000003|4|19|minecraft:overworld|-16|72|32|minecraft:glass|519|minecraft:gold_block|2091|c94cb815cf2053354e736099d2213bfea659ddce6610a0e931a789dc2a813075"
        );
        assert!(
            M3WorldCommitReceipt::decode_persisted(&encoded.replace("|19|", "|20|"))
                .unwrap_err()
                .contains("checksum")
        );
        assert!(M3WorldCommitReceipt::decode_persisted(
            &encoded.replace("|minecraft:overworld|", "|bad|")
        )
        .is_err());
        assert!(M3WorldCommitReceipt::decode_persisted(
            &("x".repeat(MAX_PERSISTED_RECEIPT_BYTES + 1))
        )
        .is_err());
    }
}

#[cfg(test)]
mod bridge_contract_tests;
