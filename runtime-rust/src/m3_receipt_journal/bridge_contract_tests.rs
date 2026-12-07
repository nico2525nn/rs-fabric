//! Model-based state-machine tests for the M3 receipt journal admission protocol.
//!
//! The reference model tracks which receipts were committed (ground truth, never
//! evicted) and the single in-flight batch. The journal under test is driven with
//! random admit / begin-save / commit / lookup / close interleavings against a
//! deliberately small retained window and physical byte budget so eviction and
//! in-place compaction are exercised. Each step checks:
//! - exact outcomes for admission, replay, save, commit and lookup,
//! - that a duplicate idempotency key or reused sequence never yields a different receipt,
//! - that retained count, physical bytes and the one-batch in-flight bound stay within limits,
//! - that once admission closes every later mutation fails closed.

use std::collections::BTreeMap;
use std::time::Instant;

use proptest::prelude::*;
use uuid::Uuid;

use super::{
    JournalAdmission, JournalFault, JournalLookup, M3ReceiptJournal, M3ReceiptJournalRequest,
    CROSS_LANGUAGE_CALLBACK_DEADLINE, M3_TRANSACTION_PROTOCOL_VERSION,
    MAX_RETAINED_RECEIPT_RECORDS, TICK_PERMIT_DEADLINE,
};
use crate::test_support::TestDirectory;

const WORLD: Uuid = Uuid::from_u128(0x6d33_0000_0000_0000_0000_0000_0000_0001);
const EPOCH: Uuid = Uuid::from_u128(0x6d33_0000_0000_0000_0000_0000_0000_0002);
const OTHER_WORLD: Uuid = Uuid::from_u128(0x6d33_0000_0000_0000_0000_0000_0000_0003);
const OTHER_EPOCH: Uuid = Uuid::from_u128(0x6d33_0000_0000_0000_0000_0000_0000_0004);

/// Small retained window so eviction happens within a short run.
const TEST_RETAINED_RECORDS: usize = 4;
/// Reservation plus a few hundred bytes: only about two small receipts fit,
/// which forces byte-budget eviction and physical compaction.
const TEST_JOURNAL_BYTES: u64 = super::MAX_JOURNAL_RESERVATION_BYTES + 600;

fn key(index: u8) -> Uuid {
    Uuid::from_u128(0xdead_0000_0000_0000_0000_0000_0000_0000 + u128::from(index % 4) + 1)
}

#[derive(Clone, Debug)]
enum Op {
    Admit {
        sequence_pick: u8,
        key_pick: u8,
        on_owner: bool,
    },
    BeginSave {
        use_pending: bool,
        sequence_pick: u8,
        key_pick: u8,
    },
    Commit {
        use_pending: bool,
        sequence_pick: u8,
        key_pick: u8,
        revision_step: u8,
        identity: u8,
        on_owner: bool,
        receipt: Vec<u8>,
    },
    Lookup {
        sequence_pick: u8,
        key_pick: u8,
    },
    Close {
        quarantine: bool,
    },
}

