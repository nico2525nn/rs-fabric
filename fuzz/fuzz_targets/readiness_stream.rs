#![no_main]

use libfuzzer_sys::fuzz_target;
use rs_fabric_runtime::readiness_protocol::{
    AuthenticatedV2ReadinessDecoder, AUTHENTICATED_V2_MAGIC,
};

// Input layout: 32-byte expected properties digest, one chunk-size byte, then the pipe bytes.
fuzz_target!(|data: &[u8]| {
    if data.len() < 33 {
        return;
    }
    let mut expected = [0_u8; 32];
    expected.copy_from_slice(&data[..32]);
    let chunk = usize::from(data[32]).max(1);
    let stream = &data[33..];

    let mut decoder = AuthenticatedV2ReadinessDecoder::new(expected);
    let mut events = 0_usize;
    for piece in stream.chunks(chunk) {
        match decoder.consume(piece) {
            Ok(batch) => events += batch.len(),
            Err(_) => break,
        }
    }
    assert!(events <= 5, "a readiness stream emits at most five records");
    if decoder.finish().is_ok() && decoder.is_ready() {
        assert!(stream.starts_with(&AUTHENTICATED_V2_MAGIC));
    }
});
