#![no_main]

use libfuzzer_sys::fuzz_target;
use rs_fabric_runtime::m3_world_owner::M3LoadedWorldSet;

fuzz_target!(|data: &[u8]| {
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    // The Java-produced `RSFW|1|<count>|<dimension>...` snapshot must be canonical.
    if let Ok(worlds) = M3LoadedWorldSet::decode_snapshot(text) {
        let mut canonical = format!("RSFW|1|{}", worlds.dimensions().len());
        for dimension in worlds.dimensions() {
            canonical.push('|');
            canonical.push_str(dimension);
        }
        assert_eq!(canonical, text);
    }
});
