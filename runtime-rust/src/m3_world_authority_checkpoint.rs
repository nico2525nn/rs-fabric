use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::m3_world_mutation::M3WorldBlockState;

pub(crate) const MAX_TRACKED_M3_WORLD_CELLS: usize = 512;
// Leave room in the Java participant's 64 KiB file limit for three bounded receipts and NBT
// framing. The actual player-action cells use short vanilla identifiers, but the persisted
// format enforces this limit independently of their current shapes.
pub(crate) const MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES: usize = 44 * 1024;

const MAX_HORIZONTAL_COORDINATE: i32 = 29_999_984;
const MAX_RESOURCE_KEY_BYTES: usize = 256;
const MAX_BLOCK_STATE_ID: i32 = 1_048_575;

#[derive(Clone, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub(crate) struct M3WorldCellKey {
    world_id: Uuid,
    dimension: String,
    position: (i32, i32, i32),
}

impl M3WorldCellKey {
    pub(crate) fn new(
        world_id: Uuid,
        dimension: impl Into<String>,
        position: (i32, i32, i32),
    ) -> Self {
        Self {
            world_id,
            dimension: dimension.into(),
            position,
        }
    }

    pub(crate) fn from_state(state: &M3WorldBlockState) -> Self {
        Self::new(state.world_id, state.dimension.clone(), state.position)
    }
}

/// Bounded, canonical checkpoint of Rust-owned block states after the matching world revision
/// has passed the Java participant and region-file durability boundary.
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct M3WorldAuthorityCheckpoint {
    world_id: Uuid,
    world_revision: u64,
    complete: bool,
    cells: Vec<M3WorldBlockState>,
}

impl M3WorldAuthorityCheckpoint {
    pub(crate) fn new(
        world_id: Uuid,
        world_revision: u64,
        complete: bool,
        mut cells: Vec<M3WorldBlockState>,
    ) -> Result<Self, String> {
        if world_id.is_nil() || world_revision > i64::MAX as u64 {
            return Err(
                "M3 world authority checkpoint has an invalid world identity or revision".into(),
            );
        }
        if cells.len() > MAX_TRACKED_M3_WORLD_CELLS {
            return Err("M3 world authority checkpoint exceeds its tracked-cell bound".into());
        }
        for cell in &cells {
            validate_cell(world_id, world_revision, cell)?;
        }
        cells.sort_by_key(M3WorldCellKey::from_state);
        if cells.windows(2).any(|pair| {
            M3WorldCellKey::from_state(&pair[0]) == M3WorldCellKey::from_state(&pair[1])
        }) {
            return Err("M3 world authority checkpoint contains a duplicate cell".into());
        }
        let checkpoint = Self {
            world_id,
            world_revision,
            complete,
            cells,
        };
        if checkpoint.encode_persisted().len() > MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES {
            return Err("M3 world authority checkpoint exceeds its serialized byte bound".into());
        }
        Ok(checkpoint)
    }

    pub(crate) fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub(crate) fn world_revision(&self) -> u64 {
        self.world_revision
    }

    pub(crate) fn is_complete(&self) -> bool {
        self.complete
    }

    pub(crate) fn cells(&self) -> &[M3WorldBlockState] {
        &self.cells
    }

    pub(crate) fn encode_persisted(&self) -> String {
        let payload = self.persisted_payload();
        format!("{payload}|{}", sha256_hex(payload.as_bytes()))
    }

    pub(crate) fn decode_persisted(encoded: &str) -> Result<Self, String> {
        if encoded.len() > MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES || !encoded.is_ascii() {
            return Err("M3 persisted world authority checkpoint is oversized or non-ASCII".into());
        }
        let fields: Vec<_> = encoded.split('|').collect();
        if fields.len() != 8 || fields[0] != "RSFWA" || fields[1] != "1" {
            return Err("M3 persisted world authority checkpoint has an unsupported header".into());
        }
        let world_id = parse_uuid(fields[2], "world ID")?;
        let world_revision = parse_u64(fields[3], "world revision")?;
        let complete = match fields[4] {
            "0" => false,
            "1" => true,
            _ => return Err("M3 world authority checkpoint completeness flag is invalid".into()),
        };
        let cell_count = parse_usize(fields[5], "cell count")?;
        if cell_count > MAX_TRACKED_M3_WORLD_CELLS {
            return Err("M3 world authority checkpoint exceeds its tracked-cell bound".into());
        }
        let cells = if fields[6].is_empty() {
            Vec::new()
        } else {
            fields[6]
                .split(';')
                .map(|cell| parse_cell(world_id, cell))
                .collect::<Result<Vec<_>, _>>()?
        };
        if cells.len() != cell_count {
            return Err(
                "M3 world authority checkpoint cell count does not match its entries".into(),
            );
        }
        let checkpoint = Self::new(world_id, world_revision, complete, cells)?;
        if checkpoint.encode_persisted() != encoded {
            return Err(
                "M3 world authority checkpoint checksum or canonical encoding does not match"
                    .into(),
            );
        }
        Ok(checkpoint)
    }

