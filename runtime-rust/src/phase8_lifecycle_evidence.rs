use uuid::Uuid;

#[cfg(test)]
const MAX_EVIDENCE_BYTES: usize = 1024;
const MAGIC: &str = "RSF8L1";

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct WorkerSaveEvidence {
    pub world_id: Uuid,
    pub profile_sha256: String,
    pub rust_event_sequence: u64,
    pub mod_state: String,
    pub player_uuid: Uuid,
    pub diamond_count: i32,
}

#[derive(Clone, Debug, Eq, PartialEq)]
#[cfg(test)]
pub struct RestoredWorldEvidence {
    pub world_id: Uuid,
    pub profile_sha256: String,
    pub rust_event_sequence: u64,
    pub mod_state: String,
}

#[derive(Clone, Debug, Eq, PartialEq)]
#[cfg(test)]
pub struct RestoredPlayerEvidence {
    pub world_id: Uuid,
    pub profile_sha256: String,
    pub player_uuid: Uuid,
    pub diamond_count: i32,
}

#[derive(Clone, Debug, Eq, PartialEq)]
#[cfg(test)]
pub struct FullJavaLifecycleEvidence {
    pub world: RestoredWorldEvidence,
    pub player: RestoredPlayerEvidence,
}

pub fn encode_worker_save(evidence: &WorkerSaveEvidence) -> Result<Vec<u8>, String> {
    validate_profile_digest(&evidence.profile_sha256)?;
    validate_world_state(evidence.rust_event_sequence, &evidence.mod_state)?;
    validate_diamond_count(evidence.diamond_count)?;
    Ok(format!(
        "{MAGIC}\tS\t{}\t{}\t{}\t{}\t{}\t{}\n",
        evidence.world_id,
        evidence.profile_sha256,
        evidence.rust_event_sequence,
        evidence.mod_state,
        evidence.player_uuid,
        evidence.diamond_count
    )
    .into_bytes())
}

#[cfg(test)]
pub fn decode_worker_save(bytes: &[u8]) -> Result<WorkerSaveEvidence, String> {
    let fields = decode_single_record(bytes, "S", 8)?;
    let world_id = parse_uuid(fields[2], "worker world identity")?;
    let profile_sha256 = parse_profile_digest(fields[3])?;
    let rust_event_sequence = parse_positive_u64(fields[4], "worker save sequence")?;
    let mod_state = parse_marker(fields[5], "worker Mod state")?;
    let player_uuid = parse_uuid(fields[6], "worker player identity")?;
    let diamond_count = parse_diamond_count(fields[7])?;
    Ok(WorkerSaveEvidence {
        world_id,
        profile_sha256,
        rust_event_sequence,
        mod_state,
        player_uuid,
        diamond_count,
    })
}

#[cfg(test)]
pub fn encode_restored_world(evidence: &RestoredWorldEvidence) -> Result<Vec<u8>, String> {
    validate_profile_digest(&evidence.profile_sha256)?;
    validate_world_state(evidence.rust_event_sequence, &evidence.mod_state)?;
    Ok(format!(
        "{MAGIC}\tW\t{}\t{}\t{}\t{}\n",
        evidence.world_id,
        evidence.profile_sha256,
        evidence.rust_event_sequence,
        evidence.mod_state
    )
    .into_bytes())
}

#[cfg(test)]
pub fn encode_restored_player(evidence: &RestoredPlayerEvidence) -> Result<Vec<u8>, String> {
    validate_profile_digest(&evidence.profile_sha256)?;
    validate_diamond_count(evidence.diamond_count)?;
    Ok(format!(
        "{MAGIC}\tP\t{}\t{}\t{}\t{}\n",
        evidence.world_id, evidence.profile_sha256, evidence.player_uuid, evidence.diamond_count
    )
    .into_bytes())
}

