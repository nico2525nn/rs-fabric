use std::collections::{BTreeSet, HashMap, HashSet};

use crate::{
    object_handles::ObjectHandle,
    type_ownership::{parse_identifier, OwnershipDecision, TypeKey, TypeOwnershipRegistry},
};

const BLOCK_ENTITY_REGISTRY: &str = "minecraft:block_entity_type";
pub const JAVA_BLOCK_ENTITY_MASK: u32 = 1;
pub const CREATE_BLOCK_ENTITY_MASK: u32 = 1 << 1;
const ALL_CONTAMINATION_MASKS: u32 = JAVA_BLOCK_ENTITY_MASK | CREATE_BLOCK_ENTITY_MASK;

#[derive(Clone, Debug, Eq, Hash, Ord, PartialEq, PartialOrd)]
pub struct ChunkKey {
    dimension: String,
    x: i32,
    z: i32,
}

impl ChunkKey {
    pub fn from_block_position(
        dimension: &str,
        block_x: i32,
        block_z: i32,
    ) -> Result<Self, String> {
        let dimension = parse_identifier(dimension)
            .ok_or_else(|| format!("invalid Minecraft dimension identifier {dimension:?}"))?;
        Ok(Self {
            dimension,
            x: block_x.div_euclid(16),
            z: block_z.div_euclid(16),
        })
    }

    pub fn dimension(&self) -> &str {
        &self.dimension
    }

    pub fn x(&self) -> i32 {
        self.x
    }

    pub fn z(&self) -> i32 {
        self.z
    }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct ContaminationMask(u32);

impl ContaminationMask {
    pub fn contains(self, flag: u32) -> bool {
        self.0 & flag == flag
    }