    fn persisted_payload(&self) -> String {
        let cells = self
            .cells
            .iter()
            .map(|cell| {
                format!(
                    "{},{},{},{},{},{},{}",
                    cell.dimension,
                    cell.position.0,
                    cell.position.1,
                    cell.position.2,
                    cell.block_id,
                    cell.block_state_id,
                    cell.revision
                )
            })
            .collect::<Vec<_>>()
            .join(";");
        format!(
            "RSFWA|1|{}|{}|{}|{}|{}",
            self.world_id,
            self.world_revision,
            u8::from(self.complete),
            self.cells.len(),
            cells
        )
    }
}

fn validate_cell(
    world_id: Uuid,
    world_revision: u64,
    cell: &M3WorldBlockState,
) -> Result<(), String> {
    let (x, y, z) = cell.position;
    if cell.world_id != world_id {
        return Err("M3 world authority cell belongs to a different world".into());
    }
    if !valid_resource_key(&cell.dimension) || cell.dimension.len() > MAX_RESOURCE_KEY_BYTES {
        return Err("M3 world authority cell has an invalid dimension identifier".into());
    }
    if !valid_resource_key(&cell.block_id) || cell.block_id.len() > MAX_RESOURCE_KEY_BYTES {
        return Err("M3 world authority cell has an invalid block identifier".into());
    }
    if !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&x)
        || !(-64..=319).contains(&y)
        || !(-MAX_HORIZONTAL_COORDINATE..=MAX_HORIZONTAL_COORDINATE).contains(&z)
    {
        return Err("M3 world authority cell position is outside Minecraft 1.20.1 bounds".into());
    }
    if !(0..=MAX_BLOCK_STATE_ID).contains(&cell.block_state_id) {
        return Err("M3 world authority cell state ID is outside its protocol bound".into());
    }
    if cell.revision > world_revision {
        return Err("M3 world authority cell revision is newer than its checkpoint".into());
    }
    Ok(())
}

fn parse_cell(world_id: Uuid, encoded: &str) -> Result<M3WorldBlockState, String> {
    let fields: Vec<_> = encoded.split(',').collect();
    if fields.len() != 7 {
        return Err("M3 persisted world authority cell has an unsupported field count".into());
    }
    Ok(M3WorldBlockState {
        world_id,
        dimension: fields[0].to_owned(),
        position: (
            parse_i32(fields[1], "cell x")?,
            parse_i32(fields[2], "cell y")?,
            parse_i32(fields[3], "cell z")?,
        ),
        block_id: fields[4].to_owned(),
        block_state_id: parse_i32(fields[5], "cell state ID")?,
        revision: parse_u64(fields[6], "cell revision")?,
    })
}

fn parse_uuid(value: &str, field: &str) -> Result<Uuid, String> {
    let parsed = Uuid::parse_str(value).map_err(|error| {
        format!("M3 persisted world authority checkpoint {field} is invalid: {error}")
    })?;
    if parsed.is_nil() || parsed.to_string() != value {
        return Err(format!(
            "M3 persisted world authority checkpoint {field} is not canonical"
        ));
    }
    Ok(parsed)
}

fn parse_u64(value: &str, field: &str) -> Result<u64, String> {
    let parsed = value.parse::<u64>().map_err(|error| {
        format!("M3 persisted world authority checkpoint {field} is invalid: {error}")
    })?;
    if parsed.to_string() != value {
        return Err(format!(
            "M3 persisted world authority checkpoint {field} is not canonical"
        ));
    }
    Ok(parsed)
}

fn parse_usize(value: &str, field: &str) -> Result<usize, String> {
    let parsed = value.parse::<usize>().map_err(|error| {
        format!("M3 persisted world authority checkpoint {field} is invalid: {error}")
    })?;
    if parsed.to_string() != value {
        return Err(format!(
            "M3 persisted world authority checkpoint {field} is not canonical"
        ));
    }
    Ok(parsed)
}

fn parse_i32(value: &str, field: &str) -> Result<i32, String> {
    let parsed = value.parse::<i32>().map_err(|error| {
        format!("M3 persisted world authority checkpoint {field} is invalid: {error}")
    })?;
    if parsed.to_string() != value {
        return Err(format!(
            "M3 persisted world authority checkpoint {field} is not canonical"
        ));
    }
    Ok(parsed)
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

fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut encoded = String::with_capacity(digest.len() * 2);
    for byte in digest {
        use std::fmt::Write as _;
        write!(encoded, "{byte:02x}").expect("writing to String cannot fail");
    }
    encoded
}