fn op() -> impl Strategy<Value = Op> {
    prop_oneof![
        5 => (any::<u8>(), any::<u8>(), prop::bool::weighted(0.92)).prop_map(
            |(sequence_pick, key_pick, on_owner)| Op::Admit {
                sequence_pick,
                key_pick,
                on_owner,
            }
        ),
        3 => (any::<bool>(), any::<u8>(), any::<u8>()).prop_map(
            |(use_pending, sequence_pick, key_pick)| Op::BeginSave {
                use_pending,
                sequence_pick,
                key_pick,
            }
        ),
        4 => (
            any::<bool>(),
            any::<u8>(),
            any::<u8>(),
            prop_oneof![4 => 1_u8..=3, 1 => Just(0_u8)],
            prop_oneof![8 => Just(0_u8), 1 => 1_u8..=3],
            prop::bool::weighted(0.95),
            prop::collection::vec(any::<u8>(), 0..96),
        )
            .prop_map(
                |(use_pending, sequence_pick, key_pick, revision_step, identity, on_owner, receipt)| {
                    Op::Commit {
                        use_pending,
                        sequence_pick,
                        key_pick,
                        revision_step,
                        identity,
                        on_owner,
                        receipt,
                    }
                },
            ),
        3 => (any::<u8>(), any::<u8>()).prop_map(|(sequence_pick, key_pick)| Op::Lookup {
            sequence_pick,
            key_pick,
        }),
        1 => any::<bool>().prop_map(|quarantine| Op::Close { quarantine }),
    ]
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Committed {
    key: Uuid,
    revision: u64,
    receipt: Vec<u8>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pending {
    sequence: u64,
    key: Uuid,
    saved: bool,
}

#[derive(Default)]
struct Model {
    committed: BTreeMap<u64, Committed>,
    pending: Option<Pending>,
    closed: bool,
}

impl Model {
    /// Mirrors `close_admission`: closing always drops the in-flight batch.
    fn close(&mut self) {
        self.closed = true;
        self.pending = None;
    }

    fn high_water(&self) -> u64 {
        self.committed.keys().next_back().copied().unwrap_or(0)
    }

    fn current_revision(&self) -> u64 {
        self.committed
            .values()
            .last()
            .map_or(0, |entry| entry.revision)
    }

    fn sequence_for(&self, pick: u8) -> u64 {
        let high = self.high_water();
        match pick % 8 {
            0..=3 => high + 1,
            4 => high,
            5 => high + 2,
            6 => 0,
            _ => self
                .committed
                .keys()
                .nth(usize::from(pick) % self.committed.len().max(1))
                .copied()
                .unwrap_or(0),
        }
    }
}

fn request(
    sequence: u64,
    key: Uuid,
    on_owner: bool,
    now: Instant,
) -> M3ReceiptJournalRequest<'static> {
    M3ReceiptJournalRequest {
        protocol_version: M3_TRANSACTION_PROTOCOL_VERSION,
        world_id: WORLD,
        epoch: EPOCH,
        sequence,
        idempotency_key: key,
        operation_count: 1,
        object_handles: &[],
        encoded_request: b"request",
        on_owner_thread: on_owner,
        permit_deadline: now + TICK_PERMIT_DEADLINE,
        callback_deadline: now + CROSS_LANGUAGE_CALLBACK_DEADLINE,
    }
}

/// Invariants that must hold after every step, regardless of outcome.
fn check_structure(journal: &M3ReceiptJournal, model: &Model) -> Result<(), TestCaseError> {
    prop_assert!(journal.retained.len() <= TEST_RETAINED_RECORDS);
    prop_assert!(journal.retained.len() <= MAX_RETAINED_RECEIPT_RECORDS);
    prop_assert!(journal.physical_journal_bytes <= TEST_JOURNAL_BYTES);
    prop_assert_eq!(journal.index_by_key.len(), journal.retained.len());

    let mut previous: Option<(u64, u64)> = None;
    for entry in &journal.retained {
        if let Some((sequence, revision)) = previous {
            prop_assert!(
                entry.sequence > sequence,
                "retained sequences must increase"
            );
            prop_assert!(
                entry.revision > revision,
                "retained revisions must increase"
            );
        }
        previous = Some((entry.sequence, entry.revision));
        prop_assert_eq!(
            journal.index_by_key.get(&entry.idempotency_key),
            Some(&entry.sequence)
        );
        prop_assert_eq!(
            model
                .committed
                .get(&entry.sequence)
                .map(|c| (c.key, c.revision)),
            Some((entry.idempotency_key, entry.revision)),
            "retained entry must match the committed ground truth"
        );
    }
    if let Some(last) = journal.retained.back() {
        prop_assert_eq!(last.sequence, model.high_water());
    }
    prop_assert_eq!(journal.committed_high_water_sequence, model.high_water());
    prop_assert_eq!(journal.current_revision, model.current_revision());
    prop_assert_eq!(journal.pending.is_some(), model.pending.is_some());
    if model.closed {
        prop_assert!(
            !journal.admission_open,
            "closed model must mean closed journal"
        );
    }
    Ok(())
}

fn apply_admit(
    journal: &mut M3ReceiptJournal,
    model: &mut Model,
    sequence_pick: u8,
    key_pick: u8,
    on_owner: bool,
) -> Result<(), TestCaseError> {
    let sequence = model.sequence_for(sequence_pick);
    let key = key(key_pick);
    let now = Instant::now();

    // Pre-state, captured before admission can evict anything.
    let retained: Vec<(u64, Uuid)> = journal
        .retained
        .iter()
        .map(|entry| (entry.sequence, entry.idempotency_key))
        .collect();
    let retained_by_key = retained.iter().find(|(_, k)| *k == key).map(|(s, _)| *s);
    let retained_by_sequence = retained.iter().any(|(s, _)| *s == sequence);

    let result =
        journal.admit_or_replay_with_clock(request(sequence, key, on_owner, now), |_| true, || now);

    // Mirror the admission order in `admit_or_replay_with_clock`: thread check,
    // pending conflicts, retained key, retained sequence, sequence rules, then the
    // one-batch bound.
    if !on_owner {
        prop_assert_eq!(result, Err(JournalFault::OffOwnerThread));
        model.close();
        return Ok(());
    }
    if let Some(pending) = model.pending {
        if pending.sequence == sequence && pending.key == key {
            prop_assert_eq!(result, Ok(JournalAdmission::Backpressure));
            return Ok(());
        }
        if pending.sequence == sequence || pending.key == key {
            prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
            model.close();
            return Ok(());
        }
    }
    if let Some(mapped) = retained_by_key {
        if mapped != sequence {
            prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
            model.close();
            return Ok(());
        }
        let truth = model
            .committed
            .get(&sequence)
            .expect("retained is committed");
        prop_assert_eq!(
            result,
            Ok(JournalAdmission::ReplayCommittedReceipt {
                sequence,
                revision: truth.revision,
                receipt_bytes: truth.receipt.clone(),
            })
        );
        return Ok(());
    }
    if retained_by_sequence {
        prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
        model.close();
        return Ok(());
    }
    if sequence == 0 {
        prop_assert_eq!(result, Err(JournalFault::InvalidSequence));
        model.close();
        return Ok(());
    }
    if sequence <= model.high_water() {
        prop_assert_eq!(
            result,
            Ok(JournalAdmission::AlreadyCommitted {
                sequence,
                current_revision: model.current_revision(),
                snapshot_refresh_required: true,
            })
        );
        return Ok(());
    }
    if model.pending.is_some() {
        // The one-batch bound applies before the sequence-gap check.
        prop_assert_eq!(result, Ok(JournalAdmission::Backpressure));
        return Ok(());
    }
    if sequence != model.high_water() + 1 {
        prop_assert_eq!(result, Err(JournalFault::SequenceGap));
        model.close();
        return Ok(());
    }
    // Next expected sequence: either reserved, or backpressured by the byte budget.
    match result {
        Ok(JournalAdmission::Reserved {
            sequence: reserved,
            idempotency_key,
        }) => {
            prop_assert_eq!(reserved, sequence);
            prop_assert_eq!(idempotency_key, key);
            model.pending = Some(Pending {
                sequence,
                key,
                saved: false,
            });
        }
        Ok(JournalAdmission::Backpressure) => {}
        other => prop_assert!(false, "reservation or backpressure expected, got {other:?}"),
    }
    Ok(())
}

fn apply_begin_save(
    journal: &mut M3ReceiptJournal,
    model: &mut Model,
    use_pending: bool,
    sequence_pick: u8,
    key_pick: u8,
) -> Result<(), TestCaseError> {
    let (sequence, key) = match (use_pending, model.pending) {
        (true, Some(pending)) => (pending.sequence, pending.key),
        _ => (model.sequence_for(sequence_pick), key(key_pick)),
    };
    let result = journal.begin_save(sequence, key, Instant::now());
    match model.pending {
        None => {
            prop_assert_eq!(result, Err(JournalFault::InvalidSequence));
            model.close();
        }
        Some(pending) if pending.saved || pending.sequence != sequence => {
            prop_assert_eq!(result, Err(JournalFault::InvalidSequence));
            model.close();
        }
        Some(pending) if pending.key != key => {
            prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
            model.close();
        }
        Some(pending) => {
            prop_assert_eq!(result, Ok(()));
            model.pending = Some(Pending {
                saved: true,
                ..pending
            });
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn apply_commit(
    journal: &mut M3ReceiptJournal,
    model: &mut Model,
    use_pending: bool,
    sequence_pick: u8,
    key_pick: u8,
    revision_step: u8,
    identity: u8,
    on_owner: bool,
    receipt: Vec<u8>,
) -> Result<(), TestCaseError> {
    let (sequence, key) = match (use_pending, model.pending) {
        (true, Some(pending)) => (pending.sequence, pending.key),
        _ => (model.sequence_for(sequence_pick), key(key_pick)),
    };
    let revision = model.current_revision() + u64::from(revision_step);
    let (world, epoch) = match identity {
        1 => (OTHER_WORLD, EPOCH),
        2 => (WORLD, OTHER_EPOCH),
        3 => (Uuid::nil(), EPOCH),
        _ => (WORLD, EPOCH),
    };
    let result = journal.commit_pending_with_clock(
        world,
        epoch,
        sequence,
        key,
        revision,
        &receipt,
        on_owner,
        Instant::now,
    );
    let expected_failure = if !on_owner {
        Some(JournalFault::OffOwnerThread)
    } else if world != WORLD {
        Some(JournalFault::WorldIdentityMismatch)
    } else if epoch != EPOCH {
        Some(JournalFault::StaleEpoch)
    } else {
        match model.pending {
            None => Some(JournalFault::InvalidSequence),
            Some(pending) if pending.sequence != sequence || pending.key != key => {
                Some(JournalFault::IdempotencyKeyMismatch)
            }
            Some(pending) if !pending.saved => Some(JournalFault::SaveNotBegun),
            Some(_) if revision <= model.current_revision() => Some(JournalFault::RevisionMismatch),
            Some(_) => None,
        }
    };
    match expected_failure {
        Some(fault) => {
            prop_assert_eq!(result.map(|_| ()), Err(fault));
            model.close();
        }
        None => {
            let meta = result.expect("valid commit must succeed");
            prop_assert_eq!(meta.sequence, sequence);
            prop_assert_eq!(meta.revision, revision);
            model.committed.insert(
                sequence,
                Committed {
                    key,
                    revision,
                    receipt,
                },
            );
            model.pending = None;
        }
    }
    Ok(())
}

fn apply_lookup(
    journal: &M3ReceiptJournal,
    model: &Model,
    sequence_pick: u8,
    key_pick: u8,
) -> Result<(), TestCaseError> {
    let sequence = model.sequence_for(sequence_pick);
    let key = key(key_pick);
    let result = journal.lookup_committed(WORLD, EPOCH, sequence, key);
    if journal.quarantined {
        prop_assert_eq!(result, Err(JournalFault::JournalCorrupted));
        return Ok(());
    }
    if sequence == 0 {
        prop_assert_eq!(result, Err(JournalFault::InvalidSequence));
        return Ok(());
    }
    if let Some(pending) = model.pending {
        if pending.sequence == sequence && pending.key == key {
            prop_assert_eq!(result, Ok(JournalLookup::InFlight { sequence }));
            return Ok(());
        }
        if pending.sequence == sequence || pending.key == key {
            prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
            return Ok(());
        }
    }
    let retained_by_key = journal
        .retained
        .iter()
        .find(|entry| entry.idempotency_key == key)
        .map(|entry| entry.sequence);
    if let Some(mapped) = retained_by_key {
        if mapped != sequence {
            prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
        } else {
            let truth = model
                .committed
                .get(&sequence)
                .expect("retained is committed");
            prop_assert_eq!(
                result,
                Ok(JournalLookup::RetainedReceipt {
                    sequence,
                    revision: truth.revision,
                    receipt_bytes: truth.receipt.clone(),
                })
            );
        }
    } else if journal
        .retained
        .iter()
        .any(|entry| entry.sequence == sequence)
    {
        prop_assert_eq!(result, Err(JournalFault::IdempotencyKeyMismatch));
    } else if sequence <= model.high_water() {
        prop_assert_eq!(
            result,
            Ok(JournalLookup::AlreadyCommitted {
                sequence,
                current_revision: model.current_revision(),
                snapshot_refresh_required: true,
            })
        );
    } else {
        prop_assert_eq!(result, Ok(JournalLookup::NotCommittedYet));
    }
    Ok(())
}

fn run(ops: Vec<Op>) -> Result<(), TestCaseError> {
    let directory = TestDirectory::new("m3-journal-model");
    let mut journal = M3ReceiptJournal::with_limits(
        directory.path(),
        WORLD,
        EPOCH,
        M3_TRANSACTION_PROTOCOL_VERSION,
        TEST_RETAINED_RECORDS,
        TEST_JOURNAL_BYTES,
    )
    .expect("test journal opens");
    let mut model = Model::default();

    for op in ops {
        // Once the journal is closed, every mutation must fail closed; the model
        // only decides outcomes while the journal is open.
        let was_closed = !journal.admission_open || journal.quarantined;
        let is_mutation = !matches!(op, Op::Lookup { .. });
        match op {
            Op::Admit {
                sequence_pick,
                key_pick,
                on_owner,
            } => {
                if was_closed {
                    let result = journal.admit_or_replay_with_clock(
                        request(
                            model.high_water() + 1,
                            key(key_pick),
                            on_owner,
                            Instant::now(),
                        ),
                        |_| true,
                        Instant::now,
                    );
                    prop_assert_eq!(result.map(|_| ()), Err(JournalFault::AdmissionClosed));
                } else {
                    apply_admit(&mut journal, &mut model, sequence_pick, key_pick, on_owner)?;
                }
            }
            Op::BeginSave {
                use_pending,
                sequence_pick,
                key_pick,
            } => {
                if was_closed {
                    prop_assert_eq!(
                        journal.begin_save(1, key(key_pick), Instant::now()),
                        Err(JournalFault::AdmissionClosed)
                    );
                } else {
                    apply_begin_save(
                        &mut journal,
                        &mut model,
                        use_pending,
                        sequence_pick,
                        key_pick,
                    )?;
                }
            }
            Op::Commit {
                use_pending,
                sequence_pick,
                key_pick,
                revision_step,
                identity,
                on_owner,
                receipt,
            } => {
                if was_closed {
                    let result = journal.commit_pending_with_clock(
                        WORLD,
                        EPOCH,
                        1,
                        key(key_pick),
                        1,
                        &receipt,
                        on_owner,
                        Instant::now,
                    );
                    prop_assert_eq!(result.map(|_| ()), Err(JournalFault::AdmissionClosed));
                } else {
                    apply_commit(
                        &mut journal,
                        &mut model,
                        use_pending,
                        sequence_pick,
                        key_pick,
                        revision_step,
                        identity,
                        on_owner,
                        receipt,
                    )?;
                }
            }
            Op::Lookup {
                sequence_pick,
                key_pick,
            } => apply_lookup(&journal, &model, sequence_pick, key_pick)?,
            Op::Close { quarantine } => {
                journal.close_admission(quarantine);
                model.close();
            }
        }
        if is_mutation && was_closed {
            prop_assert!(!journal.admission_open);
        }
        check_structure(&journal, &model)?;
    }
    Ok(())
}

/// `RS_FABRIC_W06_PROPTEST_CASES` raises the case count for long local or CI soak runs.
fn cases(default: u32) -> u32 {
    std::env::var("RS_FABRIC_W06_PROPTEST_CASES")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(default)
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(cases(96)))]

    #[test]
    fn journal_admission_matches_reference_model_under_eviction_and_faults(
        ops in prop::collection::vec(op(), 1..120),
    ) {
        run(ops)?;
    }
}

/// Deterministic companion to the random model: sequential commits under the same byte
/// budget must evict and compact, and the retained replays must still be exact.
#[test]
fn sequential_commits_under_byte_pressure_evict_compact_and_keep_exact_replay() {
    let directory = TestDirectory::new("m3-journal-compaction-replay");
    let mut journal = M3ReceiptJournal::with_limits(
        directory.path(),
        WORLD,
        EPOCH,
        M3_TRANSACTION_PROTOCOL_VERSION,
        TEST_RETAINED_RECORDS,
        TEST_JOURNAL_BYTES,
    )
    .expect("test journal opens");
    let now = Instant::now();
    let mut committed = Vec::new();
    for sequence in 1..=12_u64 {
        let key = Uuid::from_u128(0x1000 + u128::from(sequence));
        let receipt = vec![sequence as u8; 40 + sequence as usize];
        let admission = journal
            .admit_or_replay_with_clock(request(sequence, key, true, now), |_| true, || now)
            .expect("admission");
        assert!(
            matches!(admission, JournalAdmission::Reserved { .. }),
            "{admission:?}"
        );
        journal.begin_save(sequence, key, now).expect("save begins");
        journal
            .commit_pending_with_clock(
                WORLD,
                EPOCH,
                sequence,
                key,
                sequence,
                &receipt,
                true,
                || now,
            )
            .expect("commit");
        committed.push((sequence, key, receipt));
    }

    let summary = journal.summary();
    assert!(
        summary.evicted_records > 0,
        "byte budget must evict: {summary:?}"
    );
    assert!(
        summary.compactions > 0,
        "eviction must compact in place: {summary:?}"
    );
    assert!(summary.physical_bytes <= TEST_JOURNAL_BYTES);
    assert_eq!(summary.committed_high_water, 12);

    for (sequence, key, receipt) in committed.iter().rev().take(TEST_RETAINED_RECORDS) {
        match journal
            .lookup_committed(WORLD, EPOCH, *sequence, *key)
            .expect("lookup")
        {
            JournalLookup::RetainedReceipt {
                sequence: found,
                receipt_bytes,
                ..
            } => {
                assert_eq!(found, *sequence);
                assert_eq!(
                    &receipt_bytes, receipt,
                    "replay after compaction must be exact"
                );
            }
            other => panic!("retained receipt expected for sequence {sequence}, got {other:?}"),
        }
    }
}
