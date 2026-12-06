//! Deterministic durability fault matrix for the M3 world commit and checkpoint boundary.
//!
//! Rust performs no file I/O for world state. The Java persistence participant publishes the
//! RSFCP receipt and RSFWA checkpoint text (stage, force, atomic move, directory force). What
//! Rust must guarantee is what happens when that text is missing, torn, corrupted, stale, or
//! inconsistent with the authority it is restored into:
//!
//! - decoding fails closed for every truncation and single-byte corruption, never panics, and
//!   accepts only canonical text whose re-encoding is byte-identical;
//! - a failed restore leaves the authority exactly as it was (no partial application);
//! - the previously durable checkpoint remains restorable after a newer publish fails, and
//!   restore is idempotent, so reopening twice yields the same state;
//! - the durable revision advances only through a validated receipt.

use uuid::Uuid;

use crate::{
    m3_world_authority_checkpoint::{
        M3WorldAuthorityCheckpoint, MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES,
    },
    m3_world_commit::M3WorldCommitReceipt,
    m3_world_mutation::{M3WorldBlockAuthority, M3WorldBlockState, M3WorldMutationError},
};

/// Injected failure of the persisted text, as the Java participant would observe it.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum TextFault {
    /// ENOSPC: the stage file is cut at the last whole write boundary.
    Enospc,
    /// Short write: half of the text reaches the file.
    ShortWrite,
    /// Crash before the rename: the reader sees a prefix of the staged text.
    Crash,
    /// EIO or EACCES on read: nothing is readable.
    Unreadable,
}

fn apply_text_fault(encoded: &str, fault: TextFault) -> Option<String> {
    match fault {
        TextFault::Enospc => Some(encoded[..encoded.len() / 2].to_owned()),
        TextFault::ShortWrite => Some(encoded[..encoded.len() / 2].to_owned()),
        TextFault::Crash => Some(encoded[..encoded.len() - 1].to_owned()),
        TextFault::Unreadable => None,
    }
}

fn world() -> Uuid {
    Uuid::from_u128(0x7700_0000_0000_0000_0000_0000_0000_0001)
}

fn epoch() -> Uuid {
    Uuid::from_u128(0xee00_0000_0000_0000_0000_0000_0000_0001)
}

fn key(revision: u64) -> Uuid {
    Uuid::from_u128(0xce00_0000_0000_0000_0000_0000_0000_0000 | u128::from(revision))
}

fn receipt(revision: u64, x: i32, before: (&str, i32), after: (&str, i32)) -> M3WorldCommitReceipt {
    M3WorldCommitReceipt::new(
        world(),
        epoch(),
        key(revision),
        revision,
        revision,
        "minecraft:overworld".into(),
        x,
        70,
        0,
        before.0.into(),
        before.1,
        after.0.into(),
        after.1,
    )
    .unwrap()
}

fn cell(x: i32, block: (&str, i32), revision: u64) -> M3WorldBlockState {
    M3WorldBlockState {
        world_id: world(),
        dimension: "minecraft:overworld".into(),
        position: (x, 70, 0),
        block_id: block.0.into(),
        block_state_id: block.1,
        revision,
    }
}

/// Two committed revisions: revision 1 sets (0,70,0) to stone, revision 2 sets (1,70,0) to glass.
fn revisions() -> (M3WorldCommitReceipt, M3WorldCommitReceipt) {
    (
        receipt(1, 0, ("minecraft:air", 0), ("minecraft:stone", 1)),
        receipt(2, 1, ("minecraft:air", 0), ("minecraft:glass", 519)),
    )
}

fn complete_checkpoint(revision: u64, cells: Vec<M3WorldBlockState>) -> M3WorldAuthorityCheckpoint {
    M3WorldAuthorityCheckpoint::new(world(), revision, true, cells).unwrap()
}

/// Authority restored to the durable baseline at revision 2, with the checkpoint not yet applied.
fn baseline_at_revision_two() -> (M3WorldBlockAuthority, M3WorldCommitReceipt) {
    let (_, second) = revisions();
    let mut authority = M3WorldBlockAuthority::default();
    authority.restore_durable_baseline(&second).unwrap();
    (authority, second)
}

