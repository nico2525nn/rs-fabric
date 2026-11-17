use std::collections::HashSet;

pub const M3_WORLD_OWNER_PROTOCOL_VERSION: &str = "1";
pub const MAX_M3_LOADED_WORLDS: usize = 256;
pub const MAX_M3_DIMENSION_ID_BYTES: usize = 256;
pub const MAX_M3_WORLD_SNAPSHOT_BYTES: usize = 64 * 1024;

/// Stable bit order shared with `M3WorldTickDomainTrace.Domain` in the Fabric frontend.
pub const M3_WORLD_TICK_DOMAIN_IDS: [&str; 11] = [
    "world_border",
    "weather",
    "time",
    "block_ticks",
    "fluid_ticks",
    "raids",
    "chunk_management",
    "block_events",
    "entities",
    "block_entities",
    "entity_management",
];

pub const M3_WORLD_TICK_DOMAIN_MASK: u32 = (1u32 << M3_WORLD_TICK_DOMAIN_IDS.len()) - 1;
pub const M3_WORLD_TIME_DOMAIN_MASK: u32 = 1 << 2;

/// Ordered, validated dimension identifiers captured by Java immediately before tick admission.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3LoadedWorldSet {
    dimensions: Vec<String>,
}

impl M3LoadedWorldSet {
    pub fn decode_snapshot(encoded: &str) -> Result<Self, String> {
        if encoded.len() > MAX_M3_WORLD_SNAPSHOT_BYTES || !encoded.is_ascii() {
            return Err("loaded-world snapshot is non-ASCII or exceeds its byte bound".into());
        }
        if encoded.bytes().filter(|byte| *byte == b'|').count() > MAX_M3_LOADED_WORLDS + 2 {
            return Err("loaded-world snapshot exceeds its field-count bound".into());
        }
        let fields: Vec<_> = encoded.split('|').collect();
        if fields.len() < 4 || fields[0] != "RSFW" || fields[1] != M3_WORLD_OWNER_PROTOCOL_VERSION {
            return Err("loaded-world snapshot has an unsupported header".into());
        }
        let count = parse_canonical_usize(fields[2], "loaded-world count")?;
        if count == 0 || count > MAX_M3_LOADED_WORLDS || fields.len() != count + 3 {
            return Err("loaded-world snapshot has an invalid dimension count".into());
        }

        let mut dimensions = Vec::with_capacity(count);
        let mut unique = HashSet::with_capacity(count);
        for dimension in fields.into_iter().skip(3) {
            validate_dimension_id(dimension)?;
            if !unique.insert(dimension) {
                return Err("loaded-world snapshot contains a duplicate dimension".into());
            }
            dimensions.push(dimension.to_owned());
        }

        Ok(Self { dimensions })
    }

    pub fn dimensions(&self) -> &[String] {
        &self.dimensions
    }
}

/// One dimension's single-writer assignment for each pinned ServerWorld tick domain.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3WorldDomainOwners {
    dimension_id: String,
    rust_owned_mask: u32,
    java_owned_mask: u32,
}

impl M3WorldDomainOwners {
    pub fn dimension_id(&self) -> &str {
        &self.dimension_id
    }

    pub fn rust_owned_mask(&self) -> u32 {
        self.rust_owned_mask
    }

    pub fn java_owned_mask(&self) -> u32 {
        self.java_owned_mask
    }
}

/// Per-tick owner assignments derived from the exact Java loaded-world snapshot.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct M3WorldOwnerMap {
    assignments: Vec<M3WorldDomainOwners>,
}

impl M3WorldOwnerMap {
    /// Profiles without an explicitly admitted Rust domain keep every observed domain Java-owned.
    pub fn java_owned_worlds(worlds: &M3LoadedWorldSet) -> Self {
        Self {
            assignments: worlds
                .dimensions
                .iter()
                .map(|dimension_id| M3WorldDomainOwners {
                    dimension_id: dimension_id.clone(),
                    rust_owned_mask: 0,
                    java_owned_mask: M3_WORLD_TICK_DOMAIN_MASK,
                })
                .collect(),
        }
    }

    /// Assigns only the pinned Overworld time transition to Rust. All other domains and
    /// dimensions remain Java-owned. This narrow policy is used by the explicitly selected
    /// persistent M3 Hybrid entry and isolated M3 world-time fixtures; ordinary startup still
    /// constructs an all-Java map.
    pub fn rust_overworld_time(worlds: &M3LoadedWorldSet) -> Result<Self, String> {
        if !worlds
            .dimensions
            .iter()
            .any(|dimension_id| dimension_id == "minecraft:overworld")
        {
            return Err("Rust world-time ownership requires the exact Overworld dimension".into());
        }

        Ok(Self {
            assignments: worlds
                .dimensions
                .iter()
                .map(|dimension_id| {
                    let rust_owned_mask = if dimension_id == "minecraft:overworld" {
                        M3_WORLD_TIME_DOMAIN_MASK
                    } else {
                        0
                    };
                    M3WorldDomainOwners {
                        dimension_id: dimension_id.clone(),
                        rust_owned_mask,
                        java_owned_mask: M3_WORLD_TICK_DOMAIN_MASK ^ rust_owned_mask,
                    }
                })
                .collect(),
        })
    }

