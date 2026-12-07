#![no_main]

use libfuzzer_sys::fuzz_target;
use rs_fabric_runtime::object_handles::{ObjectHandle, StableHandleTable};

// Each 9-byte record is an opcode followed by a raw 64-bit handle or value.
fuzz_target!(|data: &[u8]| {
    let mut table = StableHandleTable::<u8>::default();
    let mut live: Vec<ObjectHandle> = Vec::new();
    for record in data.chunks_exact(9) {
        let raw = u64::from_le_bytes(record[1..9].try_into().expect("eight bytes"));
        match record[0] % 4 {
            0 => {
                if let Ok(handle) = table.insert(record[1]) {
                    assert!(ObjectHandle::from_raw(handle.raw()).is_ok());
                    live.push(handle);
                }
            }
            1 => {
                if let Ok(handle) = ObjectHandle::from_raw(raw) {
                    let resolves = table.get(handle).is_ok();
                    assert_eq!(resolves, live.contains(&handle));
                }
            }
            2 => {
                if !live.is_empty() {
                    let handle = live.swap_remove(raw as usize % live.len());
                    assert!(table.remove(handle).is_ok());
                    assert!(table.get(handle).is_err(), "released handles must go stale");
                }
            }
            _ => {
                if let Ok(handle) = ObjectHandle::from_raw(raw) {
                    let removed = table.remove(handle).is_ok();
                    assert_eq!(removed, live.contains(&handle));
                    live.retain(|candidate| *candidate != handle);
                }
            }
        }
    }
    assert_eq!(table.len(), live.len());
});