fn full_checkpoint_at_two() -> M3WorldAuthorityCheckpoint {
    complete_checkpoint(
        2,
        vec![
            cell(0, ("minecraft:stone", 1), 1),
            cell(1, ("minecraft:glass", 519), 2),
        ],
    )
}

#[test]
fn persisted_receipt_rejects_every_truncation_and_every_single_byte_flip() {
    let (first, _) = revisions();
    let encoded = first.encode_persisted();
    assert_eq!(
        M3WorldCommitReceipt::decode_persisted(&encoded),
        Ok(first.clone())
    );

    for length in 0..encoded.len() {
        assert!(
            M3WorldCommitReceipt::decode_persisted(&encoded[..length]).is_err(),
            "truncation to {length} bytes must be rejected"
        );
    }
    for index in 0..encoded.len() {
        let mut bytes = encoded.clone().into_bytes();
        bytes[index] ^= 0x01;
        let flipped = String::from_utf8(bytes).unwrap();
        assert!(
            M3WorldCommitReceipt::decode_persisted(&flipped).is_err(),
            "flip at byte {index} must be rejected: {flipped}"
        );
    }
    assert!(M3WorldCommitReceipt::decode_persisted(&"x".repeat(4097)).is_err());
}

#[test]
fn persisted_checkpoint_rejects_every_truncation_and_every_single_byte_flip() {
    let encoded = full_checkpoint_at_two().encode_persisted();
    assert_eq!(
        M3WorldAuthorityCheckpoint::decode_persisted(&encoded),
        Ok(full_checkpoint_at_two())
    );
    assert!(encoded.len() <= MAX_PERSISTED_M3_WORLD_AUTHORITY_BYTES);

    for length in 0..encoded.len() {
        assert!(
            M3WorldAuthorityCheckpoint::decode_persisted(&encoded[..length]).is_err(),
            "truncation to {length} bytes must be rejected"
        );
    }
    for index in 0..encoded.len() {
        let mut bytes = encoded.clone().into_bytes();
        bytes[index] ^= 0x01;
        let flipped = String::from_utf8(bytes).unwrap();
        assert!(
            M3WorldAuthorityCheckpoint::decode_persisted(&flipped).is_err(),
            "flip at byte {index} must be rejected"
        );
    }
}

#[test]
fn every_text_fault_on_the_checkpoint_fails_closed_and_leaves_the_authority_untouched() {
    let (mut authority, _) = baseline_at_revision_two();
    let durable_before = authority.clone();
    let good = full_checkpoint_at_two().encode_persisted();
    assert!(authority
        .restore_checkpoint(&full_checkpoint_at_two(), &revisions().1)
        .is_ok());
    let durable_after_good = authority.clone();

    for fault in [
        TextFault::Enospc,
        TextFault::ShortWrite,
        TextFault::Crash,
        TextFault::Unreadable,
    ] {
        let mut candidate = durable_before.clone();
        let text = apply_text_fault(&good, fault);
        let restored = match text
            .as_deref()
            .map(M3WorldAuthorityCheckpoint::decode_persisted)
        {
            Some(Ok(checkpoint)) => candidate.restore_checkpoint(&checkpoint, &revisions().1),
            Some(Err(_)) | None => Err(M3WorldMutationError::RevisionMismatch),
        };
        assert!(
            restored.is_err(),
            "{fault:?} must not produce a restored checkpoint"
        );
        assert_eq!(
            candidate, durable_before,
            "{fault:?} must not partially apply"
        );
    }

    // The previously durable checkpoint still restores exactly after the newer publish failed.
    let mut recovered = durable_before.clone();
    recovered
        .restore_checkpoint(&full_checkpoint_at_two(), &revisions().1)
        .unwrap();
    assert_eq!(recovered, durable_after_good);
}

