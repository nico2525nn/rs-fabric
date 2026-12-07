#![no_main]

use libfuzzer_sys::fuzz_target;
use rs_fabric_runtime::m3_world_commit::M3WorldCommitReceipt;

fuzz_target!(|data: &[u8]| {
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    // Only the canonical, checksummed encoding may decode, and it must re-encode exactly.
    if let Ok(receipt) = M3WorldCommitReceipt::decode_persisted(text) {
        assert_eq!(receipt.encode_persisted(), text);
    }
});
