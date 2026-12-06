//! Deterministic fault-injection matrix for the M3 epoch receipt journal (test builds only).
//!
//! Every OS call at a durability cut point (`JournalCut`) can be forced to fail with ENOSPC,
//! EIO, EACCES, a short transfer, or a crash. Each case then checks the fail-closed contract:
//!
//! - a failed append or compaction is never reported committed;
//! - the previously committed high-water and revision are unchanged, and bytes that were
//!   durable before the fault are still present and identical on disk;
//! - a fault that leaves a complete frame behind never yields a torn frame, and the independent
//!   frame scanner accepts only whole, checksummed records that match what was committed;
//! - the on-disk file and every write stay within `MAX_RECEIPT_JOURNAL_BYTES`-style caps,
//!   including during compaction;
//! - corrupted, truncated, or oversized bytes are rejected without a panic.
//!
//! The randomized sequence test uses a fixed seed set for CI. The longer run is gated by
//! `RS_FABRIC_W02_JOURNAL_FAULT_SECONDS` and runs seeds until that many seconds have elapsed.

use std::{
    cell::RefCell,
    fs::{self, OpenOptions},
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

use sha2::{Digest, Sha256};
use uuid::Uuid;

use super::{
    InjectedFault, JournalAdmission, JournalCut, JournalFault, JournalLookup, M3ReceiptJournal,
    M3ReceiptJournalRequest, M3ReceiptJournalSummary, CROSS_LANGUAGE_CALLBACK_DEADLINE,
    JOURNAL_MAGIC, M3_TRANSACTION_PROTOCOL_VERSION, MAX_ENCODED_TRANSACTION_BYTES,
    MAX_JOURNAL_RESERVATION_BYTES, MAX_RECEIPT_JOURNAL_BYTES, RECORD_FRAMING_BYTES,
    RECORD_HEADER_BYTES, RECORD_TRAILER_BYTES, TICK_PERMIT_DEADLINE,
};
use crate::test_support::TestDirectory;

// ---------------------------------------------------------------------------
// Fault plan: one armed cut point, consumed one-shot, plus extent tracking.
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct Armed {
    pub(super) cut: JournalCut,
    pub(super) fault: InjectedFault,
    /// Number of matching cut hits to let pass before the fault fires.
    pub(super) skip: u32,
}

#[derive(Default)]
struct Plan {
    armed: Option<Armed>,
    fired: u64,
    max_extent: u64,
}

thread_local! {
    static PLAN: RefCell<Plan> = RefCell::new(Plan::default());
}

/// Called by the journal at each cut point. Returns the fault once, at the armed hit.
pub(super) fn take_injection(cut: JournalCut) -> Option<InjectedFault> {
    PLAN.with(|plan| {
        let mut plan = plan.borrow_mut();
        let armed = plan.armed?;
        if armed.cut != cut {
            return None;
        }
        if armed.skip > 0 {
            plan.armed = Some(Armed {
                skip: armed.skip - 1,
                ..armed
            });
            return None;
        }
        plan.armed = None;
        plan.fired += 1;
        Some(armed.fault)
    })
}

/// Records the end offset of every write the journal issues, for cap accounting.
pub(super) fn record_extent(end: u64) {
    PLAN.with(|plan| {
        let mut plan = plan.borrow_mut();
        plan.max_extent = plan.max_extent.max(end);
    });
}

/// Arms (or disarms, with `None`) the plan and resets the fired counter. Extent tracking persists.
fn set_plan(armed: Option<Armed>) {
    PLAN.with(|plan| {
        let mut plan = plan.borrow_mut();
        plan.armed = armed;
        plan.fired = 0;
    });
}

/// Disarms the plan and returns how many times the armed fault fired since `set_plan`.
fn take_fired() -> u64 {
    PLAN.with(|plan| {
        let mut plan = plan.borrow_mut();
        plan.armed = None;
        std::mem::take(&mut plan.fired)
    })
}

fn max_extent() -> u64 {
    PLAN.with(|plan| plan.borrow().max_extent)
}

fn reset_extent() {
    PLAN.with(|plan| plan.borrow_mut().max_extent = 0);
}

/// Clears the plan when a test ends, including by panic, so an armed fault never leaks.
struct PlanGuard;

impl Drop for PlanGuard {
    fn drop(&mut self) {
        set_plan(None);
        reset_extent();
    }
}

fn arm(cut: JournalCut, fault: InjectedFault, skip: u32) {
    set_plan(Some(Armed { cut, fault, skip }));
}

const ALL_FAULTS: [InjectedFault; 5] = [
    InjectedFault::Enospc,
    InjectedFault::Eio,
    InjectedFault::Eacces,
    InjectedFault::ShortWrite,
    InjectedFault::Crash,
];

const ALL_CUTS: [JournalCut; 10] = [
    JournalCut::Create,
    JournalCut::UnlinkEpochFile,
    JournalCut::AppendWrite,
    JournalCut::AppendSync,
    JournalCut::ReplayRead,
    JournalCut::CompactRead,
    JournalCut::CompactWrite,
    JournalCut::CompactTruncate,
    JournalCut::CompactSync,
    JournalCut::CleanupUnlink,
];

/// A short transfer only has meaning where bytes move (writes and reads).
fn applicable(cut: JournalCut, fault: InjectedFault) -> bool {
    match fault {
        InjectedFault::ShortWrite => matches!(
            cut,
            JournalCut::AppendWrite
                | JournalCut::CompactWrite
                | JournalCut::ReplayRead
                | JournalCut::CompactRead
        ),
        _ => true,
    }
}

// ---------------------------------------------------------------------------
// Fixtures and helpers.
// ---------------------------------------------------------------------------

const BODY_LEN: usize = 1024;
const FRAME_LEN: u64 = (RECORD_FRAMING_BYTES + BODY_LEN) as u64;
/// Three frames plus the reservation: the fourth admission must evict and compact in place.
const COMPACTION_CAP: u64 = MAX_JOURNAL_RESERVATION_BYTES + 3 * FRAME_LEN;

fn world_id() -> Uuid {
    Uuid::from_u128(0x7700_0000_0000_0000_0000_0000_0000_0001)
}

fn epoch_id() -> Uuid {
    Uuid::from_u128(0xee00_0000_0000_0000_0000_0000_0000_0001)
}

fn key_for(sequence: u64) -> Uuid {
    Uuid::from_u128(0xce00_0000_0000_0000_0000_0000_0000_0000 | u128::from(sequence))
}

fn body_for(sequence: u64, len: usize) -> Vec<u8> {
    let mut body = vec![(sequence as u8).wrapping_mul(37).wrapping_add(11); len];
    let prefix = sequence.to_le_bytes();
    let copied = prefix.len().min(len);
    body[..copied].copy_from_slice(&prefix[..copied]);
    body
}

fn new_journal(directory: &Path, max_journal_bytes: u64) -> M3ReceiptJournal {
    M3ReceiptJournal::with_limits(
        directory,
        world_id(),
        epoch_id(),
        M3_TRANSACTION_PROTOCOL_VERSION,
        super::MAX_RETAINED_RECEIPT_RECORDS,
        max_journal_bytes,
    )
    .expect("test journal must open")
}

fn request<'a>(
    sequence: u64,
    key: Uuid,
    now: Instant,
    encoded: &'a [u8],
) -> M3ReceiptJournalRequest<'a> {
    M3ReceiptJournalRequest {
        protocol_version: M3_TRANSACTION_PROTOCOL_VERSION,
        world_id: world_id(),
        epoch: epoch_id(),
        sequence,
        idempotency_key: key,
        operation_count: 1,
        object_handles: &[],
        encoded_request: encoded,
        on_owner_thread: true,
        permit_deadline: now + TICK_PERMIT_DEADLINE,
        callback_deadline: now + CROSS_LANGUAGE_CALLBACK_DEADLINE,
    }
}

