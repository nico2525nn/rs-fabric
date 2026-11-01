use uuid::Uuid;

const MAX_RECEIPT_BYTES: usize = 2048;
const MAX_PLAYERDATA_BYTES: u64 = 16 * 1024 * 1024;
const CALLBACK_ID: &str = "rsfabric_m3_inventory_probe:player_block_break_after";
const DOMAIN_ID: &str = "player_inventory";
const ITEM_BEFORE: &str = "minecraft:air";
const ITEM_AFTER: &str = "minecraft:diamond";
const CALLBACK_VERSION: u32 = 1;
const PLACEMENT_CALLBACK_VERSION: u32 = 2;
const PLACEMENT_CALLBACK_ID: &str = "minecraft:vanilla_block_placement";
const PLACEMENT_ITEM_BEFORE: &str = "minecraft:stone";
const PLACEMENT_ITEM_AFTER: &str = "minecraft:air";

/// Bounded cross-language proof that one admitted callback playerdata file was forced and read back.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3PlayerDataReadbackReceipt {
    world_id: Uuid,
    epoch: Uuid,
    tick_sequence: u64,
    operation_sequence: u64,
    action_idempotency_key: Uuid,
    session_generation: u64,
    player_uuid: Uuid,
    callback_version: u32,
    callback_id: String,
    domain_id: String,
    slot: u8,
    before_item_id: String,
    before_count: u8,
    after_item_id: String,
    after_count: u8,
    file_bytes: u64,
    sha256: String,
}

impl M3PlayerDataReadbackReceipt {
    pub fn decode(encoded: &str) -> Result<Self, String> {
        if encoded.is_empty() || encoded.len() > MAX_RECEIPT_BYTES || !encoded.is_ascii() {
            return Err("M3 playerdata readback receipt is empty, oversized, or non-ASCII".into());
        }
        let fields: Vec<_> = encoded.split('|').collect();
        if fields.len() != 22 || fields[0] != "RSFPR" || fields[1] != "1" {
            return Err(
                "M3 playerdata readback receipt has an unsupported header or field count".into(),
            );
        }
        let parse_uuid = |value: &str, field: &str| -> Result<Uuid, String> {
            let parsed = Uuid::parse_str(value)
                .map_err(|error| format!("M3 playerdata receipt {field} is invalid: {error}"))?;
            if parsed.is_nil() || parsed.to_string() != value {
                return Err(format!("M3 playerdata receipt {field} is not canonical"));
            }
            Ok(parsed)
        };
        let parse_positive_u64 = |value: &str, field: &str| -> Result<u64, String> {
            let parsed = value
                .parse::<u64>()
                .map_err(|error| format!("M3 playerdata receipt {field} is invalid: {error}"))?;
            if parsed == 0 || parsed.to_string() != value {
                return Err(format!(
                    "M3 playerdata receipt {field} is not a canonical positive integer"
                ));
            }
            Ok(parsed)
        };
        let parse_u32 = |value: &str, field: &str| -> Result<u32, String> {
            let parsed = value
                .parse::<u32>()
                .map_err(|error| format!("M3 playerdata receipt {field} is invalid: {error}"))?;
            if parsed.to_string() != value {
                return Err(format!("M3 playerdata receipt {field} is not canonical"));
            }
            Ok(parsed)
        };
        let parse_u8 = |value: &str, field: &str| -> Result<u8, String> {
            let parsed = value
                .parse::<u8>()
                .map_err(|error| format!("M3 playerdata receipt {field} is invalid: {error}"))?;
            if parsed.to_string() != value {
                return Err(format!("M3 playerdata receipt {field} is not canonical"));
            }
            Ok(parsed)
        };
        if fields[19] != "true" || fields[20] != "true" || fields[21] != "true" {
            return Err("M3 playerdata readback receipt lacks file force, directory force, or exact readback".into());
        }
        let receipt = Self {
            world_id: parse_uuid(fields[2], "world ID")?,
            epoch: parse_uuid(fields[3], "epoch")?,
            tick_sequence: parse_positive_u64(fields[4], "tick sequence")?,
            operation_sequence: parse_positive_u64(fields[5], "operation sequence")?,
            action_idempotency_key: parse_uuid(fields[6], "action idempotency key")?,
            session_generation: parse_positive_u64(fields[7], "session generation")?,
            player_uuid: parse_uuid(fields[8], "player UUID")?,
            callback_version: parse_u32(fields[9], "callback version")?,
            callback_id: fields[10].to_owned(),
            domain_id: fields[11].to_owned(),
            slot: parse_u8(fields[12], "slot")?,
            before_item_id: fields[13].to_owned(),
            before_count: parse_u8(fields[14], "before count")?,
            after_item_id: fields[15].to_owned(),
            after_count: parse_u8(fields[16], "after count")?,
            file_bytes: parse_positive_u64(fields[17], "file byte length")?,
            sha256: fields[18].to_owned(),
        };
        receipt.validate()?;
        if receipt.encode() != encoded {
            return Err("M3 playerdata readback receipt is not canonical".into());
        }
        Ok(receipt)
    }