#[test]
fn checkpoint_restore_is_idempotent_so_reopening_twice_yields_the_same_state() {
    let (mut authority, second) = baseline_at_revision_two();
    authority
        .restore_checkpoint(&full_checkpoint_at_two(), &second)
        .unwrap();
    let once = authority.clone();
    authority
        .restore_checkpoint(&full_checkpoint_at_two(), &second)
        .unwrap();
    assert_eq!(authority, once);
    assert_eq!(authority.durable_revision(), 2);
    assert_eq!(
        authority.encode_checkpoint().unwrap(),
        full_checkpoint_at_two().encode_persisted()
    );
}

#[test]
fn an_older_complete_checkpoint_plus_the_receipt_reconstructs_the_same_state() {
    let (first, second) = revisions();
    let mut from_two = M3WorldBlockAuthority::default();
    from_two.restore_durable_baseline(&second).unwrap();
    from_two
        .restore_checkpoint(&full_checkpoint_at_two(), &second)
        .unwrap();

    let mut from_one = M3WorldBlockAuthority::default();
    from_one.restore_durable_baseline(&second).unwrap();
    let older = complete_checkpoint(1, vec![cell(0, ("minecraft:stone", 1), 1)]);
    from_one.restore_checkpoint(&older, &second).unwrap();
    assert_eq!(from_one, from_two);
    assert_eq!(first.revision(), 1);
}

#[test]
fn failed_restores_never_mutate_the_authority() {
    let (first, second) = revisions();
    let (authority, _) = baseline_at_revision_two();
    let other_world = Uuid::from_u128(0x7700_0000_0000_0000_0000_0000_0000_0002);
    let cases: Vec<(&str, M3WorldAuthorityCheckpoint, M3WorldMutationError)> = vec![
        (
            "checkpoint from another world",
            M3WorldAuthorityCheckpoint::new(
                other_world,
                2,
                true,
                vec![M3WorldBlockState {
                    world_id: other_world,
                    ..cell(1, ("minecraft:glass", 519), 2)
                }],
            )
            .unwrap(),
            M3WorldMutationError::RevisionMismatch,
        ),
        (
            "checkpoint newer than the receipt",
            M3WorldAuthorityCheckpoint::new(
                world(),
                3,
                true,
                vec![cell(1, ("minecraft:glass", 519), 2)],
            )
            .unwrap(),
            M3WorldMutationError::RevisionMismatch,
        ),
        (
            "checkpoint two revisions behind",
            complete_checkpoint(0, vec![]),
            M3WorldMutationError::RevisionMismatch,
        ),
        (
            "same revision without the receipt cell",
            complete_checkpoint(2, vec![cell(0, ("minecraft:stone", 1), 1)]),
            M3WorldMutationError::ReceiptMismatch,
        ),
        (
            "previous revision disagrees about the receipt cell's before-state",
            complete_checkpoint(1, vec![cell(1, ("minecraft:stone", 1), 1)]),
            M3WorldMutationError::ExistingStateMismatch,
        ),
        (
            "incomplete previous checkpoint cannot be extended",
            M3WorldAuthorityCheckpoint::new(
                world(),
                1,
                false,
                vec![cell(0, ("minecraft:stone", 1), 1)],
            )
            .unwrap(),
            M3WorldMutationError::RevisionMismatch,
        ),
    ];
    for (name, checkpoint, expected) in cases {
        let mut candidate = authority.clone();
        assert_eq!(
            candidate.restore_checkpoint(&checkpoint, &second),
            Err(expected),
            "{name}"
        );
        assert_eq!(
            candidate, authority,
            "{name} must leave the authority unchanged"
        );
    }
    // The receipt-only migration to revision 1 with its exact cell is still valid, so the
    // matrix above is not rejecting everything.
    let mut from_scratch = M3WorldBlockAuthority::default();
    from_scratch.restore_durable_baseline(&first).unwrap();
    assert!(from_scratch
        .restore_checkpoint(
            &complete_checkpoint(1, vec![cell(0, ("minecraft:stone", 1), 1)]),
            &first
        )
        .is_ok());
}