    pub fn validate(&self) -> Result<(), String> {
        if self.assignments.is_empty() || self.assignments.len() > MAX_M3_LOADED_WORLDS {
            return Err("world owner map has an invalid dimension count".into());
        }
        let mut unique = HashSet::with_capacity(self.assignments.len());
        for assignment in &self.assignments {
            validate_dimension_id(&assignment.dimension_id)?;
            if !unique.insert(assignment.dimension_id.as_str()) {
                return Err("world owner map contains a duplicate dimension".into());
            }
            if assignment.rust_owned_mask & assignment.java_owned_mask != 0
                || assignment.rust_owned_mask | assignment.java_owned_mask
                    != M3_WORLD_TICK_DOMAIN_MASK
            {
                return Err(
                    "world owner map must assign every known domain to exactly one owner".into(),
                );
            }
        }
        Ok(())
    }

    pub fn assignments(&self) -> &[M3WorldDomainOwners] {
        &self.assignments
    }
}

fn parse_canonical_usize(value: &str, field: &str) -> Result<usize, String> {
    let parsed = value
        .parse::<usize>()
        .map_err(|error| format!("{field} is invalid: {error}"))?;
    if parsed.to_string() != value {
        return Err(format!("{field} is not canonical decimal"));
    }
    Ok(parsed)
}

fn validate_dimension_id(value: &str) -> Result<(), String> {
    if value.len() > MAX_M3_DIMENSION_ID_BYTES || !valid_resource_id(value) {
        return Err("loaded-world snapshot contains a non-canonical dimension identifier".into());
    }
    Ok(())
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
    use super::{
        M3LoadedWorldSet, M3WorldOwnerMap, M3_WORLD_TICK_DOMAIN_IDS, M3_WORLD_TICK_DOMAIN_MASK,
        M3_WORLD_TIME_DOMAIN_MASK, MAX_M3_LOADED_WORLDS,
    };

    #[test]
    fn loaded_world_snapshot_preserves_the_exact_bounded_dimension_order() {
        let worlds = M3LoadedWorldSet::decode_snapshot(
            "RSFW|1|3|minecraft:overworld|modded:moon|minecraft:the_end",
        )
        .unwrap();
        assert_eq!(
            worlds.dimensions(),
            ["minecraft:overworld", "modded:moon", "minecraft:the_end"]
        );
        let owners = M3WorldOwnerMap::java_owned_worlds(&worlds);
        owners.validate().unwrap();
        assert_eq!(owners.assignments().len(), 3);
        assert!(owners.assignments().iter().all(|assignment| {
            assignment.rust_owned_mask() == 0
                && assignment.java_owned_mask() == M3_WORLD_TICK_DOMAIN_MASK
        }));
    }

    #[test]
    fn rust_overworld_time_assigns_exactly_one_domain_to_one_exact_dimension() {
        let worlds = M3LoadedWorldSet::decode_snapshot(
            "RSFW|1|3|minecraft:overworld|minecraft:the_nether|minecraft:the_end",
        )
        .unwrap();
        let owners = M3WorldOwnerMap::rust_overworld_time(&worlds).unwrap();
        owners.validate().unwrap();

        let assignments = owners.assignments();
        assert_eq!(assignments[0].rust_owned_mask(), M3_WORLD_TIME_DOMAIN_MASK);
        assert_eq!(
            assignments[0].java_owned_mask(),
            M3_WORLD_TICK_DOMAIN_MASK ^ M3_WORLD_TIME_DOMAIN_MASK
        );
        assert!(assignments[1..].iter().all(|assignment| {
            assignment.rust_owned_mask() == 0
                && assignment.java_owned_mask() == M3_WORLD_TICK_DOMAIN_MASK
        }));
    }

    #[test]
    fn rust_overworld_time_rejects_world_sets_without_the_exact_overworld() {
        let worlds =
            M3LoadedWorldSet::decode_snapshot("RSFW|1|2|modded:moon|minecraft:the_nether").unwrap();

        let error = M3WorldOwnerMap::rust_overworld_time(&worlds).unwrap_err();

        assert!(error.contains("exact Overworld"));
    }

    #[test]
    fn loaded_world_snapshot_rejects_noncanonical_counts_ids_duplicates_and_unbounded_sets() {
        for encoded in [
            "",
            "RSFW|2|1|minecraft:overworld",
            "RSFW|1|0",
            "RSFW|1|01|minecraft:overworld",
            "RSFW|1|2|minecraft:overworld",
            "RSFW|1|2|minecraft:overworld|minecraft:overworld",
            "RSFW|1|1|Minecraft:overworld",
            "RSFW|1|1|minecraft:",
            "RSFW|1|1|minecraft:overworld|extra",
        ] {
            assert!(
                M3LoadedWorldSet::decode_snapshot(encoded).is_err(),
                "{encoded:?}"
            );
        }

        let too_many_dimensions: Vec<_> = (0..=MAX_M3_LOADED_WORLDS)
            .map(|index| format!("modded:dimension_{index}"))
            .collect();
        let too_many = format!(
            "RSFW|1|{}|{}",
            too_many_dimensions.len(),
            too_many_dimensions.join("|")
        );
        assert!(M3LoadedWorldSet::decode_snapshot(&too_many).is_err());
        assert_eq!(
            M3_WORLD_TICK_DOMAIN_IDS,
            [
                "world_border",
                "weather",
                "time",
                "block_ticks",
                "fluid_ticks",
                "raids",
                "chunk_management",
                "block_events",
                "entities",
                "block_entities",
                "entity_management",
            ]
        );
        assert_eq!(M3_WORLD_TICK_DOMAIN_MASK, 2047);
    }
}