    fn validate(&self) -> Result<(), String> {
        if self.world_id.is_nil()
            || self.epoch.is_nil()
            || self.action_idempotency_key.is_nil()
            || self.player_uuid.is_nil()
            || self.tick_sequence == 0
            || self.operation_sequence == 0
            || self.session_generation == 0
        {
            return Err("M3 playerdata readback receipt contains a nil or zero identity".into());
        }
        let break_transition = self.callback_version == CALLBACK_VERSION
            && self.callback_id == CALLBACK_ID
            && self.before_item_id == ITEM_BEFORE
            && self.before_count == 0
            && self.after_item_id == ITEM_AFTER
            && self.after_count == 1;
        let placement_transition = self.callback_version == PLACEMENT_CALLBACK_VERSION
            && self.callback_id == PLACEMENT_CALLBACK_ID
            && self.before_item_id == PLACEMENT_ITEM_BEFORE
            && self.before_count == 1
            && self.after_item_id == PLACEMENT_ITEM_AFTER
            && self.after_count == 0;
        if (!break_transition && !placement_transition)
            || self.domain_id != DOMAIN_ID
            || self.slot != 0
        {
            return Err(
                "M3 playerdata readback receipt is outside the exact callback allowlist".into(),
            );
        }
        if self.file_bytes == 0 || self.file_bytes > MAX_PLAYERDATA_BYTES {
            return Err("M3 playerdata readback file length is outside its byte bound".into());
        }
        if self.sha256.len() != 64
            || !self
                .sha256
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
        {
            return Err(
                "M3 playerdata readback SHA-256 is not 64 lowercase hexadecimal bytes".into(),
            );
        }
        Ok(())
    }