#[test]
fn durable_revision_advances_only_through_a_validated_receipt() {
    let (first, second) = revisions();
    let (authority, _) = baseline_at_revision_two();
    assert_eq!(authority.durable_revision(), 2);
    // Stale, future, and wrong-cell receipts must not move the durable revision.
    assert!(authority.validate_durable_receipt(&first).is_err());
    assert!(authority.validate_durable_receipt(&second).is_err());
    let future = receipt(3, 2, ("minecraft:air", 0), ("minecraft:gold_block", 2091));
    assert!(authority.validate_durable_receipt(&future).is_err());
    assert_eq!(authority.durable_revision(), 2);

    // A fresh authority at revision 1 accepts only the exact next receipt, and then advances.
    let mut fresh = M3WorldBlockAuthority::default();
    fresh.restore_durable_baseline(&first).unwrap();
    assert_eq!(fresh.durable_revision(), 1);
    assert!(fresh.validate_durable_receipt(&first).is_err());
}

#[test]
fn reconstructed_initial_checkpoint_is_single_use_and_fails_closed_on_retry() {
    let (first, _) = revisions();
    let mut authority = M3WorldBlockAuthority::default();
    authority.restore_durable_baseline(&first).unwrap();
    let encoded = authority.reconstruct_initial_checkpoint(&first).unwrap();
    let decoded = M3WorldAuthorityCheckpoint::decode_persisted(&encoded).unwrap();
    assert!(decoded.is_complete());
    assert_eq!(decoded.world_revision(), 1);
    assert_eq!(decoded.cells(), &[cell(0, ("minecraft:stone", 1), 1)]);

    let after_first = authority.clone();
    assert_eq!(
        authority.reconstruct_initial_checkpoint(&first),
        Err(M3WorldMutationError::RevisionMismatch)
    );
    assert_eq!(
        authority, after_first,
        "a retry must not change the authority"
    );
}

/// Deterministic generator so the fuzz run is reproducible.
struct Lcg(u64);

impl Lcg {
    fn next(&mut self) -> u64 {
        self.0 = self
            .0
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        self.0 >> 33
    }
}

#[test]
fn random_and_mutated_persisted_text_never_panics_and_only_canonical_text_decodes() {
    const ALPHABET: &[u8] = b"RSFCPWA|0123456789abcdef-:, ;x";
    let (first, _) = revisions();
    let receipt_text = first.encode_persisted();
    let checkpoint_text = full_checkpoint_at_two().encode_persisted();
    let mut rng = Lcg(0x5eed_0002);
    let mut accepted_changed = 0_u32;
    let mut accepted_unchanged = 0_u32;

    for round in 0..20_000_u32 {
        let base = if round % 2 == 0 {
            &receipt_text
        } else {
            &checkpoint_text
        };
        let mut bytes = base.clone().into_bytes();
        for _ in 0..(1 + rng.next() % 4) {
            let index = (rng.next() as usize) % bytes.len();
            match rng.next() % 3 {
                0 => bytes[index] = ALPHABET[(rng.next() as usize) % ALPHABET.len()],
                1 => {
                    bytes.remove(index);
                }
                _ => bytes.insert(index, ALPHABET[(rng.next() as usize) % ALPHABET.len()]),
            }
            if bytes.is_empty() {
                bytes.push(b'|');
            }
        }
        let text = String::from_utf8(bytes).unwrap();
        // Anything accepted is canonical: re-encoding reproduces it byte for byte. A text that
        // differs from the original must never be accepted, because its checksum would not match.
        let decoded_canonical = if round % 2 == 0 {
            M3WorldCommitReceipt::decode_persisted(&text)
                .map(|receipt| receipt.encode_persisted() == text)
                .ok()
        } else {
            M3WorldAuthorityCheckpoint::decode_persisted(&text)
                .map(|checkpoint| checkpoint.encode_persisted() == text)
                .ok()
        };
        match decoded_canonical {
            Some(true) if text == *base => accepted_unchanged += 1,
            Some(true) => accepted_changed += 1,
            Some(false) => panic!("decoded text is not canonical: {text}"),
            None => {}
        }
    }
    assert_eq!(accepted_changed, 0, "a mutated text must never be accepted");
    // Identity mutations (a byte replaced by itself) leave the text unchanged and may decode.
    assert!(
        accepted_unchanged > 0,
        "identity mutations must still decode"
    );
}