fn admit(
    journal: &mut M3ReceiptJournal,
    sequence: u64,
    now: Instant,
) -> Result<JournalAdmission, JournalFault> {
    journal.admit_or_replay_with_clock(
        request(sequence, key_for(sequence), now, b"request"),
        |_| true,
        || now,
    )
}

fn commit(
    journal: &mut M3ReceiptJournal,
    sequence: u64,
    body: &[u8],
    now: Instant,
) -> Result<(), JournalFault> {
    journal
        .commit_pending_with_clock(
            world_id(),
            epoch_id(),
            sequence,
            key_for(sequence),
            sequence,
            body,
            true,
            || now,
        )
        .map(|_| ())
}

/// Admits and commits one sequence. Panics if admission does not reserve the slot.
fn admit_and_commit(
    journal: &mut M3ReceiptJournal,
    sequence: u64,
    body: &[u8],
    now: Instant,
) -> Result<(), JournalFault> {
    match admit(journal, sequence, now) {
        Ok(JournalAdmission::Reserved {
            sequence: reserved, ..
        }) if reserved == sequence => commit(journal, sequence, body, now),
        other => panic!("expected a reservation for sequence {sequence}, got {other:?}"),
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct Committed {
    sequence: u64,
    body: Vec<u8>,
}

fn durable_prefix(journal: &mut M3ReceiptJournal, count: u64, now: Instant) -> Vec<Committed> {
    (1..=count)
        .map(|sequence| {
            let body = body_for(sequence, BODY_LEN);
            admit_and_commit(journal, sequence, &body, now)
                .expect("durable prefix commit must succeed without injection");
            Committed { sequence, body }
        })
        .collect()
}

/// A frame as the independent scanner reads it back from disk.
#[derive(Clone, Debug, Eq, PartialEq)]
struct Accepted {
    offset: usize,
    sequence: u64,
    revision: u64,
    key: Uuid,
    body: Vec<u8>,
}

/// Reads whole frames from the start of `bytes` and stops at the first frame that is torn,
/// oversized, mis-versioned, or fails its checksum. This is a second implementation of the
/// framing, not a call into the journal, so it can disagree with the journal's own verifier.
fn scan_frames(bytes: &[u8]) -> Vec<Accepted> {
    let mut accepted = Vec::new();
    let mut offset = 0_usize;
    while offset + RECORD_FRAMING_BYTES <= bytes.len() {
        let rest = &bytes[offset..];
        if rest[0..8] != JOURNAL_MAGIC[..] {
            break;
        }
        let protocol = u32::from_le_bytes(rest[8..12].try_into().unwrap());
        let body_len = u32::from_le_bytes(rest[12..16].try_into().unwrap()) as usize;
        if body_len > MAX_ENCODED_TRANSACTION_BYTES {
            break;
        }
        let total = RECORD_FRAMING_BYTES + body_len;
        if rest.len() < total {
            break;
        }
        let frame = &rest[..total];
        let payload_end = total - RECORD_TRAILER_BYTES;
        let stored: [u8; 32] = frame[payload_end..].try_into().unwrap();
        let computed: [u8; 32] = Sha256::digest(&frame[..payload_end]).into();
        if stored != computed {
            break;
        }
        let frame_world = Uuid::from_bytes(frame[16..32].try_into().unwrap());
        let frame_epoch = Uuid::from_bytes(frame[32..48].try_into().unwrap());
        if protocol != M3_TRANSACTION_PROTOCOL_VERSION
            || frame_world != world_id()
            || frame_epoch != epoch_id()
        {
            break;
        }
        accepted.push(Accepted {
            offset,
            key: Uuid::from_bytes(frame[48..64].try_into().unwrap()),
            sequence: u64::from_le_bytes(frame[64..72].try_into().unwrap()),
            revision: u64::from_le_bytes(frame[72..80].try_into().unwrap()),
            body: frame[RECORD_HEADER_BYTES..payload_end].to_vec(),
        });
        offset += total;
    }
    accepted
}

fn journal_path(journal: &M3ReceiptJournal) -> PathBuf {
    journal
        .journal_path
        .clone()
        .expect("test journal keeps its epoch file until cleanup")
}

fn files_in(directory: &Path) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = fs::read_dir(directory)
        .expect("test directory must be readable")
        .map(|entry| entry.expect("directory entry").path())
        .collect();
    files.sort();
    files
}

/// Fail-closed contract after a failed append or compaction: nothing new is reported, the
/// committed high-water and revision are unchanged, and any lookup that still answers returns
/// exactly the bytes that were durable before the fault.
fn assert_fail_closed(
    journal: &mut M3ReceiptJournal,
    durable: &[Committed],
    before: M3ReceiptJournalSummary,
    now: Instant,
) {
    let summary = journal.summary();
    assert_eq!(summary.committed_high_water, before.committed_high_water);
    assert_eq!(summary.current_revision, before.current_revision);
    assert!(
        summary.quarantined,
        "a failed mutation must quarantine the epoch"
    );
    assert!(
        !summary.admission_open,
        "a failed mutation must close admission"
    );
    for committed in durable {
        match journal.lookup_committed(
            world_id(),
            epoch_id(),
            committed.sequence,
            key_for(committed.sequence),
        ) {
            Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) => {
                assert_eq!(
                    receipt_bytes, committed.body,
                    "retained bytes must be exact"
                );
            }
            Ok(JournalLookup::AlreadyCommitted { .. }) | Err(_) => {}
            other => panic!("unexpected lookup after fault: {other:?}"),
        }
    }
    assert_eq!(
        admit(journal, before.committed_high_water + 1, now),
        Err(JournalFault::AdmissionClosed),
        "a quarantined epoch must not admit another mutation"
    );
}

