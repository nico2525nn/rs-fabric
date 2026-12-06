//! Property tests for the opaque object handles that cross the Rust/Java JNI
//! boundary (`object_handles`). Handles are `(generation << 32) | slot`, with a
//! 1-based slot and a generation in `1..=i32::MAX`, and must stay positive `i64`.

use std::collections::{HashMap, HashSet};

use proptest::prelude::*;
use rs_fabric_runtime::object_handles::{HandleError, ObjectHandle, StableHandleTable};

const MAX_GENERATION: u64 = i32::MAX as u64;

/// The acceptance rule `ObjectHandle::from_raw` must implement.
fn well_formed(raw: u64) -> bool {
    let slot = raw & u64::from(u32::MAX);
    let generation = raw >> 32;
    raw != 0
        && raw <= i64::MAX as u64
        && slot != 0
        && generation != 0
        && generation <= MAX_GENERATION
}

#[derive(Clone, Debug)]
enum Op {
    Insert(u32),
    RemoveLive(usize),
    RemoveStale(usize),
    GetLive(usize),
    GetStale(usize),
    Drain,
}

fn op() -> impl Strategy<Value = Op> {
    prop_oneof![
        4 => any::<u32>().prop_map(Op::Insert),
        3 => any::<usize>().prop_map(Op::RemoveLive),
        1 => any::<usize>().prop_map(Op::RemoveStale),
        2 => any::<usize>().prop_map(Op::GetLive),
        1 => any::<usize>().prop_map(Op::GetStale),
        1 => Just(Op::Drain),
    ]
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(2048))]

    #[test]
    fn from_raw_accepts_exactly_the_positive_slot_and_generation_space(raw in any::<u64>()) {
        match ObjectHandle::from_raw(raw) {
            Ok(handle) => {
                prop_assert!(well_formed(raw));
                prop_assert_eq!(handle.raw(), raw);
            }
            Err(error) => {
                prop_assert!(!well_formed(raw));
                prop_assert_eq!(error, HandleError::Invalid);
            }
        }
    }

    #[test]
    fn from_raw_is_total_over_structured_edge_values(
        slot in prop_oneof![Just(0_u32), Just(1_u32), Just(u32::MAX - 1), Just(u32::MAX), any::<u32>()],
        generation in prop_oneof![
            Just(0_u32), Just(1_u32), Just(i32::MAX as u32),
            Just(i32::MAX as u32 + 1), Just(u32::MAX), any::<u32>(),
        ],
    ) {
        let raw = (u64::from(generation) << 32) | u64::from(slot);
        prop_assert_eq!(ObjectHandle::from_raw(raw).is_ok(), well_formed(raw));
    }

    #[test]
    fn model_based_handle_table_never_aliases_or_resurrects_handles(
        ops in prop::collection::vec(op(), 1..300),
    ) {
        let mut table = StableHandleTable::<u32>::default();
        let mut live: HashMap<ObjectHandle, u32> = HashMap::new();
        let mut live_order: Vec<ObjectHandle> = Vec::new();
        let mut issued: HashSet<ObjectHandle> = HashSet::new();
        let mut retired: Vec<ObjectHandle> = Vec::new();

        for op in ops {
            match op {
                Op::Insert(value) => {
                    let handle = table.insert(value).expect("table has room");
                    prop_assert!(issued.insert(handle), "handle {handle:?} was issued twice");
                    prop_assert!(well_formed(handle.raw()));
                    prop_assert_eq!(ObjectHandle::from_raw(handle.raw()), Ok(handle));
                    live.insert(handle, value);
                    live_order.push(handle);
                }
                Op::RemoveLive(pick) => {
                    if live_order.is_empty() {
                        continue;
                    }
                    let handle = live_order.swap_remove(pick % live_order.len());
                    let expected = live.remove(&handle).expect("model tracks live handles");
                    prop_assert_eq!(table.remove(handle), Ok(expected));
                    retired.push(handle);
                }
                Op::RemoveStale(pick) => {
                    if retired.is_empty() {
                        continue;
                    }
                    let handle = retired[pick % retired.len()];
                    prop_assert_eq!(table.remove(handle), Err(HandleError::Stale));
                }
                Op::GetLive(pick) => {
                    if live_order.is_empty() {
                        continue;
                    }
                    let handle = live_order[pick % live_order.len()];
                    prop_assert_eq!(table.get(handle), Ok(&live[&handle]));
                }
                Op::GetStale(pick) => {
                    if retired.is_empty() {
                        continue;
                    }
                    let handle = retired[pick % retired.len()];
                    prop_assert_eq!(table.get(handle), Err(HandleError::Stale));
                }
                Op::Drain => {
                    let mut drained = table.drain();
                    let mut expected: Vec<u32> = live.drain().map(|(_, value)| value).collect();
                    drained.sort_unstable();
                    expected.sort_unstable();
                    prop_assert_eq!(drained, expected);
                    retired.extend(live_order.drain(..));
                    prop_assert!(table.is_empty());
                }
            }
            prop_assert_eq!(table.len(), live.len());
            prop_assert_eq!(table.is_empty(), live.is_empty());
            for handle in &retired {
                prop_assert_eq!(table.get(*handle), Err(HandleError::Stale));
            }
        }
    }

    #[test]
    fn arbitrary_untrusted_raw_handles_on_an_empty_table_are_always_stale(raw in any::<u64>()) {
        let table = StableHandleTable::<u8>::default();
        if let Ok(handle) = ObjectHandle::from_raw(raw) {
            prop_assert_eq!(table.get(handle), Err(HandleError::Stale));
        }
    }
}
