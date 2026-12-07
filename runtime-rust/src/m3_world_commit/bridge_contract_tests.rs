//! Property tests for the persisted M3 world-commit receipt codec. The receipt is
//! written by Rust, stored by the journal and echoed back from disk, so the decoder
//! must accept exactly the canonical, checksummed encodings and nothing else.

use proptest::prelude::*;
use uuid::Uuid;

use super::{M3WorldCommitReceipt, MAX_PERSISTED_RECEIPT_BYTES};

fn cases(default: u32) -> u32 {
    std::env::var("RS_FABRIC_W06_PROPTEST_CASES")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(default)
}

fn nonnil_uuid() -> impl Strategy<Value = Uuid> {
    any::<u128>()
        .prop_filter("nil is rejected", |value| *value != 0)
        .prop_map(Uuid::from_u128)
}

fn resource_key(namespace: &'static str) -> impl Strategy<Value = String> {
    "[a-z][a-z0-9_]{0,15}".prop_map(move |path| format!("{namespace}:{path}"))
}

fn receipt() -> impl Strategy<Value = M3WorldCommitReceipt> {
    (
        (
            nonnil_uuid(),
            nonnil_uuid(),
            nonnil_uuid(),
            1_u64..=u64::MAX,
            1_u64..=u64::MAX,
        ),
        (
            prop_oneof![
                Just("minecraft:overworld".to_owned()),
                Just("minecraft:the_nether".to_owned()),
                resource_key("rsfabric"),
            ],
            -29_999_984_i32..=29_999_984,
            -64_i32..=319,
            -29_999_984_i32..=29_999_984,
            resource_key("minecraft"),
            0_i32..=1_048_575,
            resource_key("minecraft"),
            0_i32..=1_048_575,
        ),
    )
        .prop_map(
            |(
                (world, epoch, key, sequence, revision),
                (dimension, x, y, z, before, before_state, after, after_state),
            )| {
                M3WorldCommitReceipt::new(
                    world,
                    epoch,
                    key,
                    sequence,
                    revision,
                    dimension,
                    x,
                    y,
                    z,
                    before,
                    before_state,
                    after,
                    after_state,
                )
                .expect("generated receipts satisfy the commit bounds")
            },
        )
}

fn same_receipt(left: &M3WorldCommitReceipt, right: &M3WorldCommitReceipt) -> bool {
    left.encode_persisted() == right.encode_persisted()
        && left.world_id() == right.world_id()
        && left.epoch() == right.epoch()
        && left.idempotency_key() == right.idempotency_key()
        && left.sequence() == right.sequence()
        && left.revision() == right.revision()
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(cases(512)))]

    #[test]
    fn persisted_receipts_round_trip_exactly(receipt in receipt()) {
        let encoded = receipt.encode_persisted();
        prop_assert!(encoded.len() <= MAX_PERSISTED_RECEIPT_BYTES);
        let decoded = M3WorldCommitReceipt::decode_persisted(&encoded)
            .expect("canonical encoding decodes");
        prop_assert!(same_receipt(&receipt, &decoded));
        prop_assert_eq!(decoded.encode_persisted(), encoded);
    }

    #[test]
    fn every_strict_prefix_of_a_persisted_receipt_is_rejected(receipt in receipt()) {
        let encoded = receipt.encode_persisted();
        for cut in 0..encoded.len() {
            prop_assert!(
                M3WorldCommitReceipt::decode_persisted(&encoded[..cut]).is_err(),
                "prefix of length {} was accepted", cut
            );
        }
    }

    #[test]
    fn any_single_character_change_is_rejected_by_the_checksum(
        receipt in receipt(),
        index in any::<prop::sample::Index>(),
        replacement in prop::sample::select(b"0123456789abcdef|:_RSFCP".to_vec()),
    ) {
        let encoded = receipt.encode_persisted();
        let position = index.index(encoded.len());
        let original = encoded.as_bytes()[position];
        prop_assume!(original != replacement);
        let mut mutated = encoded.clone().into_bytes();
        mutated[position] = replacement;
        let mutated = String::from_utf8(mutated).expect("ASCII stays ASCII");
        prop_assert!(M3WorldCommitReceipt::decode_persisted(&mutated).is_err());
    }

    #[test]
    fn foreign_versions_and_extra_fields_are_rejected(receipt in receipt(), version in 2_u32..1000) {
        let encoded = receipt.encode_persisted();
        let wrong_version = encoded.replacen("RSFCP|1|", &format!("RSFCP|{version}|"), 1);
        prop_assert!(M3WorldCommitReceipt::decode_persisted(&wrong_version).is_err());
        let extra_field = format!("{encoded}|extra");
        prop_assert!(M3WorldCommitReceipt::decode_persisted(&extra_field).is_err());
    }

    #[test]
    fn oversized_and_non_ascii_inputs_are_rejected_before_parsing(
        padding in MAX_PERSISTED_RECEIPT_BYTES..MAX_PERSISTED_RECEIPT_BYTES + 512,
    ) {
        let oversized = "x".repeat(padding);
        prop_assert!(M3WorldCommitReceipt::decode_persisted(&oversized).is_err());
        prop_assert!(M3WorldCommitReceipt::decode_persisted("RSFCP|1|é").is_err());
    }

    #[test]
    fn arbitrary_ascii_never_panics_and_only_canonical_input_decodes(input in "[ -~|]{0,300}") {
        if let Ok(decoded) = M3WorldCommitReceipt::decode_persisted(&input) {
            prop_assert_eq!(decoded.encode_persisted(), input);
        }
    }
}