// ---------------------------------------------------------------------------
// Matrix cases, one per cut point family.
// ---------------------------------------------------------------------------

fn create_case(fault: InjectedFault) {
    let dir = TestDirectory::new(&format!("m3-journal-fault-create-{fault:?}").to_lowercase());
    set_plan(Some(Armed {
        cut: JournalCut::Create,
        fault,
        skip: 0,
    }));
    let result = M3ReceiptJournal::with_limits(
        dir.path(),
        world_id(),
        epoch_id(),
        M3_TRANSACTION_PROTOCOL_VERSION,
        super::MAX_RETAINED_RECEIPT_RECORDS,
        MAX_RECEIPT_JOURNAL_BYTES,
    );
    assert_eq!(take_fired(), 1, "Create cut must be reached");
    assert_eq!(result.err(), Some(JournalFault::IoFailure));

    let leftovers = files_in(dir.path());
    if fault == InjectedFault::Crash {
        assert_eq!(
            leftovers.len(),
            1,
            "a crash after create leaves the epoch file behind"
        );
    } else {
        assert!(leftovers.is_empty(), "a failed create must leave no file");
    }
    // Reopen: a new epoch uses a fresh name, never reads the leftover, and starts empty.
    let fresh = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    assert_eq!(fresh.summary().committed_high_water, 0);
    assert_eq!(
        fresh.lookup_committed(world_id(), epoch_id(), 1, key_for(1)),
        Ok(JournalLookup::NotCommittedYet)
    );
}

fn unlink_case(fault: InjectedFault) {
    let dir = TestDirectory::new(&format!("m3-journal-fault-unlink-{fault:?}").to_lowercase());
    set_plan(Some(Armed {
        cut: JournalCut::UnlinkEpochFile,
        fault,
        skip: 0,
    }));
    let result = M3ReceiptJournal::new_epoch_in_directory(
        dir.path(),
        world_id(),
        epoch_id(),
        M3_TRANSACTION_PROTOCOL_VERSION,
    );
    assert_eq!(take_fired(), 1, "UnlinkEpochFile cut must be reached");
    assert_eq!(result.err(), Some(JournalFault::IoFailure));
    // The failed epoch drops and cleans its own file. A crash in the same window is observed by
    // the same drop path here; the leftover-after-crash shape is covered by `cleanup_case`.
    assert!(files_in(dir.path()).is_empty());
}