    pub fn bits(self) -> u32 {
        self.0
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct JavaContaminatedObject {
    pub handle: ObjectHandle,
    pub type_key: TypeKey,
    pub mask: ContaminationMask,
    pub chunk: ChunkKey,
    pub block_x: i32,
    pub block_z: i32,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ChunkContamination {
    pub key: ChunkKey,
    pub mask: ContaminationMask,
    pub contributors: Vec<ObjectHandle>,
    pub types: Vec<TypeKey>,
}

#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct JavaContaminationSnapshot {
    pub objects: Vec<JavaContaminatedObject>,
    pub chunks: Vec<ChunkContamination>,
}

/// Indexes Java-owned BlockEntity handles by exact type and loaded-world chunk.
/// Type declarations outlive individual objects; object and spatial records do not.
#[derive(Default)]
pub struct JavaContaminationMap {
    types: TypeOwnershipRegistry,
    objects: HashMap<ObjectHandle, JavaContaminatedObject>,
    chunks: HashMap<ChunkKey, HashSet<ObjectHandle>>,
}

impl JavaContaminationMap {
    pub fn register_java_owned_type(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<(), String> {
        self.register_java_owned_type_with_mask(registry, id, runtime_class, JAVA_BLOCK_ENTITY_MASK)
    }

    pub fn register_java_owned_type_with_mask(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
        mask: u32,
    ) -> Result<(), String> {
        if mask & JAVA_BLOCK_ENTITY_MASK == 0 || mask & !ALL_CONTAMINATION_MASKS != 0 {
            return Err(format!("invalid Java contamination domain mask {mask:#x}"));
        }
        self.types
            .register_java_owned_with_mask(registry, id, runtime_class, mask)
    }

    pub fn classify_type(&self, registry: &str, id: &str) -> OwnershipDecision {
        self.types.classify(registry, id)
    }

    pub fn classify_type_key(&self, type_key: &TypeKey) -> OwnershipDecision {
        self.types.classify_key(type_key)
    }

    pub fn observe_java_instance(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<OwnershipDecision, String> {
        self.types
            .observe_java_instance(registry, id, runtime_class)
    }

    pub fn type_registration_count(&self) -> usize {
        self.types.registration_count()
    }

    pub fn observed_instance_count(&self, registry: &str, id: &str) -> u64 {
        self.types.observed_instance_count(registry, id)
    }

    pub fn record_java_object(
        &mut self,
        handle: ObjectHandle,
        registry: &str,
        type_id: &str,
        dimension: &str,
        block_x: i32,
        block_z: i32,
    ) -> Result<(), String> {
        if registry != BLOCK_ENTITY_REGISTRY {
            return Err(format!(
                "Java BlockEntity contamination used unexpected registry {registry:?}"
            ));
        }
        let type_key = TypeKey::parse(registry, type_id)?;
        if self.types.classify_key(&type_key) != OwnershipDecision::JavaOwned {
            return Err(format!(
                "Java object contamination requires an exact Java-owned type: {} in {}",
                type_key.id(),
                type_key.registry()
            ));
        }
        let mask = self
            .types
            .contamination_mask(registry, type_id)
            .ok_or_else(|| {
                "Java-owned BlockEntity type has no contamination domain mask".to_string()
            })?;
        if self.objects.contains_key(&handle) {
            return Err(format!(
                "Java object handle {} is already present in the contamination map",
                handle.raw()
            ));
        }
        let chunk = ChunkKey::from_block_position(dimension, block_x, block_z)?;
        let object = JavaContaminatedObject {
            handle,
            type_key,
            mask: ContaminationMask(mask),
            chunk: chunk.clone(),
            block_x,
            block_z,
        };
        self.objects.insert(handle, object);
        self.chunks.entry(chunk).or_default().insert(handle);
        Ok(())
    }

    /// Removes one exact handle after its Java world object has been removed.
    pub fn remove_java_object(
        &mut self,
        handle: ObjectHandle,
    ) -> Result<JavaContaminatedObject, String> {
        let object = self.objects.get(&handle).ok_or_else(|| {
            format!(
                "Java object handle {} is not present in the contamination map",
                handle.raw()
            )
        })?;
        let contributors = self.chunks.get(&object.chunk).ok_or_else(|| {
            format!(
                "contamination map has no chunk entry for Java object handle {}",
                handle.raw()
            )
        })?;
        if !contributors.contains(&handle) {
            return Err(format!(
                "contamination map chunk index is missing Java object handle {}",
                handle.raw()
            ));
        }

        let object = self
            .objects
            .remove(&handle)
            .expect("validated Java object remains in the map");
        let contributors = self
            .chunks
            .get_mut(&object.chunk)
            .expect("validated Java object chunk remains in the map");
        contributors.remove(&handle);
        if contributors.is_empty() {
            self.chunks.remove(&object.chunk);
        }
        Ok(object)
    }

    /// Clears live-world records at server shutdown but keeps exact type policy.
    pub fn clear_active_objects(&mut self) -> usize {
        let removed = self.objects.len();
        self.objects.clear();
        self.chunks.clear();
        removed
    }

    pub fn contains_handle(&self, handle: ObjectHandle) -> bool {
        self.objects.contains_key(&handle)
    }

    pub fn active_object_count(&self) -> usize {
        self.objects.len()
    }

    pub fn active_chunk_count(&self) -> usize {
        self.chunks.len()
    }

    pub fn snapshot(&self) -> Result<JavaContaminationSnapshot, String> {
        self.validate_invariants()?;
        let mut objects = self.objects.values().cloned().collect::<Vec<_>>();
        objects.sort_by_key(|object| object.handle.raw());

        let mut chunks = self
            .chunks
            .iter()
            .map(|(key, contributors)| {
                let mut handles = contributors.iter().copied().collect::<Vec<_>>();
                handles.sort_by_key(|handle| handle.raw());
                let mut mask = 0;
                let types = handles
                    .iter()
                    .filter_map(|handle| self.objects.get(handle))
                    .map(|object| {
                        mask |= object.mask.bits();
                        object.type_key.clone()
                    })
                    .collect::<BTreeSet<_>>()
                    .into_iter()
                    .collect::<Vec<_>>();
                ChunkContamination {
                    key: key.clone(),
                    mask: ContaminationMask(mask),
                    contributors: handles,
                    types,
                }
            })
            .collect::<Vec<_>>();
        chunks.sort_by(|left, right| left.key.cmp(&right.key));
        Ok(JavaContaminationSnapshot { objects, chunks })
    }

    fn validate_invariants(&self) -> Result<(), String> {
        let contributor_count = self.chunks.values().map(HashSet::len).sum::<usize>();
        if contributor_count != self.objects.len() {
            return Err(format!(
                "contamination index has {} objects and {contributor_count} chunk contributors",
                self.objects.len()
            ));
        }
        for (handle, object) in &self.objects {
            if !self
                .chunks
                .get(&object.chunk)
                .is_some_and(|contributors| contributors.contains(handle))
            {
                return Err(format!(
                    "Java object handle {} has no matching spatial contributor",
                    handle.raw()
                ));
            }
        }
        for (chunk, contributors) in &self.chunks {
            if contributors.is_empty()
                || contributors.iter().any(|handle| {
                    self.objects
                        .get(handle)
                        .map_or(true, |object| object.chunk != *chunk)
                })
            {
                return Err(format!(
                    "spatial contamination entry {chunk:?} has an invalid object contributor"
                ));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use crate::{
        contamination::{
            ChunkKey, JavaContaminationMap, CREATE_BLOCK_ENTITY_MASK, JAVA_BLOCK_ENTITY_MASK,
        },
        object_handles::StableHandleTable,
        type_ownership::OwnershipDecision,
    };

    const REGISTRY: &str = "minecraft:block_entity_type";
    const PROBE_TYPE: &str = "rsfabric:ownership_probe";
    const PROBE_CLASS: &str = "dev.rsfabric.phase5.Phase5ProbeBlockEntity";
    const OVERWORLD: &str = "minecraft:overworld";

    fn map_with_probe() -> JavaContaminationMap {
        let mut map = JavaContaminationMap::default();
        map.register_java_owned_type(REGISTRY, PROBE_TYPE, PROBE_CLASS)
            .unwrap();
        map
    }

    #[test]
    fn exact_type_policy_is_separate_from_live_object_and_chunk_contamination() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let first = handles.insert(()).unwrap();
        map.record_java_object(first, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();

        assert_eq!(
            map.classify_type(REGISTRY, PROBE_TYPE),
            OwnershipDecision::JavaOwned
        );
        assert_eq!(
            map.classify_type(REGISTRY, "minecraft:furnace"),
            OwnershipDecision::Unclassified
        );
        assert_eq!(map.active_object_count(), 1);
        assert_eq!(map.active_chunk_count(), 1);
        assert_eq!(
            map.snapshot().unwrap().chunks[0].mask.bits(),
            JAVA_BLOCK_ENTITY_MASK
        );

        map.remove_java_object(first).unwrap();
        assert_eq!(map.active_object_count(), 0);
        assert_eq!(map.active_chunk_count(), 0);
        assert_eq!(
            map.classify_type(REGISTRY, PROBE_TYPE),
            OwnershipDecision::JavaOwned,
            "type policy remains after its last live object is removed"
        );
    }

    #[test]
    fn chunk_stays_contaminated_until_its_last_object_contributor_is_removed() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let first = handles.insert(()).unwrap();
        let second = handles.insert(()).unwrap();
        map.record_java_object(first, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();
        map.record_java_object(second, REGISTRY, PROBE_TYPE, OVERWORLD, 1, 15)
            .unwrap();

        let same_chunk = map.snapshot().unwrap();
        assert_eq!(same_chunk.objects.len(), 2);
        assert_eq!(same_chunk.chunks.len(), 1);
        assert_eq!(same_chunk.chunks[0].contributors.len(), 2);

        map.remove_java_object(first).unwrap();
        let remaining = map.snapshot().unwrap();
        assert_eq!(remaining.objects, vec![map.objects[&second].clone()]);
        assert_eq!(remaining.chunks.len(), 1);
        assert_eq!(remaining.chunks[0].contributors, vec![second]);

        map.remove_java_object(second).unwrap();
        assert!(map.snapshot().unwrap().chunks.is_empty());
    }

    #[test]
    fn dimension_chunk_and_negative_block_coordinates_are_independent() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let negative = handles.insert(()).unwrap();
        let nether = handles.insert(()).unwrap();
        map.record_java_object(negative, REGISTRY, PROBE_TYPE, OVERWORLD, -1, -16)
            .unwrap();
        map.record_java_object(
            nether,
            REGISTRY,
            PROBE_TYPE,
            "minecraft:the_nether",
            -1,
            -16,
        )
        .unwrap();

        let snapshot = map.snapshot().unwrap();
        assert_eq!(snapshot.chunks.len(), 2);
        assert_eq!(
            snapshot.chunks[0].key,
            ChunkKey::from_block_position(OVERWORLD, -1, -16).unwrap()
        );
        assert_eq!(snapshot.chunks[0].key.x(), -1);
        assert_eq!(snapshot.chunks[0].key.z(), -1);
        assert_eq!(snapshot.chunks[1].key.dimension(), "minecraft:the_nether");
    }

    #[test]
    fn stale_generation_cannot_remove_the_new_objects_chunk_contribution() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let stale = handles.insert(()).unwrap();
        map.record_java_object(stale, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();
        handles.remove(stale).unwrap();
        map.remove_java_object(stale).unwrap();
        let current = handles.insert(()).unwrap();
        assert_eq!(
            stale.raw() & u32::MAX as u64,
            current.raw() & u32::MAX as u64
        );
        assert_ne!(stale, current);
        map.record_java_object(current, REGISTRY, PROBE_TYPE, OVERWORLD, 16, 0)
            .unwrap();

        assert!(map.remove_java_object(stale).is_err());
        let snapshot = map.snapshot().unwrap();
        assert_eq!(snapshot.objects.len(), 1);
        assert_eq!(snapshot.objects[0].handle, current);
        assert_eq!(snapshot.chunks[0].key.x(), 1);
    }

    #[test]
    fn duplicate_unknown_and_wrong_registry_records_leave_the_map_unchanged() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let handle = handles.insert(()).unwrap();
        map.record_java_object(handle, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();

        assert!(map
            .record_java_object(handle, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .is_err());
        assert!(map
            .record_java_object(
                handles.insert(()).unwrap(),
                REGISTRY,
                "minecraft:furnace",
                OVERWORLD,
                32,
                0
            )
            .is_err());
        assert!(map
            .record_java_object(
                handles.insert(()).unwrap(),
                "minecraft:block",
                PROBE_TYPE,
                OVERWORLD,
                32,
                0
            )
            .is_err());
        assert_eq!(map.active_object_count(), 1);
        assert_eq!(map.active_chunk_count(), 1);
    }

    #[test]
    fn shutdown_clears_spatial_objects_without_forgetting_type_policy() {
        let mut map = map_with_probe();
        let mut handles = StableHandleTable::default();
        let object = handles.insert(()).unwrap();
        map.record_java_object(object, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();

        assert_eq!(map.clear_active_objects(), 1);
        assert!(map.snapshot().unwrap().objects.is_empty());
        assert!(map.snapshot().unwrap().chunks.is_empty());
        assert_eq!(
            map.classify_type(REGISTRY, PROBE_TYPE),
            OwnershipDecision::JavaOwned
        );
    }

    #[test]
    fn type_policy_drives_domain_masks_and_chunk_masks_union_live_types() {
        let mut map = map_with_probe();
        let create_class = "com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity";
        map.register_java_owned_type_with_mask(
            REGISTRY,
            "create:motor",
            create_class,
            JAVA_BLOCK_ENTITY_MASK | CREATE_BLOCK_ENTITY_MASK,
        )
        .unwrap();
        let mut handles = StableHandleTable::default();
        let probe = handles.insert(()).unwrap();
        let motor_a = handles.insert(()).unwrap();
        let motor_b = handles.insert(()).unwrap();
        let probe_in_create_chunk = handles.insert(()).unwrap();
        map.record_java_object(probe, REGISTRY, PROBE_TYPE, OVERWORLD, 0, 0)
            .unwrap();
        map.record_java_object(motor_a, REGISTRY, "create:motor", OVERWORLD, 32, 0)
            .unwrap();
        map.record_java_object(motor_b, REGISTRY, "create:motor", OVERWORLD, 33, 0)
            .unwrap();
        map.record_java_object(
            probe_in_create_chunk,
            REGISTRY,
            PROBE_TYPE,
            OVERWORLD,
            34,
            0,
        )
        .unwrap();

        let snapshot = map.snapshot().unwrap();
        assert_eq!(snapshot.chunks.len(), 2);
        let create_chunk = snapshot
            .chunks
            .iter()
            .find(|chunk| chunk.key.x() == 2)
            .unwrap();
        assert_eq!(
            create_chunk.contributors,
            vec![motor_a, motor_b, probe_in_create_chunk]
        );
        assert!(create_chunk.mask.contains(JAVA_BLOCK_ENTITY_MASK));
        assert!(create_chunk.mask.contains(CREATE_BLOCK_ENTITY_MASK));
        assert_eq!(create_chunk.types.len(), 2);
        assert_eq!(create_chunk.types[0].id(), "create:motor");

        let vanilla_probe_chunk = snapshot
            .chunks
            .iter()
            .find(|chunk| chunk.key.x() == 0)
            .unwrap();
        assert_eq!(vanilla_probe_chunk.mask.bits(), JAVA_BLOCK_ENTITY_MASK);
        assert_eq!(vanilla_probe_chunk.types[0].id(), PROBE_TYPE);

        map.remove_java_object(motor_a).unwrap();
        map.remove_java_object(motor_b).unwrap();
        let after_last_create_type = map
            .snapshot()
            .unwrap()
            .chunks
            .into_iter()
            .find(|chunk| chunk.key.x() == 2)
            .unwrap();
        assert_eq!(
            after_last_create_type.contributors,
            vec![probe_in_create_chunk]
        );
        assert_eq!(after_last_create_type.mask.bits(), JAVA_BLOCK_ENTITY_MASK);
        assert_eq!(after_last_create_type.types[0].id(), PROBE_TYPE);
    }

    #[test]
    fn invalid_or_empty_domain_masks_are_rejected_without_declaring_type_policy() {
        let mut map = JavaContaminationMap::default();
        let runtime_class = "com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity";
        for mask in [0, 1 << 31] {
            assert!(map
                .register_java_owned_type_with_mask(REGISTRY, "create:motor", runtime_class, mask)
                .is_err());
        }
        assert_eq!(
            map.classify_type(REGISTRY, "create:motor"),
            OwnershipDecision::Unclassified
        );
    }
}