#[cfg(test)]
pub fn decode_full_java(bytes: &[u8]) -> Result<FullJavaLifecycleEvidence, String> {
    if bytes.len() > MAX_EVIDENCE_BYTES || !bytes.ends_with(b"\n") {
        return Err("Phase 8 FullJava lifecycle evidence is missing or exceeds its bound".into());
    }
    let text = std::str::from_utf8(bytes)
        .map_err(|_| "Phase 8 FullJava lifecycle evidence is not UTF-8")?;
    if text.contains('\r') {
        return Err("Phase 8 FullJava lifecycle evidence contains a carriage return".into());
    }
    let mut records = text[..text.len() - 1].split('\n');
    let world_fields = parse_fields(records.next().unwrap_or_default(), "W", 6)?;
    let player_fields = parse_fields(records.next().unwrap_or_default(), "P", 6)?;
    if records.next().is_some() {
        return Err("Phase 8 FullJava lifecycle evidence has duplicate or trailing records".into());
    }

    let world = RestoredWorldEvidence {
        world_id: parse_uuid(world_fields[2], "restored world identity")?,
        profile_sha256: parse_profile_digest(world_fields[3])?,
        rust_event_sequence: parse_positive_u64(world_fields[4], "restored world sequence")?,
        mod_state: parse_marker(world_fields[5], "restored Mod state")?,
    };
    let player = RestoredPlayerEvidence {
        world_id: parse_uuid(player_fields[2], "restored player world identity")?,
        profile_sha256: parse_profile_digest(player_fields[3])?,
        player_uuid: parse_uuid(player_fields[4], "restored player identity")?,
        diamond_count: parse_diamond_count(player_fields[5])?,
    };
    if world.world_id != player.world_id || world.profile_sha256 != player.profile_sha256 {
        return Err("Phase 8 FullJava lifecycle evidence mixed world or profile identities".into());
    }
    Ok(FullJavaLifecycleEvidence { world, player })
}

#[cfg(test)]
fn decode_single_record<'a>(
    bytes: &'a [u8],
    record_type: &str,
    expected_fields: usize,
) -> Result<Vec<&'a str>, String> {
    if bytes.len() > MAX_EVIDENCE_BYTES || !bytes.ends_with(b"\n") {
        return Err("Phase 8 worker lifecycle evidence is missing or exceeds its bound".into());
    }
    let text =
        std::str::from_utf8(bytes).map_err(|_| "Phase 8 worker lifecycle evidence is not UTF-8")?;
    if text.contains('\r') || text[..text.len() - 1].contains('\n') {
        return Err("Phase 8 worker lifecycle evidence must contain exactly one record".into());
    }
    parse_fields(&text[..text.len() - 1], record_type, expected_fields)
}

#[cfg(test)]
fn parse_fields<'a>(
    line: &'a str,
    record_type: &str,
    expected_fields: usize,
) -> Result<Vec<&'a str>, String> {
    let fields = line.split('\t').collect::<Vec<_>>();
    if fields.len() != expected_fields || fields[0] != MAGIC || fields[1] != record_type {
        return Err(format!(
            "Phase 8 lifecycle evidence is not one exact {record_type} record"
        ));
    }
    Ok(fields)
}

#[cfg(test)]
fn parse_uuid(value: &str, description: &str) -> Result<Uuid, String> {
    let parsed = Uuid::parse_str(value)
        .map_err(|error| format!("Phase 8 {description} is not a UUID: {error}"))?;
    if parsed.is_nil() || parsed.to_string() != value {
        return Err(format!(
            "Phase 8 {description} is not a canonical non-nil UUID"
        ));
    }
    Ok(parsed)
}

fn validate_profile_digest(value: &str) -> Result<(), String> {
    if value.len() != 64
        || !value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    {
        return Err("Phase 8 lifecycle profile digest must be lowercase SHA-256 hex".into());
    }
    Ok(())
}

#[cfg(test)]
fn parse_profile_digest(value: &str) -> Result<String, String> {
    validate_profile_digest(value)?;
    Ok(value.to_owned())
}

fn validate_world_state(sequence: u64, marker: &str) -> Result<(), String> {
    if sequence == 0 {
        return Err("Phase 8 lifecycle world sequence must be positive".into());
    }
    if marker.is_empty()
        || marker.len() > 128
        || !marker
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b':')
    {
        return Err("Phase 8 lifecycle Mod state marker is invalid".into());
    }
    Ok(())
}

#[cfg(test)]
fn parse_positive_u64(value: &str, description: &str) -> Result<u64, String> {
    let parsed = value
        .parse::<u64>()
        .map_err(|_| format!("Phase 8 {description} is not an integer"))?;
    if parsed == 0 || parsed.to_string() != value {
        return Err(format!(
            "Phase 8 {description} is not a canonical positive integer"
        ));
    }
    Ok(parsed)
}