fn append_case(cut: JournalCut, fault: InjectedFault) {
    let dir = TestDirectory::new(&format!("m3-journal-fault-{cut:?}-{fault:?}").to_lowercase());
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 3, now);
    let path = journal_path(&journal);
    let before_bytes = fs::read(&path).unwrap();
    let before = journal.summary();

    let body4 = body_for(4, BODY_LEN);
    assert!(matches!(
        admit(&mut journal, 4, now),
        Ok(JournalAdmission::Reserved { sequence: 4, .. })
    ));
    set_plan(Some(Armed {
        cut,
        fault,
        skip: 0,
    }));
    let outcome = commit(&mut journal, 4, &body4, now);
    assert_eq!(take_fired(), 1, "{cut:?} cut must be reached");
    assert_eq!(
        outcome,
        Err(JournalFault::IoFailure),
        "a failed append must not be reported committed"
    );
    assert_fail_closed(&mut journal, &durable, before, now);

    // Previously durable bytes are untouched, and the file never grows past the cap.
    let after_bytes = fs::read(&path).unwrap();
    assert_eq!(
        &after_bytes[..before_bytes.len()],
        &before_bytes[..],
        "durable prefix must be byte-identical after the fault"
    );
    assert!(after_bytes.len() as u64 <= MAX_RECEIPT_JOURNAL_BYTES);
    assert!(max_extent() <= MAX_RECEIPT_JOURNAL_BYTES);

    // Frame 4 is the only one a fault can leave. It is complete only when the write finished and
    // only the sync failed. Every other shape is torn or absent and must not be accepted.
    let accepted = scan_frames(&after_bytes);
    let expected_frames = if cut == JournalCut::AppendSync { 4 } else { 3 };
    assert_eq!(
        accepted.len(),
        expected_frames,
        "scanner must accept exactly the whole frames"
    );
    for (index, frame) in accepted.iter().enumerate() {
        let sequence = index as u64 + 1;
        assert_eq!(frame.sequence, sequence);
        assert_eq!(frame.revision, sequence);
        assert_eq!(frame.key, key_for(sequence));
        assert_eq!(frame.body, body_for(sequence, BODY_LEN));
    }
    // Recovery is idempotent: a second scan of the same bytes gives the same result.
    assert_eq!(scan_frames(&after_bytes), accepted);

    if fault == InjectedFault::Crash {
        std::mem::forget(journal);
    } else {
        drop(journal);
    }
}

fn replay_admit_case(fault: InjectedFault) {
    let dir =
        TestDirectory::new(&format!("m3-journal-fault-replay-admit-{fault:?}").to_lowercase());
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 3, now);
    let path = journal_path(&journal);
    let before_bytes = fs::read(&path).unwrap();
    let before = journal.summary();

    set_plan(Some(Armed {
        cut: JournalCut::ReplayRead,
        fault,
        skip: 0,
    }));
    // Sequence 2 is retained, so this admission replays it from disk.
    let outcome = admit(&mut journal, 2, now);
    assert_eq!(take_fired(), 1, "ReplayRead cut must be reached");
    assert_eq!(outcome, Err(JournalFault::JournalCorrupted));
    assert_fail_closed(&mut journal, &durable, before, now);
    assert_eq!(
        fs::read(&path).unwrap(),
        before_bytes,
        "replay must never write"
    );
    drop(journal);
}

fn replay_lookup_case(fault: InjectedFault) {
    let dir =
        TestDirectory::new(&format!("m3-journal-fault-replay-lookup-{fault:?}").to_lowercase());
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 3, now);
    let before = journal.summary();

    set_plan(Some(Armed {
        cut: JournalCut::ReplayRead,
        fault,
        skip: 0,
    }));
    let outcome = journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2));
    assert_eq!(take_fired(), 1, "ReplayRead cut must be reached");
    assert_eq!(outcome, Err(JournalFault::JournalCorrupted));
    // Lookups are read-only: a failed read does not quarantine the epoch...
    let summary = journal.summary();
    assert!(summary.admission_open && !summary.quarantined);
    assert_eq!(summary.committed_high_water, before.committed_high_water);
    assert_eq!(summary.current_revision, before.current_revision);
    // ...and a transient fault is not sticky: the retry returns the exact durable bytes.
    match journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)) {
        Ok(JournalLookup::RetainedReceipt {
            sequence,
            revision,
            receipt_bytes,
        }) => {
            assert_eq!((sequence, revision), (2, 2));
            assert_eq!(receipt_bytes, durable[1].body);
        }
        other => panic!("retry after a transient read fault must be exact: {other:?}"),
    }
    drop(journal);
}