    fn encode(&self) -> String {
        format!(
            "RSFPR|1|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|true|true|true",
            self.world_id,
            self.epoch,
            self.tick_sequence,
            self.operation_sequence,
            self.action_idempotency_key,
            self.session_generation,
            self.player_uuid,
            self.callback_version,
            self.callback_id,
            self.domain_id,
            self.slot,
            self.before_item_id,
            self.before_count,
            self.after_item_id,
            self.after_count,
            self.file_bytes,
            self.sha256,
        )
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn tick_sequence(&self) -> u64 {
        self.tick_sequence
    }

    pub fn operation_sequence(&self) -> u64 {
        self.operation_sequence
    }

    pub fn action_idempotency_key(&self) -> Uuid {
        self.action_idempotency_key
    }

    pub fn session_generation(&self) -> u64 {
        self.session_generation
    }

    pub fn player_uuid(&self) -> Uuid {
        self.player_uuid
    }

    pub fn callback_version(&self) -> u32 {
        self.callback_version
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

    pub fn before_item(&self) -> (&str, u8) {
        (&self.before_item_id, self.before_count)
    }

    pub fn after_item(&self) -> (&str, u8) {
        (&self.after_item_id, self.after_count)
    }

    pub fn file_bytes(&self) -> u64 {
        self.file_bytes
    }

    pub fn sha256(&self) -> &str {
        &self.sha256
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const WORLD_ID: &str = "9f39178f-7fc7-4d4a-a5d0-1f64e48c02ec";
    const EPOCH: &str = "d5c3ac78-3be1-4201-88a4-ff610f602e47";
    const ACTION_KEY: &str = "8d342761-a882-47e6-a0c2-16bd92a25211";
    const PLAYER_UUID: &str = "01adcfb0-97bb-49a2-8a42-03df9c4e6f11";

    fn receipt() -> String {
        format!(
            "RSFPR|1|{WORLD_ID}|{EPOCH}|17|4|{ACTION_KEY}|9|{PLAYER_UUID}|1|{CALLBACK_ID}|{DOMAIN_ID}|0|{ITEM_BEFORE}|0|{ITEM_AFTER}|1|874|{}|true|true|true",
            "a".repeat(64)
        )
    }

    #[test]
    fn accepts_one_canonical_forced_callback_playerdata_receipt() {
        let receipt = M3PlayerDataReadbackReceipt::decode(&receipt()).unwrap();
        assert_eq!(receipt.tick_sequence(), 17);
        assert_eq!(receipt.operation_sequence(), 4);
        assert_eq!(receipt.player_uuid().to_string(), PLAYER_UUID);
        assert_eq!(receipt.file_bytes(), 874);
    }

    #[test]
    fn accepts_only_the_exact_forced_single_stone_placement_playerdata_receipt() {
        let encoded = format!(
            "RSFPR|1|{WORLD_ID}|{EPOCH}|17|4|{ACTION_KEY}|9|{PLAYER_UUID}|{PLACEMENT_CALLBACK_VERSION}|{PLACEMENT_CALLBACK_ID}|{DOMAIN_ID}|0|{PLACEMENT_ITEM_BEFORE}|1|{PLACEMENT_ITEM_AFTER}|0|874|{}|true|true|true",
            "b".repeat(64)
        );
        let receipt = M3PlayerDataReadbackReceipt::decode(&encoded).unwrap();
        assert_eq!(receipt.callback_version(), PLACEMENT_CALLBACK_VERSION);
        assert_eq!(receipt.callback_id(), PLACEMENT_CALLBACK_ID);
        assert_eq!(receipt.before_item(), (PLACEMENT_ITEM_BEFORE, 1));
        assert_eq!(receipt.after_item(), (PLACEMENT_ITEM_AFTER, 0));
        for invalid in [
            encoded.replace("|minecraft:stone|1|", "|minecraft:stone|2|"),
            encoded.replace("|minecraft:air|0|874|", "|minecraft:diamond|1|874|"),
            encoded.replace(PLACEMENT_CALLBACK_ID, CALLBACK_ID),
            encoded.replace(
                "|2|minecraft:vanilla_block_placement|",
                "|1|minecraft:vanilla_block_placement|",
            ),
        ] {
            assert!(M3PlayerDataReadbackReceipt::decode(&invalid).is_err());
        }
    }

    #[test]
    fn rejects_unforced_wrong_callback_or_unbounded_playerdata_receipts() {
        for bad in [
            receipt().replace("|true|true|true", "|true|false|true"),
            receipt().replace(CALLBACK_ID, "rsfabric:unknown"),
            receipt().replace("|874|", "|16777217|"),
            receipt().replace(&"a".repeat(64), &"A".repeat(64)),
        ] {
            assert!(M3PlayerDataReadbackReceipt::decode(&bad).is_err());
        }
    }

    #[test]
    fn rejects_noncanonical_identity_and_trailing_fields() {
        assert!(M3PlayerDataReadbackReceipt::decode(&receipt().replace("|17|", "|017|")).is_err());
        assert!(M3PlayerDataReadbackReceipt::decode(&format!("{}|extra", receipt())).is_err());
        assert!(M3PlayerDataReadbackReceipt::decode(
            &receipt().replace(WORLD_ID, "00000000-0000-0000-0000-000000000000")
        )
        .is_err());
    }
}