#[cfg(test)]
mod tests {
    use uuid::Uuid;

    use crate::m3_world_mutation::M3WorldBlockState;

    use super::{
        M3WorldAuthorityCheckpoint, MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES,
        MAX_TRACKED_M3_WORLD_CELLS,
    };

    fn cell(
        world_id: Uuid,
        dimension: &str,
        position: (i32, i32, i32),
        block_id: &str,
        block_state_id: i32,
        revision: u64,
    ) -> M3WorldBlockState {
        M3WorldBlockState {
            world_id,
            dimension: dimension.to_owned(),
            position,
            block_id: block_id.to_owned(),
            block_state_id,
            revision,
        }
    }

    #[test]
    fn checkpoint_round_trips_cells_in_canonical_order() {
        let world_id = Uuid::from_u128(1);
        let first = cell(
            world_id,
            "minecraft:overworld",
            (16, 70, -16),
            "minecraft:gold_block",
            2091,
            7,
        );
        let second = cell(
            world_id,
            "minecraft:overworld",
            (-16, 70, 16),
            "minecraft:air",
            0,
            6,
        );
        let checkpoint =
            M3WorldAuthorityCheckpoint::new(world_id, 7, true, vec![first, second.clone()])
                .unwrap();
        let encoded = checkpoint.encode_persisted();
        let decoded = M3WorldAuthorityCheckpoint::decode_persisted(&encoded).unwrap();

        assert_eq!(decoded, checkpoint);
        assert_eq!(decoded.cells().len(), 2);
        assert_eq!(decoded.cells()[0], second);
        assert!(decoded.is_complete());
    }

    #[test]
    fn checkpoint_keeps_same_coordinate_cells_distinct_by_dimension() {
        let world_id = Uuid::from_u128(1);
        let position = (7, 70, -11);
        let overworld = cell(
            world_id,
            "minecraft:overworld",
            position,
            "minecraft:air",
            0,
            2,
        );
        let nether = cell(
            world_id,
            "minecraft:the_nether",
            position,
            "minecraft:glass",
            519,
            1,
        );
        let checkpoint = M3WorldAuthorityCheckpoint::new(
            world_id,
            2,
            true,
            vec![overworld.clone(), nether.clone()],
        )
        .unwrap();

        let decoded =
            M3WorldAuthorityCheckpoint::decode_persisted(&checkpoint.encode_persisted()).unwrap();

        assert_eq!(decoded.cells().len(), 2);
        assert!(decoded.cells().contains(&overworld));
        assert!(decoded.cells().contains(&nether));
    }

    #[test]
    fn checkpoint_rejects_checksum_duplicate_identity_revision_and_capacity_errors() {
        let world_id = Uuid::from_u128(1);
        let first = cell(
            world_id,
            "minecraft:overworld",
            (1, 70, 2),
            "minecraft:gold_block",
            2091,
            2,
        );
        let encoded = M3WorldAuthorityCheckpoint::new(world_id, 2, true, vec![first.clone()])
            .unwrap()
            .encode_persisted();
        assert!(
            M3WorldAuthorityCheckpoint::decode_persisted(&encoded.replace("|2|", "|3|"))
                .unwrap_err()
                .contains("checksum")
        );
        assert!(M3WorldAuthorityCheckpoint::new(
            world_id,
            2,
            true,
            vec![first.clone(), first.clone()]
        )
        .unwrap_err()
        .contains("duplicate"));
        assert!(
            M3WorldAuthorityCheckpoint::new(Uuid::from_u128(2), 2, true, vec![first.clone()])
                .unwrap_err()
                .contains("different world")
        );
        assert!(
            M3WorldAuthorityCheckpoint::new(world_id, 1, true, vec![first])
                .unwrap_err()
                .contains("newer than its checkpoint")
        );

        let too_many = (0..=MAX_TRACKED_M3_WORLD_CELLS)
            .map(|x| {
                cell(
                    world_id,
                    "minecraft:overworld",
                    (x as i32, 70, 0),
                    "minecraft:glass",
                    519,
                    0,
                )
            })
            .collect();
        assert!(M3WorldAuthorityCheckpoint::new(world_id, 0, true, too_many)
            .unwrap_err()
            .contains("tracked-cell bound"));
    }

    #[test]
    fn checkpoint_rejects_oversized_and_noncanonical_encodings() {
        assert!(M3WorldAuthorityCheckpoint::decode_persisted(
            &"x".repeat(MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES + 1)
        )
        .is_err());
        assert!(
            M3WorldAuthorityCheckpoint::decode_persisted("RSFWA|1|not-a-uuid|0|1|0||bad").is_err()
        );
    }
}