fn compaction_case(cut: JournalCut, fault: InjectedFault, skip: u32) {
    let dir =
        TestDirectory::new(&format!("m3-journal-fault-{cut:?}-{fault:?}-{skip}").to_lowercase());
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), COMPACTION_CAP);
    let durable = durable_prefix(&mut journal, 4, now);
    let path = journal_path(&journal);
    let before = journal.summary();
    assert_eq!(before.physical_bytes, 4 * FRAME_LEN);
    assert_eq!(before.compactions, 0);

    set_plan(Some(Armed { cut, fault, skip }));
    // Admitting sequence 5 evicts sequence 1 and compacts the three retained frames in place.
    let outcome = admit(&mut journal, 5, now);
    assert_eq!(take_fired(), 1, "{cut:?} cut must be reached");
    let expected = if cut == JournalCut::CompactRead {
        JournalFault::JournalCorrupted
    } else {
        JournalFault::IoFailure
    };
    assert_eq!(outcome, Err(expected));
    assert_fail_closed(&mut journal, &durable, before, now);

    assert!(
        max_extent() <= COMPACTION_CAP,
        "a compaction write exceeded the cap"
    );
    let on_disk = fs::read(&path).unwrap();
    assert!(on_disk.len() as u64 <= COMPACTION_CAP);
    // Compaction may leave moved or torn frames, but the scanner may only accept whole frames
    // whose sequence and bytes were durably committed. Sequence 5 was never written.
    for frame in scan_frames(&on_disk) {
        let committed = durable
            .iter()
            .find(|c| c.sequence == frame.sequence)
            .unwrap_or_else(|| panic!("scanner accepted an uncommitted frame: {frame:?}"));
        assert_eq!(frame.body, committed.body);
        assert_eq!(frame.revision, committed.sequence);
    }
    if fault == InjectedFault::Crash {
        std::mem::forget(journal);
    } else {
        drop(journal);
    }
}

fn cleanup_case(fault: InjectedFault) {
    let dir = TestDirectory::new(&format!("m3-journal-fault-cleanup-{fault:?}").to_lowercase());
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let _durable = durable_prefix(&mut journal, 1, now);
    let path = journal_path(&journal);
    let before = journal.summary();

    set_plan(Some(Armed {
        cut: JournalCut::CleanupUnlink,
        fault,
        skip: 0,
    }));
    journal.cleanup_files();
    assert_eq!(take_fired(), 1, "CleanupUnlink cut must be reached");
    // The journal releases its handle and forgets the path, so a failed unlink is not retried.
    // The leftover file is never read by any later epoch, which is what this case checks.
    assert!(
        path.exists(),
        "the injected unlink failure must leave the file"
    );
    assert_eq!(
        journal.summary().committed_high_water,
        before.committed_high_water
    );
    assert!(
        !journal.summary().quarantined,
        "cleanup must not change admission"
    );
    assert_eq!(
        journal.lookup_committed(world_id(), epoch_id(), 1, key_for(1)),
        Err(JournalFault::IoFailure),
        "after cleanup the handle is gone, so reads fail closed"
    );

    let fresh = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    assert_eq!(fresh.summary().committed_high_water, 0);
    assert_eq!(
        fresh.lookup_committed(world_id(), epoch_id(), 1, key_for(1)),
        Ok(JournalLookup::NotCommittedYet)
    );
    drop(fresh);
    if fault == InjectedFault::Crash {
        std::mem::forget(journal);
    } else {
        drop(journal);
    }
}

// ---------------------------------------------------------------------------
// Tests.
// ---------------------------------------------------------------------------

#[test]
fn fault_matrix_journal_cut_points_fail_closed_for_every_fault() {
    let _guard = PlanGuard;
    let mut cases = 0_usize;
    for cut in ALL_CUTS {
        for fault in ALL_FAULTS {
            if !applicable(cut, fault) {
                continue;
            }
            match cut {
                JournalCut::Create => create_case(fault),
                JournalCut::UnlinkEpochFile => {
                    // Non-unix builds keep the epoch file for the handle's lifetime; there is no unlink cut.
                    if cfg!(unix) {
                        unlink_case(fault);
                    } else {
                        continue;
                    }
                }
                JournalCut::AppendWrite | JournalCut::AppendSync => append_case(cut, fault),
                JournalCut::ReplayRead => {
                    replay_admit_case(fault);
                    replay_lookup_case(fault);
                }
                JournalCut::CompactRead | JournalCut::CompactWrite => {
                    // Skip 1 moves the first frame and fails on the second, leaving partially moved state.
                    compaction_case(cut, fault, 0);
                    compaction_case(cut, fault, 1);
                }
                JournalCut::CompactTruncate | JournalCut::CompactSync => {
                    compaction_case(cut, fault, 0)
                }
                JournalCut::CleanupUnlink => cleanup_case(fault),
            }
            cases += 1;
            reset_extent();
        }
    }
    // 40 non-short-transfer pairs plus 4 short-transfer pairs; non-unix has no unlink cut.
    let expected = if cfg!(unix) { 44 } else { 40 };
    assert_eq!(
        cases, expected,
        "every applicable (cut, fault) pair must run"
    );
    eprintln!("journal fault matrix: {cases} (cut, fault) pairs passed");
}

#[test]
fn post_sync_deadline_frame_is_durable_but_not_reported_committed() {
    let _guard = PlanGuard;
    let dir = TestDirectory::new("m3-journal-post-sync-deadline");
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 3, now);
    let path = journal_path(&journal);
    let before = journal.summary();
    assert!(matches!(
        admit(&mut journal, 4, now),
        Ok(JournalAdmission::Reserved { sequence: 4, .. })
    ));

    // The first clock read precedes the write. The second, after sync, is past the deadline.
    let mut reads = 0_u32;
    let late = || {
        reads += 1;
        if reads == 1 {
            now
        } else {
            now + CROSS_LANGUAGE_CALLBACK_DEADLINE + Duration::from_millis(1)
        }
    };
    let outcome = journal.commit_pending_with_clock(
        world_id(),
        epoch_id(),
        4,
        key_for(4),
        4,
        &body_for(4, BODY_LEN),
        true,
        late,
    );
    assert_eq!(outcome, Err(JournalFault::DeadlineExpired));
    assert_eq!(
        journal.summary().committed_high_water,
        before.committed_high_water
    );
    assert!(journal.summary().quarantined);
    // The frame reached disk, so it is whole, but nothing reported it committed.
    let accepted = scan_frames(&fs::read(&path).unwrap());
    assert_eq!(accepted.len(), 4);
    assert_eq!(accepted[3].body, body_for(4, BODY_LEN));
    assert_fail_closed(&mut journal, &durable, before, now);
}