#[cfg(test)]
fn parse_marker(value: &str, description: &str) -> Result<String, String> {
    validate_world_state(1, value)
        .map_err(|_| format!("Phase 8 {description} marker is invalid"))?;
    Ok(value.to_owned())
}

fn validate_diamond_count(value: i32) -> Result<(), String> {
    if !(0..=4096).contains(&value) {
        return Err("Phase 8 lifecycle player inventory count is outside its bound".into());
    }
    Ok(())
}

#[cfg(test)]
fn parse_diamond_count(value: &str) -> Result<i32, String> {
    let parsed = value
        .parse::<i32>()
        .map_err(|_| "Phase 8 lifecycle player inventory count is not an integer")?;
    validate_diamond_count(parsed)?;
    if parsed.to_string() != value {
        return Err("Phase 8 lifecycle player inventory count is not canonical".into());
    }
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::{
        decode_full_java, decode_worker_save, encode_restored_player, encode_restored_world,
        encode_worker_save, RestoredPlayerEvidence, RestoredWorldEvidence, WorkerSaveEvidence,
    };
    use uuid::Uuid;

    const WORLD_ID: &str = "00000000-0000-4000-8000-000000000001";
    const PLAYER_ID: &str = "00000000-0000-4000-8000-000000000002";
    const PROFILE: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    #[test]
    fn lifecycle_save_and_restore_evidence_use_an_independent_typed_channel() {
        let saved = WorkerSaveEvidence {
            world_id: Uuid::parse_str(WORLD_ID).unwrap(),
            profile_sha256: PROFILE.into(),
            rust_event_sequence: 41,
            mod_state: "phase8-promotion:token-1".into(),
            player_uuid: Uuid::parse_str(PLAYER_ID).unwrap(),
            diamond_count: 3,
        };
        let saved_wire = encode_worker_save(&saved).unwrap();
        assert_eq!(decode_worker_save(&saved_wire).unwrap(), saved);

        let world_wire = encode_restored_world(&RestoredWorldEvidence {
            world_id: saved.world_id,
            profile_sha256: PROFILE.into(),
            rust_event_sequence: saved.rust_event_sequence,
            mod_state: saved.mod_state.clone(),
        })
        .unwrap();
        let player_wire = encode_restored_player(&RestoredPlayerEvidence {
            world_id: saved.world_id,
            profile_sha256: PROFILE.into(),
            player_uuid: saved.player_uuid,
            diamond_count: saved.diamond_count,
        })
        .unwrap();
        let mut full_java_wire = world_wire;
        full_java_wire.extend_from_slice(&player_wire);
        let restored = decode_full_java(&full_java_wire).unwrap();
        assert_eq!(
            restored.world.rust_event_sequence,
            saved.rust_event_sequence
        );
        assert_eq!(restored.world.mod_state, saved.mod_state);
        assert_eq!(restored.player.player_uuid, saved.player_uuid);
        assert_eq!(restored.player.diamond_count, saved.diamond_count);
    }

    #[test]
    fn lifecycle_reader_rejects_missing_duplicate_mixed_and_unbounded_records() {
        let world = format!("RSF8L1\tW\t{WORLD_ID}\t{PROFILE}\t41\tphase8-promotion:token-1\n");
        let player = format!("RSF8L1\tP\t{WORLD_ID}\t{PROFILE}\t{PLAYER_ID}\t3\n");
        assert!(decode_full_java(world.as_bytes()).is_err());
        assert!(decode_full_java(format!("{player}{world}").as_bytes()).is_err());
        assert!(decode_full_java(format!("{world}{player}{player}").as_bytes()).is_err());
        assert!(decode_full_java(
            format!(
                "{world}RSF8L1\tP\t{WORLD_ID}\t{}\t{PLAYER_ID}\t3\n",
                "f".repeat(64)
            )
            .as_bytes()
        )
        .is_err());
        assert!(decode_full_java(&vec![b'x'; 1025]).is_err());
        assert!(decode_worker_save(b"RSF8L1\tS\ttruncated\n").is_err());
    }
}
