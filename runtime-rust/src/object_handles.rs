use std::fmt;

const SLOT_MASK: u64 = u32::MAX as u64;
const MAX_GENERATION: u32 = i32::MAX as u32;

/// Opaque, positive handle whose value includes both a slot and its generation.
#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub struct ObjectHandle(u64);

impl ObjectHandle {
    pub fn from_raw(raw: u64) -> Result<Self, HandleError> {
        let slot = (raw & SLOT_MASK) as u32;
        let generation = (raw >> 32) as u32;
        if raw == 0 || raw > i64::MAX as u64 || slot == 0 || generation == 0 {
            return Err(HandleError::Invalid);
        }
        Ok(Self(raw))
    }

    pub fn raw(self) -> u64 {
        self.0
    }

    fn parts(self) -> (u32, u32) {
        ((self.0 & SLOT_MASK) as u32, (self.0 >> 32) as u32)
    }

    #[cfg(feature = "jvm-callback")]
    pub(crate) fn reuses_slot_after(self, released: Self) -> bool {
        let (slot, generation) = self.parts();
        let (released_slot, released_generation) = released.parts();
        slot == released_slot && generation == released_generation + 1
    }

    fn new(slot: u32, generation: u32) -> Self {
        Self(((generation as u64) << 32) | slot as u64)
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HandleError {
    Invalid,
    Stale,
    CapacityExhausted,
}

impl fmt::Display for HandleError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Invalid => formatter.write_str("invalid object handle"),
            Self::Stale => formatter.write_str("stale or released object handle"),
            Self::CapacityExhausted => formatter.write_str("object handle table is exhausted"),
        }
    }
}

impl std::error::Error for HandleError {}

struct Slot<T> {
    generation: u32,
    value: Option<T>,
}

/// Owns values behind non-reusable-until-generation-checked opaque handles.
pub struct StableHandleTable<T> {
    slots: Vec<Slot<T>>,
    free_slots: Vec<u32>,
}

impl<T> Default for StableHandleTable<T> {
    fn default() -> Self {
        Self {
            slots: Vec::new(),
            free_slots: Vec::new(),
        }
    }
}

impl<T> StableHandleTable<T> {
    pub fn insert(&mut self, value: T) -> Result<ObjectHandle, HandleError> {
        if let Some(index) = self.free_slots.pop() {
            let slot = &mut self.slots[index as usize];
            debug_assert!(slot.value.is_none());
            debug_assert!((1..=MAX_GENERATION).contains(&slot.generation));
            slot.value = Some(value);
            return Ok(ObjectHandle::new(index + 1, slot.generation));
        }

        let index = u32::try_from(self.slots.len()).map_err(|_| HandleError::CapacityExhausted)?;
        if index == u32::MAX {
            return Err(HandleError::CapacityExhausted);
        }
        self.slots.push(Slot {
            generation: 1,
            value: Some(value),
        });
        Ok(ObjectHandle::new(index + 1, 1))
    }

    pub fn get(&self, handle: ObjectHandle) -> Result<&T, HandleError> {
        let (slot_id, generation) = handle.parts();
        let slot = self
            .slots
            .get(slot_id.wrapping_sub(1) as usize)
            .ok_or(HandleError::Stale)?;
        if slot.generation != generation {
            return Err(HandleError::Stale);
        }
        slot.value.as_ref().ok_or(HandleError::Stale)
    }

    pub fn remove(&mut self, handle: ObjectHandle) -> Result<T, HandleError> {
        let (slot_id, generation) = handle.parts();
        let index = slot_id.wrapping_sub(1) as usize;
        let slot = self.slots.get_mut(index).ok_or(HandleError::Stale)?;
        if slot.generation != generation {
            return Err(HandleError::Stale);
        }
        let value = slot.value.take().ok_or(HandleError::Stale)?;
        if slot.generation < MAX_GENERATION {
            slot.generation += 1;
            self.free_slots.push(index as u32);
        }
        Ok(value)
    }

    pub fn len(&self) -> usize {
        self.slots
            .iter()
            .filter(|slot| slot.value.is_some())
            .count()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Drops every value and prevents this table from reusing any handle slots.
    pub fn drain(&mut self) -> Vec<T> {
        self.free_slots.clear();
        self.slots
            .iter_mut()
            .filter_map(|slot| slot.value.take())
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::{HandleError, ObjectHandle, StableHandleTable, MAX_GENERATION};

    #[test]
    fn handle_resolves_until_release_then_becomes_stale() {
        let mut table = StableHandleTable::default();
        let handle = table.insert("java object").unwrap();
        assert_eq!(table.get(handle), Ok(&"java object"));
        assert_eq!(table.remove(handle), Ok("java object"));
        assert_eq!(table.get(handle), Err(HandleError::Stale));
        assert_eq!(table.remove(handle), Err(HandleError::Stale));
    }

    #[test]
    fn slot_reuse_advances_generation_and_never_aliases_stale_handles() {
        let mut table = StableHandleTable::default();
        let old = table.insert("old object").unwrap();
        table.remove(old).unwrap();
        let current = table.insert("new object").unwrap();

        assert_ne!(old, current);
        assert_eq!(old.parts().0, current.parts().0);
        assert_eq!(current.parts().1, old.parts().1 + 1);
        assert_eq!(table.get(old), Err(HandleError::Stale));
        assert_eq!(table.get(current), Ok(&"new object"));
    }

    #[test]
    fn malformed_and_zero_handles_are_rejected() {
        assert_eq!(ObjectHandle::from_raw(0), Err(HandleError::Invalid));
        assert_eq!(ObjectHandle::from_raw(1), Err(HandleError::Invalid));
        assert_eq!(
            ObjectHandle::from_raw(1_u64 << 32),
            Err(HandleError::Invalid)
        );
        assert_eq!(
            ObjectHandle::from_raw((1_u64 << 63) | 1),
            Err(HandleError::Invalid)
        );
    }

    #[test]
    fn a_max_generation_slot_is_retired_instead_of_wrapping() {
        let mut table = StableHandleTable {
            slots: vec![super::Slot {
                generation: MAX_GENERATION,
                value: Some("last object"),
            }],
            free_slots: Vec::new(),
        };
        let last_handle = ObjectHandle::new(1, MAX_GENERATION);
        assert_eq!(table.remove(last_handle), Ok("last object"));
        assert_eq!(table.insert("next object"), Ok(ObjectHandle::new(2, 1)));
        assert_eq!(table.get(last_handle), Err(HandleError::Stale));
    }

    #[test]
    fn drain_releases_all_values_and_does_not_reuse_slots() {
        let mut table = StableHandleTable::default();
        let first = table.insert(String::from("first")).unwrap();
        table.insert(String::from("second")).unwrap();
        assert_eq!(table.drain(), vec!["first", "second"]);
        assert!(table.is_empty());
        let next = table.insert(String::from("after stop")).unwrap();
        assert_ne!(first.parts().0, next.parts().0);
    }
}