#[test]
fn corrupted_committed_frames_are_rejected_at_every_byte_without_panic() {
    let _guard = PlanGuard;
    let dir = TestDirectory::new("m3-journal-corrupt-every-byte");
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 2, now);
    let path = journal_path(&journal);
    let original = fs::read(&path).unwrap();
    let second_offset = FRAME_LEN as usize;

    for index in 0..FRAME_LEN as usize {
        let mut mutated = original.clone();
        mutated[second_offset + index] ^= 0xa5;
        fs::write(&path, &mutated).unwrap();
        assert_eq!(
            journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
            Err(JournalFault::JournalCorrupted),
            "flip at frame byte {index} must be rejected"
        );
        // Corruption in one frame never leaks into a neighbor.
        match journal.lookup_committed(world_id(), epoch_id(), 1, key_for(1)) {
            Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) => {
                assert_eq!(receipt_bytes, durable[0].body);
            }
            other => panic!("unrelated frame must stay exact: {other:?}"),
        }
    }
    fs::write(&path, &original).unwrap();
    assert!(matches!(
        journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
        Ok(JournalLookup::RetainedReceipt { .. })
    ));
}

#[test]
fn truncated_oversized_and_bad_version_records_fail_closed() {
    let _guard = PlanGuard;
    let dir = TestDirectory::new("m3-journal-bad-records");
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 3, now);
    let path = journal_path(&journal);
    let original = fs::read(&path).unwrap();
    let second = FRAME_LEN as usize;

    // Oversized declared length: the header says u32::MAX, the stored entry says otherwise.
    let mut oversized = original.clone();
    oversized[second + 12..second + 16].copy_from_slice(&u32::MAX.to_le_bytes());
    fs::write(&path, &oversized).unwrap();
    assert_eq!(
        journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
        Err(JournalFault::JournalCorrupted)
    );

    // Bad version, with the trailer recomputed so only the version field is wrong.
    let mut bad_version = original.clone();
    bad_version[second + 8..second + 12].copy_from_slice(&762_u32.to_le_bytes());
    fs::write(&path, &bad_version).unwrap();
    assert_eq!(
        journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
        Err(JournalFault::JournalCorrupted)
    );

    // Truncated record: the file ends one byte inside sequence 2.
    OpenOptions::new()
        .write(true)
        .open(&path)
        .unwrap()
        .set_len(2 * FRAME_LEN - 1)
        .unwrap();
    assert_eq!(
        journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
        Err(JournalFault::JournalCorrupted)
    );
    // Sequence 1 is whole and still exact.
    assert!(matches!(
        journal.lookup_committed(world_id(), epoch_id(), 1, key_for(1)),
        Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) if receipt_bytes == durable[0].body
    ));
    drop(journal);
}

#[test]
fn garbage_tail_beyond_committed_end_is_never_read_and_is_overwritten() {
    let _guard = PlanGuard;
    let dir = TestDirectory::new("m3-journal-garbage-tail");
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    let durable = durable_prefix(&mut journal, 1, now);
    let path = journal_path(&journal);

    // Random-looking bytes past the committed end, including a fake frame magic and an oversized length.
    let mut tail = JOURNAL_MAGIC.to_vec();
    tail.extend_from_slice(&[0xff; 4096]);
    let mut file = OpenOptions::new().append(true).open(&path).unwrap();
    std::io::Write::write_all(&mut file, &tail).unwrap();
    drop(file);

    assert!(matches!(
        journal.lookup_committed(world_id(), epoch_id(), 1, key_for(1)),
        Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) if receipt_bytes == durable[0].body
    ));
    assert_eq!(scan_frames(&fs::read(&path).unwrap()).len(), 1);

    // The next commit writes over the garbage at the committed end, and it reads back exactly.
    admit_and_commit(&mut journal, 2, &body_for(2, BODY_LEN), now).unwrap();
    assert!(matches!(
        journal.lookup_committed(world_id(), epoch_id(), 2, key_for(2)),
        Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) if receipt_bytes == body_for(2, BODY_LEN)
    ));
    let on_disk = fs::read(&path).unwrap();
    assert_eq!(scan_frames(&on_disk).len(), 2);
    // The stale tail bytes beyond the new frame remain on disk, but the scanner stops at them.
    assert!(on_disk.len() as u64 >= 2 * FRAME_LEN);
    drop(journal);
}

#[test]
fn compaction_never_exceeds_the_real_sixty_four_mib_cap() {
    let _guard = PlanGuard;
    let dir = TestDirectory::new("m3-journal-real-cap-extent");
    let now = Instant::now();
    let mut journal = new_journal(dir.path(), MAX_RECEIPT_JOURNAL_BYTES);
    reset_extent();
    for sequence in 1..=70_u64 {
        let body = body_for(sequence, MAX_ENCODED_TRANSACTION_BYTES);
        admit_and_commit(&mut journal, sequence, &body, now).unwrap();
        let summary = journal.summary();
        assert!(summary.physical_bytes <= MAX_RECEIPT_JOURNAL_BYTES);
        assert!(max_extent() <= MAX_RECEIPT_JOURNAL_BYTES);
        assert!(fs::metadata(journal_path(&journal)).unwrap().len() <= MAX_RECEIPT_JOURNAL_BYTES);
    }
    let summary = journal.summary();
    assert!(
        summary.compactions >= 1,
        "70 MiB of commits must compact at least once"
    );
    assert!(summary.evicted_records >= 1);
    assert_eq!(summary.committed_high_water, 70);
    drop(journal);
}

/// Deterministic randomized sequence: admissions, commits, replays, and crash-like faults in
/// random order, checked after every step against a reference model.
/// Checks that the epoch file holds only whole frames of committed receipts, or the one
/// in-flight frame that a sync fault may leave complete.
fn check_epoch_file(path: &Path, committed: &[Committed], in_flight: Option<&Committed>) {
    for frame in scan_frames(&fs::read(path).unwrap()) {
        let known = committed
            .iter()
            .find(|c| c.sequence == frame.sequence)
            .map(|c| c.body.clone())
            .or_else(|| {
                in_flight
                    .filter(|c| c.sequence == frame.sequence)
                    .map(|c| c.body.clone())
            });
        assert_eq!(
            known.as_deref(),
            Some(frame.body.as_slice()),
            "disk frame {frame:?} was not a committed or in-flight receipt"
        );
    }
}

/// Runs random operations against one directory. A quarantine ends an epoch like a crash:
/// the test checks the file, then opens a fresh epoch and continues against an empty model.
/// Returns (faults armed, faults fired, epochs ended by quarantine, steps actually executed).
fn random_sequence(seed: u64, steps: usize) -> (u64, u64, u64, u64) {
    let dir = TestDirectory::new(&format!("m3-journal-fault-random-{seed}").to_lowercase());
    let now = Instant::now();
    let mut rng = SplitMix64(seed);
    let mut journal = new_journal(dir.path(), COMPACTION_CAP);
    let mut path = journal_path(&journal);
    let mut committed: Vec<Committed> = Vec::new();
    let mut in_flight: Option<Committed> = None;
    let mut faults_fired = 0_u64;
    let mut faults_armed = 0_u64;
    let mut restarts = 0_u64;
    let mut executed = 0_u64;

    const COMMIT_CUTS: [JournalCut; 6] = [
        JournalCut::AppendWrite,
        JournalCut::AppendSync,
        JournalCut::CompactRead,
        JournalCut::CompactWrite,
        JournalCut::CompactTruncate,
        JournalCut::CompactSync,
    ];

    for _step in 0..steps {
        if journal.summary().quarantined {
            // The epoch is over. Check what it left on disk, then reopen as a restart would.
            check_epoch_file(&path, &committed, in_flight.as_ref());
            restarts += 1;
            let ended = std::mem::replace(&mut journal, new_journal(dir.path(), COMPACTION_CAP));
            drop(ended);
            path = journal_path(&journal);
            committed.clear();
            in_flight = None;
        }
        executed += 1;
        let next = committed.last().map_or(1, |c| c.sequence + 1);
        match rng.below(10) {
            0..=5 => {
                let len = 8 + rng.below(BODY_LEN as u64 - 7) as usize;
                let body = random_body(next, len, rng.next());
                let fire = rng.below(3) == 0;
                if fire {
                    faults_armed += 1;
                    let cut = COMMIT_CUTS[rng.below(COMMIT_CUTS.len() as u64) as usize];
                    let fault = ALL_FAULTS[rng.below(ALL_FAULTS.len() as u64) as usize];
                    arm(cut, fault, rng.below(3) as u32);
                }
                let outcome = match admit(&mut journal, next, now) {
                    Ok(JournalAdmission::Reserved { sequence, .. }) if sequence == next => {
                        commit(&mut journal, next, &body, now)
                    }
                    Err(_) => Err(JournalFault::IoFailure),
                    other => panic!("admission must reserve or fail, got {other:?}"),
                };
                let fired = take_fired();
                if fired == 1 {
                    faults_fired += 1;
                    assert!(
                        outcome.is_err(),
                        "a fault at a commit cut must not report success"
                    );
                }
                match outcome {
                    Ok(()) => committed.push(Committed {
                        sequence: next,
                        body,
                    }),
                    Err(_) => {
                        in_flight = Some(Committed {
                            sequence: next,
                            body,
                        })
                    }
                }
            }
            6..=8 => {
                if committed.is_empty() {
                    continue;
                }
                let index = rng.below(committed.len() as u64) as usize;
                let target = committed[index].clone();
                let fire = rng.below(3) == 0;
                if fire {
                    faults_armed += 1;
                    arm(JournalCut::ReplayRead, ALL_FAULTS[rng.below(5) as usize], 0);
                }
                let replay = admit(&mut journal, target.sequence, now);
                let lookup = journal.lookup_committed(
                    world_id(),
                    epoch_id(),
                    target.sequence,
                    key_for(target.sequence),
                );
                let fired = take_fired();
                if fired == 1 {
                    faults_fired += 1;
                }
                let replay_failed = replay.is_err();
                let lookup_failed = lookup.is_err();
                match replay {
                    Ok(JournalAdmission::ReplayCommittedReceipt { receipt_bytes, .. }) => {
                        assert_eq!(receipt_bytes, target.body, "replay must return exact bytes");
                    }
                    Ok(JournalAdmission::AlreadyCommitted { .. }) | Err(_) => {}
                    other => panic!("unexpected replay outcome: {other:?}"),
                }
                match lookup {
                    Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) => {
                        assert_eq!(receipt_bytes, target.body, "lookup must return exact bytes");
                    }
                    Ok(JournalLookup::AlreadyCommitted { .. }) | Err(_) => {}
                    other => panic!("unexpected lookup outcome: {other:?}"),
                }
                if fired == 1 {
                    assert!(
                        replay_failed || lookup_failed,
                        "an armed read fault must surface as an error"
                    );
                }
            }
            _ => {
                let probe = journal.lookup_committed(world_id(), epoch_id(), next, key_for(next));
                assert!(
                    matches!(
                        probe,
                        Ok(JournalLookup::NotCommittedYet) | Err(JournalFault::JournalCorrupted)
                    ) || journal.summary().quarantined,
                    "a future sequence must not appear committed: {probe:?}"
                );
            }
        }

        let summary = journal.summary();
        if !summary.quarantined {
            let high_water = committed.last().map_or(0, |c| c.sequence);
            assert_eq!(summary.committed_high_water, high_water);
        }
        assert!(
            summary.physical_bytes <= COMPACTION_CAP,
            "physical bytes exceed the cap"
        );
        assert!(max_extent() <= COMPACTION_CAP, "a write exceeded the cap");
        assert!(fs::metadata(&path).unwrap().len() <= COMPACTION_CAP);
    }

    check_epoch_file(&path, &committed, in_flight.as_ref());
    drop(journal);
    take_fired();
    (faults_armed, faults_fired, restarts, executed)
}

fn random_body(sequence: u64, len: usize, salt: u64) -> Vec<u8> {
    let mut stream = SplitMix64(salt ^ sequence.wrapping_mul(0x9e37_79b9_7f4a_7c15));
    let mut body = Vec::with_capacity(len);
    while body.len() < len {
        body.push(stream.next() as u8);
    }
    let prefix = sequence.to_le_bytes();
    let copied = prefix.len().min(len);
    body[..copied].copy_from_slice(&prefix[..copied]);
    body
}

#[derive(Clone, Copy)]
struct SplitMix64(u64);

impl SplitMix64 {
    fn next(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        z ^ (z >> 31)
    }

    fn below(&mut self, bound: u64) -> u64 {
        self.next() % bound
    }
}

const CI_SEEDS: std::ops::RangeInclusive<u64> = 1..=12;
const CI_STEPS: usize = 160;

#[test]
fn randomized_sequences_with_fixed_seeds_hold_the_contract() {
    let _guard = PlanGuard;
    let mut total_armed = 0;
    let mut total_fired = 0;
    let mut total_restarts = 0;
    let mut total_steps = 0;
    for seed in CI_SEEDS {
        reset_extent();
        let (armed, fired, restarts, executed) = random_sequence(seed, CI_STEPS);
        total_armed += armed;
        total_fired += fired;
        total_restarts += restarts;
        total_steps += executed;
    }
    assert!(
        total_fired > 0,
        "the fixed seed set must fire at least one fault"
    );
    assert_eq!(
        total_steps,
        CI_SEEDS.clone().count() as u64 * CI_STEPS as u64
    );
    eprintln!(
        "randomized fixed seeds: {} seeds, {total_steps} steps executed, {total_armed} armed, {total_fired} fired, {total_restarts} epoch restarts",
        CI_SEEDS.clone().count()
    );
}

/// Longer randomized run, enabled with `RS_FABRIC_W02_JOURNAL_FAULT_SECONDS=<n>`.
/// Without the variable this test does nothing, so the default CI run stays fast.
#[test]
fn randomized_sequences_long_run_when_enabled_by_env() {
    let Ok(raw) = std::env::var("RS_FABRIC_W02_JOURNAL_FAULT_SECONDS") else {
        return;
    };
    let seconds: u64 = raw
        .parse()
        .expect("RS_FABRIC_W02_JOURNAL_FAULT_SECONDS must be an integer number of seconds");
    let _guard = PlanGuard;
    let budget = Duration::from_secs(seconds);
    let started = Instant::now();
    let mut seeds = 0_u64;
    let mut steps = 0_u64;
    let mut armed = 0_u64;
    let mut fired = 0_u64;
    let mut restarts = 0_u64;
    let mut seed = 1_000_u64;
    while started.elapsed() < budget {
        reset_extent();
        let (a, f, r, executed) = random_sequence(seed, 400);
        armed += a;
        fired += f;
        restarts += r;
        steps += executed;
        seeds += 1;
        seed += 1;
    }
    eprintln!(
        "randomized long run: {seeds} seeds, {steps} steps executed, {armed} armed, {fired} fired, {restarts} epoch restarts, {:?} elapsed",
        started.elapsed()
    );
    assert!(fired > 0);
}
