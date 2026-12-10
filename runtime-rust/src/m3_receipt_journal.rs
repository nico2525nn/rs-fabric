//! Cross-language bounded transaction journal and fixed-size dedup index for M3.
//!
//! Stores committed receipt bodies on disk in an isolated private cache file
//! while keeping only fixed-size metadata (`DedupIndexEntry`) in memory. Never
//! writes inside the Minecraft world directory.

use std::{
    collections::{HashMap, VecDeque},
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU64, Ordering},
        Mutex, MutexGuard,
    },
    time::{Duration, Instant},
};

use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::object_handles::ObjectHandle;

pub const M3_TRANSACTION_PROTOCOL_VERSION: u32 = 763;
pub const MAX_ENCODED_TRANSACTION_BYTES: usize = 1024 * 1024;
pub const MAX_OPERATIONS_PER_BATCH: usize = 1_024;
pub const MAX_QUEUED_OR_IN_FLIGHT_BATCHES: usize = 1;
pub const MAX_RETAINED_RECEIPT_RECORDS: usize = 4_096;
pub const MAX_RECEIPT_JOURNAL_BYTES: u64 = 64 * 1024 * 1024;
pub const MAX_DEDUP_INDEX_BYTES: usize = 4 * 1024 * 1024;
pub const MAX_DEDUP_INDEX_ENTRY_BYTES: usize = 1_024;
pub const TICK_PERMIT_DEADLINE: Duration = crate::tick_authority::TICK_PERMIT_DEADLINE;
pub const CROSS_LANGUAGE_CALLBACK_DEADLINE: Duration = Duration::from_secs(5);
/// Journal clock for one receipt save, from its save start. Kept at 30 s: raising it widens the window in which an
/// unsaved receipt is outstanding, and the receipt-save durations are not measured. The stop saves in W03 and W04B
/// peaked at 27 s, which is 3 s of margin here. A receipt save that queues behind a stop's overworld save can
/// inherit that, so a stop overlapping a pending receipt save can still fail on this clock. That is a liveness risk,
/// not a safety one (W04.md 10e).
pub const WORLD_SAVE_DEADLINE: Duration = Duration::from_secs(30);
/// Budget for a server stop, counted from the stop request. Measured in the W03 and W04B live logs, the longest
/// stop that completed with an overworld save took 29 s (W03, n=74). The budget is twice that. Stop durations are in
/// SAVE_TIMING.txt (docs/goal/swarm/W04-evidence/stop484).
pub const SERVER_STOP_DEADLINE: Duration = Duration::from_secs(60);

const JOURNAL_MAGIC: &[u8; 8] = b"RSFRJ001";
const RECORD_HEADER_BYTES: usize = 112;
const RECORD_TRAILER_BYTES: usize = 32;
pub const RECORD_FRAMING_BYTES: usize = RECORD_HEADER_BYTES + RECORD_TRAILER_BYTES;
pub const MAX_JOURNAL_RESERVATION_BYTES: u64 =
    (MAX_ENCODED_TRANSACTION_BYTES + RECORD_FRAMING_BYTES) as u64;

static NEXT_JOURNAL_NONCE: AtomicU64 = AtomicU64::new(1);

/// Durability cut points of the epoch journal. Each one is a single OS call whose
/// failure the deterministic fault matrix (`fault_matrix`) can force in test builds.
///
/// There is deliberately no `sync_data` cut point. The epoch file is process-local:
/// on unix it is unlinked right after creation, and no later epoch or process ever
/// opens it, so an fsync would buy no recovery guarantee and only add latency under
/// the gate mutex. Recovery relies on Java's persisted participant instead.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum JournalCut {
    /// Exclusive create of the epoch file.
    Create,
    /// Unlink of the epoch file right after creation on unix.
    UnlinkEpochFile,
    /// Append of one framed record at the current physical end.
    AppendWrite,
    /// Replay read of one retained record.
    ReplayRead,
    /// Compaction read of one retained record before it moves.
    CompactRead,
    /// Compaction write moving one retained record toward the front.
    CompactWrite,
    /// `set_len` that truncates the tail after compaction.
    CompactTruncate,
    /// Best-effort unlink during cleanup.
    CleanupUnlink,
}

/// A failure forced at a cut point. Only test builds ever produce one.
#[cfg_attr(not(test), allow(dead_code))]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum InjectedFault {
    Enospc,
    Eio,
    Eacces,
    /// Half of the requested bytes reach the file, then the call fails.
    ShortWrite,
    /// The process stops at this cut: partial effects remain and the call never completes.
    Crash,
}

#[cfg(test)]
#[path = "m3_receipt_journal_fault_matrix.rs"]
mod fault_matrix;

#[cfg(test)]
fn injected(cut: JournalCut) -> Option<InjectedFault> {
    fault_matrix::take_injection(cut)
}

#[cfg(not(test))]
fn injected(_cut: JournalCut) -> Option<InjectedFault> {
    None
}

#[cfg(test)]
fn note_extent(end: u64) {
    fault_matrix::record_extent(end);
}

#[cfg(not(test))]
fn note_extent(_end: u64) {}

fn injected_error(fault: InjectedFault, cut: JournalCut) -> io::Error {
    match fault {
        InjectedFault::Enospc => io::Error::from_raw_os_error(libc::ENOSPC),
        InjectedFault::Eio => io::Error::from_raw_os_error(libc::EIO),
        InjectedFault::Eacces => io::Error::from_raw_os_error(libc::EACCES),
        InjectedFault::ShortWrite => io::Error::new(
            io::ErrorKind::WriteZero,
            format!("injected short transfer at {cut:?}"),
        ),
        InjectedFault::Crash => io::Error::new(
            io::ErrorKind::Interrupted,
            format!("injected crash at {cut:?}"),
        ),
    }
}

/// Positioned write. A short write or crash leaves the first half of `bytes` at `offset`,
/// which is the on-disk shape of an interrupted append or move.
fn journal_write_at(file: &mut File, cut: JournalCut, offset: u64, bytes: &[u8]) -> io::Result<()> {
    file.seek(SeekFrom::Start(offset))?;
    match injected(cut) {
        None => file.write_all(bytes)?,
        Some(fault @ (InjectedFault::ShortWrite | InjectedFault::Crash)) => {
            let partial = bytes.len() / 2;
            file.write_all(&bytes[..partial])?;
            note_extent(offset + partial as u64);
            return Err(injected_error(fault, cut));
        }
        Some(fault) => return Err(injected_error(fault, cut)),
    }
    note_extent(offset + bytes.len() as u64);
    Ok(())
}

/// Positioned read. A short read or crash fills only the first half of `buffer`.
fn journal_read_exact_at(
    file: &mut File,
    cut: JournalCut,
    offset: u64,
    buffer: &mut [u8],
) -> io::Result<()> {
    file.seek(SeekFrom::Start(offset))?;
    match injected(cut) {
        None => file.read_exact(buffer),
        Some(fault @ (InjectedFault::ShortWrite | InjectedFault::Crash)) => {
            let partial = buffer.len() / 2;
            file.read_exact(&mut buffer[..partial])?;
            Err(injected_error(fault, cut))
        }
        Some(fault) => Err(injected_error(fault, cut)),
    }
}

fn journal_set_len(file: &File, cut: JournalCut, len: u64) -> io::Result<()> {
    match injected(cut) {
        None => file.set_len(len),
        Some(fault) => Err(injected_error(fault, cut)),
    }
}

fn journal_unlink(path: &Path, cut: JournalCut) -> io::Result<()> {
    match injected(cut) {
        None => fs::remove_file(path),
        Some(fault) => Err(injected_error(fault, cut)),
    }
}

fn create_journal_file(path: &Path) -> Result<File, String> {
    match injected(JournalCut::Create) {
        None => open_exclusive_journal_file(path),
        // A crash leaves the created epoch file behind. Later epochs use fresh names and never read it.
        Some(InjectedFault::Crash) => {
            let _ = open_exclusive_journal_file(path);
            Err(format!("injected crash at {:?}", JournalCut::Create))
        }
        Some(fault) => Err(format!("injected {fault:?} at {:?}", JournalCut::Create)),
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct DedupIndexEntry {
    sequence: u64,
    revision: u64,
    idempotency_key: Uuid,
    journal_offset: u64,
    framed_len: u32,
    body_len: u32,
    body_sha256: [u8; 32],
    frame_sha256: [u8; 32],
    /// SHA-256 of the admitted request bytes. Binds a duplicate key to the same request.
    /// In-memory only: the on-disk frame format is unchanged.
    request_sha256: [u8; 32],
}

const _: () = assert!(std::mem::size_of::<DedupIndexEntry>() <= MAX_DEDUP_INDEX_ENTRY_BYTES);
const _: () =
    assert!(MAX_RETAINED_RECEIPT_RECORDS * MAX_DEDUP_INDEX_ENTRY_BYTES <= MAX_DEDUP_INDEX_BYTES);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum JournalFault {
    AdmissionClosed,
    OffOwnerThread,
    ProtocolVersionMismatch,
    WorldIdentityMismatch,
    StaleEpoch,
    IdempotencyKeyMismatch,
    /// The same idempotency key (and sequence) arrived with different request bytes.
    RequestDigestMismatch,
    /// A commit arrived before `begin_save` moved the reservation into its save phase.
    SaveNotBegun,
    InvalidOrStaleHandle,
    RequestTooLarge,
    ReceiptTooLarge,
    BatchOperationLimitExceeded,
    DeadlineExpired,
    InvalidSequence,
    SequenceGap,
    RevisionMismatch,
    JournalCorrupted,
    IoFailure,
    BaselineAlreadyInitialized,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum JournalAdmission {
    Reserved {
        sequence: u64,
        idempotency_key: Uuid,
    },
    Backpressure,
    ReplayCommittedReceipt {
        sequence: u64,
        revision: u64,
        receipt_bytes: Vec<u8>,
    },
    AlreadyCommitted {
        sequence: u64,
        current_revision: u64,
        snapshot_refresh_required: bool,
    },
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum JournalLookup {
    RetainedReceipt {
        sequence: u64,
        revision: u64,
        receipt_bytes: Vec<u8>,
    },
    AlreadyCommitted {
        sequence: u64,
        current_revision: u64,
        snapshot_refresh_required: bool,
    },
    InFlight {
        sequence: u64,
    },
    NotCommittedYet,
}

#[derive(Clone, Copy, Debug)]
pub struct M3ReceiptJournalRequest<'a> {
    pub protocol_version: u32,
    pub world_id: Uuid,
    pub epoch: Uuid,
    pub sequence: u64,
    pub idempotency_key: Uuid,
    pub operation_count: usize,
    pub object_handles: &'a [u64],
    pub encoded_request: &'a [u8],
    pub on_owner_thread: bool,
    pub permit_deadline: Instant,
    pub callback_deadline: Instant,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct M3CommittedJournalEntryMeta {
    pub sequence: u64,
    pub revision: u64,
    pub journal_offset: u64,
    pub framed_len: u32,
    pub body_len: u32,
    pub body_sha256: [u8; 32],
    pub frame_sha256: [u8; 32],
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct M3ReceiptJournalSummary {
    pub world_id: Uuid,
    pub epoch: Uuid,
    pub committed_high_water: u64,
    pub current_revision: u64,
    pub retained_records: usize,
    pub physical_bytes: u64,
    pub dedup_index_bytes: usize,
    pub evicted_records: u64,
    pub compactions: u64,
    pub backpressure_events: u64,
    pub admission_open: bool,
    pub quarantined: bool,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum PendingDeadline {
    Callback,
    Save,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct PendingBatch {
    sequence: u64,
    idempotency_key: Uuid,
    request_sha256: [u8; 32],
    callback_deadline: Instant,
    save_deadline: Option<Instant>,
}

impl PendingBatch {
    fn deadline(self) -> Instant {
        self.save_deadline.unwrap_or(self.callback_deadline)
    }
}

/// Bounded cross-language transaction journal and fixed-size dedup index.
pub struct M3ReceiptJournal {
    world_id: Uuid,
    epoch: Uuid,
    protocol_version: u32,
    journal_path: Option<PathBuf>,
    journal_file: Mutex<Option<File>>,
    max_retained_records: usize,
    max_journal_bytes: u64,
    admission_open: bool,
    quarantined: bool,
    pending: Option<PendingBatch>,
    retained: VecDeque<DedupIndexEntry>,
    index_by_key: HashMap<Uuid, u64>,
    committed_high_water_sequence: u64,
    current_revision: u64,
    expected_next_sequence: Option<u64>,
    physical_journal_bytes: u64,
    evicted_records: u64,
    compactions: u64,
    backpressure_events: u64,
}

impl std::fmt::Debug for M3ReceiptJournal {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("M3ReceiptJournal")
            .field("world_id", &self.world_id)
            .field("epoch", &self.epoch)
            .field("protocol_version", &self.protocol_version)
            .field(
                "committed_high_water_sequence",
                &self.committed_high_water_sequence,
            )
            .field("current_revision", &self.current_revision)
            .field("retained_records", &self.retained.len())
            .field("physical_journal_bytes", &self.physical_journal_bytes)
            .field("admission_open", &self.admission_open)
            .field("quarantined", &self.quarantined)
            .finish()
    }
}

impl Drop for M3ReceiptJournal {
    fn drop(&mut self) {
        self.cleanup_files();
    }
}

impl M3ReceiptJournal {
    pub fn new(world_id: Uuid, epoch: Uuid, protocol_version: u32) -> Result<Self, JournalFault> {
        let directory = resolve_journal_cache_directory().map_err(|_| JournalFault::IoFailure)?;
        Self::new_epoch_in_directory(&directory, world_id, epoch, protocol_version)
    }

    fn new_epoch_in_directory(
        directory: &Path,
        world_id: Uuid,
        epoch: Uuid,
        protocol_version: u32,
    ) -> Result<Self, JournalFault> {
        let mut journal = Self::new_in_directory(directory, world_id, epoch, protocol_version)?;
        // Receipt replay is scoped to this process epoch. Keep the file handle
        // while letting the OS reclaim its blocks even after an abrupt halt.
        if cfg!(unix) {
            if let Some(path) = &journal.journal_path {
                journal_unlink(path, JournalCut::UnlinkEpochFile)
                    .map_err(|_| JournalFault::IoFailure)?;
                journal.journal_path = None;
            }
        }
        Ok(journal)
    }

    pub fn new_in_directory(
        directory: &Path,
        world_id: Uuid,
        epoch: Uuid,
        protocol_version: u32,
    ) -> Result<Self, JournalFault> {
        Self::with_limits(
            directory,
            world_id,
            epoch,
            protocol_version,
            MAX_RETAINED_RECEIPT_RECORDS,
            MAX_RECEIPT_JOURNAL_BYTES,
        )
    }

    fn with_limits(
        directory: &Path,
        world_id: Uuid,
        epoch: Uuid,
        protocol_version: u32,
        max_retained_records: usize,
        max_journal_bytes: u64,
    ) -> Result<Self, JournalFault> {
        if world_id.is_nil() {
            return Err(JournalFault::WorldIdentityMismatch);
        }
        if epoch.is_nil() {
            return Err(JournalFault::StaleEpoch);
        }
        if protocol_version == 0 {
            return Err(JournalFault::ProtocolVersionMismatch);
        }
        verify_real_directory(directory).map_err(|_| JournalFault::IoFailure)?;
        let nonce = NEXT_JOURNAL_NONCE.fetch_add(1, Ordering::Relaxed);
        let pid = std::process::id();
        let file_name = format!("journal-{world_id}-{epoch}-{pid}-{nonce}.bin");
        let journal_path = directory.join(&file_name);
        let file = create_journal_file(&journal_path).map_err(|_| JournalFault::IoFailure)?;
        Ok(Self {
            world_id,
            epoch,
            protocol_version,
            journal_path: Some(journal_path),
            journal_file: Mutex::new(Some(file)),
            max_retained_records,
            max_journal_bytes,
            admission_open: true,
            quarantined: false,
            pending: None,
            retained: VecDeque::new(),
            index_by_key: HashMap::new(),
            committed_high_water_sequence: 0,
            current_revision: 0,
            expected_next_sequence: Some(1),
            physical_journal_bytes: 0,
            evicted_records: 0,
            compactions: 0,
            backpressure_events: 0,
        })
    }

    pub(crate) fn save_pending(&self) -> bool {
        self.pending
            .is_some_and(|pending| pending.save_deadline.is_some())
    }

    pub(crate) fn expired_pending_deadline(&self, now: Instant) -> Option<(PendingDeadline, u64)> {
        let pending = self.pending?;
        if now < pending.deadline() {
            return None;
        }
        let phase = if pending.save_deadline.is_some() {
            PendingDeadline::Save
        } else {
            PendingDeadline::Callback
        };
        Some((phase, pending.sequence))
    }

    pub fn summary(&self) -> M3ReceiptJournalSummary {
        M3ReceiptJournalSummary {
            world_id: self.world_id,
            epoch: self.epoch,
            committed_high_water: self.committed_high_water_sequence,
            current_revision: self.current_revision,
            retained_records: self.retained.len(),
            physical_bytes: self.physical_journal_bytes,
            dedup_index_bytes: self.retained.len() * std::mem::size_of::<DedupIndexEntry>(),
            evicted_records: self.evicted_records,
            compactions: self.compactions,
            backpressure_events: self.backpressure_events,
            admission_open: self.admission_open,
            quarantined: self.quarantined,
        }
    }

    pub fn has_any_pending(&self) -> bool {
        self.pending.is_some()
    }

    pub fn has_pending(&self, sequence: u64, idempotency_key: Uuid) -> bool {
        self.pending.is_some_and(|pending| {
            pending.sequence == sequence && pending.idempotency_key == idempotency_key
        })
    }

    pub fn close_admission(&mut self, quarantine: bool) {
        let had_pending = self.pending.take().is_some();
        self.admission_open = false;
        if quarantine || had_pending {
            self.quarantined = true;
        }
    }

    /// Removes the epoch journal files from disk while keeping summary counters intact.
    pub fn cleanup_files(&mut self) {
        let mut guard = lock_file(&self.journal_file);
        drop(guard.take());
        drop(guard);
        if let Some(path) = self.journal_path.take() {
            let _ = journal_unlink(&path, JournalCut::CleanupUnlink);
        }
    }

    pub fn restore_baseline_high_water(
        &mut self,
        baseline_revision: u64,
    ) -> Result<(), JournalFault> {
        if !self.admission_open || self.quarantined {
            return Err(JournalFault::AdmissionClosed);
        }
        if self.pending.is_some()
            || !self.retained.is_empty()
            || self.committed_high_water_sequence != 0
            || self.current_revision != 0
        {
            self.close_admission(false);
            return Err(JournalFault::BaselineAlreadyInitialized);
        }
        if baseline_revision == 0 {
            self.close_admission(false);
            return Err(JournalFault::InvalidSequence);
        }
        self.committed_high_water_sequence = baseline_revision;
        self.current_revision = baseline_revision;
        self.expected_next_sequence = baseline_revision.checked_add(1);
        Ok(())
    }

    pub fn check_save_deadline(
        &mut self,
        save_started_at: Instant,
        now: Instant,
    ) -> Result<(), JournalFault> {
        let Some(deadline) = save_started_at.checked_add(WORLD_SAVE_DEADLINE) else {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        };
        if now >= deadline {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        }
        Ok(())
    }

    pub fn admit_or_replay(
        &mut self,
        request: M3ReceiptJournalRequest<'_>,
        validate_handle: impl Fn(ObjectHandle) -> bool,
    ) -> Result<JournalAdmission, JournalFault> {
        self.admit_or_replay_with_clock(request, validate_handle, Instant::now)
    }

    pub fn admit_or_replay_with_clock(
        &mut self,
        request: M3ReceiptJournalRequest<'_>,
        validate_handle: impl Fn(ObjectHandle) -> bool,
        mut now: impl FnMut() -> Instant,
    ) -> Result<JournalAdmission, JournalFault> {
        if !self.admission_open || self.quarantined {
            return Err(JournalFault::AdmissionClosed);
        }
        if !request.on_owner_thread {
            self.close_admission(false);
            return Err(JournalFault::OffOwnerThread);
        }
        if request.protocol_version != self.protocol_version {
            self.close_admission(false);
            return Err(JournalFault::ProtocolVersionMismatch);
        }
        if request.world_id.is_nil() || request.world_id != self.world_id {
            self.close_admission(false);
            return Err(JournalFault::WorldIdentityMismatch);
        }
        if request.epoch.is_nil() || request.epoch != self.epoch {
            self.close_admission(false);
            return Err(JournalFault::StaleEpoch);
        }
        if request.idempotency_key.is_nil() {
            self.close_admission(false);
            return Err(JournalFault::IdempotencyKeyMismatch);
        }
        for &raw in request.object_handles {
            let Ok(handle) = ObjectHandle::from_raw(raw) else {
                self.close_admission(false);
                return Err(JournalFault::InvalidOrStaleHandle);
            };
            if !validate_handle(handle) {
                self.close_admission(false);
                return Err(JournalFault::InvalidOrStaleHandle);
            }
        }
        if request.encoded_request.len() > MAX_ENCODED_TRANSACTION_BYTES {
            self.close_admission(false);
            return Err(JournalFault::RequestTooLarge);
        }
        if request.operation_count > MAX_OPERATIONS_PER_BATCH {
            self.close_admission(false);
            return Err(JournalFault::BatchOperationLimitExceeded);
        }
        let request_sha256: [u8; 32] = Sha256::digest(request.encoded_request).into();
        let checked_at = now();
        if checked_at >= request.permit_deadline || checked_at >= request.callback_deadline {
            self.close_admission(false);
            return Err(JournalFault::DeadlineExpired);
        }

        if let Some(pending) = self.pending {
            if checked_at >= pending.deadline() {
                self.close_admission(true);
                return Err(JournalFault::DeadlineExpired);
            }
            if pending.sequence == request.sequence
                && pending.idempotency_key == request.idempotency_key
            {
                if pending.request_sha256 != request_sha256 {
                    self.close_admission(false);
                    return Err(JournalFault::RequestDigestMismatch);
                }
                self.backpressure_events = self.backpressure_events.saturating_add(1);
                return Ok(JournalAdmission::Backpressure);
            }
            if pending.sequence == request.sequence
                || pending.idempotency_key == request.idempotency_key
            {
                self.close_admission(false);
                return Err(JournalFault::IdempotencyKeyMismatch);
            }
        }

        if let Some(&mapped_sequence) = self.index_by_key.get(&request.idempotency_key) {
            if mapped_sequence != request.sequence {
                self.close_admission(false);
                return Err(JournalFault::IdempotencyKeyMismatch);
            }
            let Some(entry) = self.find_retained_by_sequence(mapped_sequence).copied() else {
                self.close_admission(true);
                return Err(JournalFault::JournalCorrupted);
            };
            if entry.request_sha256 != request_sha256 {
                // Same key and sequence but different request bytes: never replay the
                // original receipt for a request it did not answer.
                self.close_admission(false);
                return Err(JournalFault::RequestDigestMismatch);
            }
            let receipt_bytes = match self.read_verified_entry(&entry) {
                Ok(bytes) => bytes,
                Err(fault) => {
                    self.close_admission(true);
                    return Err(fault);
                }
            };
            return Ok(JournalAdmission::ReplayCommittedReceipt {
                sequence: entry.sequence,
                revision: entry.revision,
                receipt_bytes,
            });
        }

        if self.find_retained_by_sequence(request.sequence).is_some() {
            self.close_admission(false);
            return Err(JournalFault::IdempotencyKeyMismatch);
        }

        if request.sequence == 0 {
            self.close_admission(false);
            return Err(JournalFault::InvalidSequence);
        }
        if request.sequence <= self.committed_high_water_sequence {
            return Ok(JournalAdmission::AlreadyCommitted {
                sequence: request.sequence,
                current_revision: self.current_revision,
                snapshot_refresh_required: true,
            });
        }

        if self.pending.is_some() {
            // `MAX_QUEUED_OR_IN_FLIGHT_BATCHES == 1` applies backpressure without mutating or closing.
            self.backpressure_events = self.backpressure_events.saturating_add(1);
            return Ok(JournalAdmission::Backpressure);
        }

        let Some(expected) = self.expected_next_sequence else {
            self.close_admission(false);
            return Err(JournalFault::InvalidSequence);
        };
        if request.sequence != expected {
            self.close_admission(false);
            return Err(JournalFault::SequenceGap);
        }

        if !self.prepare_next_batch_capacity()? {
            return Ok(JournalAdmission::Backpressure);
        }
        let prepared_at = now();
        if prepared_at >= request.permit_deadline || prepared_at >= request.callback_deadline {
            self.close_admission(false);
            return Err(JournalFault::DeadlineExpired);
        }

        self.pending = Some(PendingBatch {
            sequence: request.sequence,
            idempotency_key: request.idempotency_key,
            request_sha256,
            callback_deadline: request.callback_deadline,
            save_deadline: None,
        });
        Ok(JournalAdmission::Reserved {
            sequence: request.sequence,
            idempotency_key: request.idempotency_key,
        })
    }

    /// Ensures the sole slot and maximum receipt capacity are available before a
    /// mutation is dispatched. The tick gate holds the slot until it binds the
    /// exact tick identity with admit_or_replay_with_clock.
    pub(crate) fn prepare_next_batch_capacity(&mut self) -> Result<bool, JournalFault> {
        if !self.admission_open || self.quarantined {
            return Err(JournalFault::AdmissionClosed);
        }
        if self.pending.is_some() {
            self.backpressure_events = self.backpressure_events.saturating_add(1);
            return Ok(false);
        }
        let reservation = MAX_JOURNAL_RESERVATION_BYTES;
        if reservation > self.max_journal_bytes {
            self.backpressure_events = self.backpressure_events.saturating_add(1);
            return Ok(false);
        }

        // First reclaim already-evicted disk slack if that alone creates room without further eviction.
        if self.physical_journal_bytes.saturating_add(reservation) > self.max_journal_bytes
            && self.retained_framed_bytes().saturating_add(reservation) <= self.max_journal_bytes
            && self.physical_journal_bytes > self.retained_framed_bytes()
        {
            self.compact_physical_journal()?;
        }

        let mut evicted_any = false;
        while self.retained.len() >= self.max_retained_records
            || (self.physical_journal_bytes.saturating_add(reservation) > self.max_journal_bytes
                && self.retained_framed_bytes().saturating_add(reservation)
                    > self.max_journal_bytes)
        {
            // Only committed entries sit in `retained`; pending entries are never evicted.
            let Some(evicted) = self.retained.pop_front() else {
                break;
            };
            self.index_by_key.remove(&evicted.idempotency_key);
            self.evicted_records = self.evicted_records.saturating_add(1);
            evicted_any = true;
        }

        if self.physical_journal_bytes.saturating_add(reservation) > self.max_journal_bytes
            && (evicted_any || self.physical_journal_bytes > self.retained_framed_bytes())
        {
            self.compact_physical_journal()?;
        }

        if self.retained.len() >= self.max_retained_records
            || self.physical_journal_bytes.saturating_add(reservation) > self.max_journal_bytes
        {
            self.backpressure_events = self.backpressure_events.saturating_add(1);
            return Ok(false);
        }

        Ok(true)
    }

    /// Keeps an applied batch in flight while Java forces and reads back its save.
    pub fn begin_save(
        &mut self,
        sequence: u64,
        idempotency_key: Uuid,
        now: Instant,
    ) -> Result<(), JournalFault> {
        if !self.admission_open || self.quarantined {
            return Err(JournalFault::AdmissionClosed);
        }
        let Some(pending) = self.pending.as_mut() else {
            self.close_admission(true);
            return Err(JournalFault::InvalidSequence);
        };
        if pending.sequence != sequence || pending.save_deadline.is_some() {
            self.close_admission(true);
            return Err(JournalFault::InvalidSequence);
        }
        if pending.idempotency_key != idempotency_key {
            self.close_admission(true);
            return Err(JournalFault::IdempotencyKeyMismatch);
        }
        let Some(deadline) = now.checked_add(WORLD_SAVE_DEADLINE) else {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        };
        if now >= pending.callback_deadline {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        }
        pending.save_deadline = Some(deadline);
        Ok(())
    }

    pub fn commit_pending(
        &mut self,
        world_id: Uuid,
        epoch: Uuid,
        sequence: u64,
        idempotency_key: Uuid,
        revision: u64,
        encoded_receipt: &[u8],
        on_owner_thread: bool,
    ) -> Result<M3CommittedJournalEntryMeta, JournalFault> {
        self.commit_pending_with_clock(
            world_id,
            epoch,
            sequence,
            idempotency_key,
            revision,
            encoded_receipt,
            on_owner_thread,
            Instant::now,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn commit_pending_with_clock(
        &mut self,
        world_id: Uuid,
        epoch: Uuid,
        sequence: u64,
        idempotency_key: Uuid,
        revision: u64,
        encoded_receipt: &[u8],
        on_owner_thread: bool,
        mut now: impl FnMut() -> Instant,
    ) -> Result<M3CommittedJournalEntryMeta, JournalFault> {
        if !self.admission_open || self.quarantined {
            return Err(JournalFault::AdmissionClosed);
        }
        if !on_owner_thread {
            self.close_admission(true);
            return Err(JournalFault::OffOwnerThread);
        }
        if world_id.is_nil() || world_id != self.world_id {
            self.close_admission(true);
            return Err(JournalFault::WorldIdentityMismatch);
        }
        if epoch.is_nil() || epoch != self.epoch {
            self.close_admission(true);
            return Err(JournalFault::StaleEpoch);
        }
        let Some(pending) = self.pending else {
            self.close_admission(true);
            return Err(JournalFault::InvalidSequence);
        };
        if pending.sequence != sequence || pending.idempotency_key != idempotency_key {
            self.close_admission(true);
            return Err(JournalFault::IdempotencyKeyMismatch);
        }
        // The save phase is the only route to commit: `begin_save` binds the save deadline
        // after Java acknowledged the applied batch. A commit in the callback phase is an
        // ordering violation and must never reach the append.
        if pending.save_deadline.is_none() {
            self.close_admission(true);
            return Err(JournalFault::SaveNotBegun);
        }
        if revision <= self.current_revision {
            self.close_admission(true);
            return Err(JournalFault::RevisionMismatch);
        }
        if encoded_receipt.len() > MAX_ENCODED_TRANSACTION_BYTES {
            self.close_admission(true);
            return Err(JournalFault::ReceiptTooLarge);
        }
        if now() >= pending.deadline() {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        }

        let (framed_bytes, meta) = encode_framed_record(
            self.protocol_version,
            self.world_id,
            self.epoch,
            idempotency_key,
            sequence,
            revision,
            encoded_receipt,
            self.physical_journal_bytes,
        )
        .map_err(|fault| {
            self.close_admission(true);
            fault
        })?;
        let next_physical_bytes = self
            .physical_journal_bytes
            .checked_add(u64::from(meta.framed_len))
            .filter(|&total| total <= self.max_journal_bytes)
            .ok_or_else(|| {
                self.close_admission(true);
                JournalFault::ReceiptTooLarge
            })?;

        {
            let mut guard = lock_file(&self.journal_file);
            let Some(file) = guard.as_mut() else {
                drop(guard);
                self.close_admission(true);
                return Err(JournalFault::IoFailure);
            };
            if journal_write_at(
                file,
                JournalCut::AppendWrite,
                self.physical_journal_bytes,
                &framed_bytes,
            )
            .is_err()
            {
                drop(guard);
                self.close_admission(true);
                return Err(JournalFault::IoFailure);
            }
        }

        self.physical_journal_bytes = next_physical_bytes;
        if now() >= pending.deadline() {
            self.close_admission(true);
            return Err(JournalFault::DeadlineExpired);
        }

        let entry = DedupIndexEntry {
            sequence: meta.sequence,
            revision: meta.revision,
            idempotency_key,
            journal_offset: meta.journal_offset,
            framed_len: meta.framed_len,
            body_len: meta.body_len,
            body_sha256: meta.body_sha256,
            frame_sha256: meta.frame_sha256,
            request_sha256: pending.request_sha256,
        };
        self.retained.push_back(entry);
        self.index_by_key.insert(idempotency_key, sequence);
        self.committed_high_water_sequence = sequence;
        self.current_revision = revision;
        self.expected_next_sequence = sequence.checked_add(1);
        self.pending = None;
        Ok(meta)
    }

    pub fn lookup_committed(
        &self,
        world_id: Uuid,
        epoch: Uuid,
        sequence: u64,
        idempotency_key: Uuid,
    ) -> Result<JournalLookup, JournalFault> {
        if self.quarantined {
            return Err(JournalFault::JournalCorrupted);
        }
        if world_id.is_nil() || world_id != self.world_id {
            return Err(JournalFault::WorldIdentityMismatch);
        }
        if epoch.is_nil() || epoch != self.epoch {
            return Err(JournalFault::StaleEpoch);
        }
        if idempotency_key.is_nil() {
            return Err(JournalFault::IdempotencyKeyMismatch);
        }
        if sequence == 0 {
            return Err(JournalFault::InvalidSequence);
        }
        if let Some(pending) = self.pending {
            if pending.sequence == sequence && pending.idempotency_key == idempotency_key {
                return Ok(JournalLookup::InFlight { sequence });
            }
            if pending.sequence == sequence || pending.idempotency_key == idempotency_key {
                return Err(JournalFault::IdempotencyKeyMismatch);
            }
        }
        if let Some(&mapped_sequence) = self.index_by_key.get(&idempotency_key) {
            if mapped_sequence != sequence {
                return Err(JournalFault::IdempotencyKeyMismatch);
            }
            let entry = self
                .find_retained_by_sequence(mapped_sequence)
                .ok_or(JournalFault::JournalCorrupted)?;
            let receipt_bytes = self.read_verified_entry(entry)?;
            return Ok(JournalLookup::RetainedReceipt {
                sequence: entry.sequence,
                revision: entry.revision,
                receipt_bytes,
            });
        }
        if self.find_retained_by_sequence(sequence).is_some() {
            return Err(JournalFault::IdempotencyKeyMismatch);
        }
        if sequence <= self.committed_high_water_sequence {
            return Ok(JournalLookup::AlreadyCommitted {
                sequence,
                current_revision: self.current_revision,
                snapshot_refresh_required: true,
            });
        }
        Ok(JournalLookup::NotCommittedYet)
    }

    fn retained_framed_bytes(&self) -> u64 {
        self.retained.iter().fold(0_u64, |sum, entry| {
            sum.saturating_add(u64::from(entry.framed_len))
        })
    }

    fn find_retained_by_sequence(&self, sequence: u64) -> Option<&DedupIndexEntry> {
        let (front, back) = self.retained.as_slices();
        if let Ok(index) = front.binary_search_by_key(&sequence, |entry| entry.sequence) {
            return Some(&front[index]);
        }
        if let Ok(index) = back.binary_search_by_key(&sequence, |entry| entry.sequence) {
            return Some(&back[index]);
        }
        None
    }

    fn read_verified_entry(&self, entry: &DedupIndexEntry) -> Result<Vec<u8>, JournalFault> {
        let mut framed = vec![0_u8; entry.framed_len as usize];
        {
            let mut guard = lock_file(&self.journal_file);
            let Some(file) = guard.as_mut() else {
                return Err(JournalFault::IoFailure);
            };
            journal_read_exact_at(
                file,
                JournalCut::ReplayRead,
                entry.journal_offset,
                &mut framed,
            )
            .map_err(|_| JournalFault::JournalCorrupted)?;
        }
        verify_framed_record(
            &framed,
            self.protocol_version,
            self.world_id,
            self.epoch,
            entry,
        )
        .map(<[u8]>::to_vec)
    }

    fn compact_physical_journal(&mut self) -> Result<(), JournalFault> {
        // Each retained frame moves toward the front. Reading one whole frame before
        // moving it preserves later frames, even when source and destination overlap.
        // An I/O failure closes this epoch. Recovery uses Java's persisted participant,
        // so this process-local replay cache does not need a second on-disk copy.
        let result = (|| {
            let mut guard = lock_file(&self.journal_file);
            let file = guard.as_mut().ok_or(JournalFault::IoFailure)?;
            let mut next_offset = 0_u64;
            for entry in &mut self.retained {
                if next_offset > entry.journal_offset {
                    return Err(JournalFault::JournalCorrupted);
                }
                let mut framed = vec![0_u8; entry.framed_len as usize];
                journal_read_exact_at(
                    file,
                    JournalCut::CompactRead,
                    entry.journal_offset,
                    &mut framed,
                )
                .map_err(|_| JournalFault::JournalCorrupted)?;
                verify_framed_record(
                    &framed,
                    self.protocol_version,
                    self.world_id,
                    self.epoch,
                    entry,
                )?;
                if next_offset != entry.journal_offset {
                    journal_write_at(file, JournalCut::CompactWrite, next_offset, &framed)
                        .map_err(|_| JournalFault::IoFailure)?;
                }
                entry.journal_offset = next_offset;
                next_offset = next_offset
                    .checked_add(u64::from(entry.framed_len))
                    .filter(|&end| {
                        end <= self.physical_journal_bytes && end <= self.max_journal_bytes
                    })
                    .ok_or(JournalFault::JournalCorrupted)?;
            }
            journal_set_len(file, JournalCut::CompactTruncate, next_offset)
                .map_err(|_| JournalFault::IoFailure)?;
            Ok(next_offset)
        })();
        match result {
            Ok(next_offset) => {
                self.physical_journal_bytes = next_offset;
                self.compactions = self.compactions.saturating_add(1);
                Ok(())
            }
            Err(fault) => {
                self.close_admission(true);
                Err(fault)
            }
        }
    }
}

fn lock_file(file: &Mutex<Option<File>>) -> MutexGuard<'_, Option<File>> {
    file.lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[allow(clippy::too_many_arguments)]
fn encode_framed_record(
    protocol_version: u32,
    world_id: Uuid,
    epoch: Uuid,
    idempotency_key: Uuid,
    sequence: u64,
    revision: u64,
    body: &[u8],
    journal_offset: u64,
) -> Result<(Vec<u8>, M3CommittedJournalEntryMeta), JournalFault> {
    if body.len() > MAX_ENCODED_TRANSACTION_BYTES {
        return Err(JournalFault::ReceiptTooLarge);
    }
    let body_len = u32::try_from(body.len()).map_err(|_| JournalFault::ReceiptTooLarge)?;
    let framed_len = u32::try_from(RECORD_FRAMING_BYTES + body.len())
        .map_err(|_| JournalFault::ReceiptTooLarge)?;
    let body_sha256: [u8; 32] = Sha256::digest(body).into();

    let mut framed = Vec::with_capacity(framed_len as usize);
    framed.extend_from_slice(JOURNAL_MAGIC);
    framed.extend_from_slice(&protocol_version.to_le_bytes());
    framed.extend_from_slice(&body_len.to_le_bytes());
    framed.extend_from_slice(world_id.as_bytes());
    framed.extend_from_slice(epoch.as_bytes());
    framed.extend_from_slice(idempotency_key.as_bytes());
    framed.extend_from_slice(&sequence.to_le_bytes());
    framed.extend_from_slice(&revision.to_le_bytes());
    framed.extend_from_slice(&body_sha256);
    debug_assert_eq!(framed.len(), RECORD_HEADER_BYTES);
    framed.extend_from_slice(body);
    let frame_sha256: [u8; 32] = Sha256::digest(&framed).into();
    framed.extend_from_slice(&frame_sha256);
    debug_assert_eq!(framed.len(), framed_len as usize);

    Ok((
        framed,
        M3CommittedJournalEntryMeta {
            sequence,
            revision,
            journal_offset,
            framed_len,
            body_len,
            body_sha256,
            frame_sha256,
        },
    ))
}

fn verify_framed_record<'frame>(
    framed: &'frame [u8],
    expected_protocol_version: u32,
    expected_world_id: Uuid,
    expected_epoch: Uuid,
    expected_entry: &DedupIndexEntry,
) -> Result<&'frame [u8], JournalFault> {
    if framed.len() != expected_entry.framed_len as usize
        || framed.len() < RECORD_FRAMING_BYTES
        || expected_entry.body_len as usize > MAX_ENCODED_TRANSACTION_BYTES
        || framed.len() != RECORD_FRAMING_BYTES + expected_entry.body_len as usize
    {
        return Err(JournalFault::JournalCorrupted);
    }

    let payload_end = framed.len() - RECORD_TRAILER_BYTES;
    let stored_frame_sha256: [u8; 32] = framed[payload_end..]
        .try_into()
        .map_err(|_| JournalFault::JournalCorrupted)?;
    let computed_frame_sha256: [u8; 32] = Sha256::digest(&framed[..payload_end]).into();
    if stored_frame_sha256 != expected_entry.frame_sha256
        || computed_frame_sha256 != expected_entry.frame_sha256
    {
        return Err(JournalFault::JournalCorrupted);
    }

    if &framed[0..8] != JOURNAL_MAGIC {
        return Err(JournalFault::JournalCorrupted);
    }
    let protocol_version = u32::from_le_bytes(
        framed[8..12]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let body_len = u32::from_le_bytes(
        framed[12..16]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let world_id = Uuid::from_bytes(
        framed[16..32]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let epoch = Uuid::from_bytes(
        framed[32..48]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let idempotency_key = Uuid::from_bytes(
        framed[48..64]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let sequence = u64::from_le_bytes(
        framed[64..72]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let revision = u64::from_le_bytes(
        framed[72..80]
            .try_into()
            .map_err(|_| JournalFault::JournalCorrupted)?,
    );
    let stored_body_sha256: [u8; 32] = framed[80..112]
        .try_into()
        .map_err(|_| JournalFault::JournalCorrupted)?;

    let body = &framed[RECORD_HEADER_BYTES..payload_end];
    let computed_body_sha256: [u8; 32] = Sha256::digest(body).into();

    if protocol_version != expected_protocol_version
        || body_len != expected_entry.body_len
        || world_id != expected_world_id
        || epoch != expected_epoch
        || idempotency_key != expected_entry.idempotency_key
        || sequence != expected_entry.sequence
        || revision != expected_entry.revision
        || stored_body_sha256 != expected_entry.body_sha256
        || computed_body_sha256 != expected_entry.body_sha256
    {
        return Err(JournalFault::JournalCorrupted);
    }

    Ok(body)
}

fn resolve_journal_cache_directory() -> Result<PathBuf, String> {
    let cache_home = match std::env::var_os("XDG_CACHE_HOME") {
        Some(path) if Path::new(&path).is_absolute() => PathBuf::from(path),
        Some(path) => {
            return Err(format!(
                "XDG_CACHE_HOME must be absolute for M3 receipt journals: {}",
                PathBuf::from(path).display()
            ));
        }
        None => resolve_default_cache_home()?,
    };
    create_directory_if_missing(&cache_home, 0o700)?;
    verify_real_directory(&cache_home)?;
    #[cfg(unix)]
    verify_safe_cache_home(&cache_home)?;

    let directory = cache_home.join("rs-fabric-m3-receipt-journals");
    create_directory_if_missing(&directory, 0o700)?;
    verify_private_journal_directory(&directory)?;
    Ok(directory)
}

#[cfg(unix)]
fn resolve_default_cache_home() -> Result<PathBuf, String> {
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .ok_or_else(|| {
            "M3 receipt journal cache requires an absolute HOME or XDG_CACHE_HOME".to_string()
        })?;
    Ok(home.join(".cache"))
}

#[cfg(not(unix))]
fn resolve_default_cache_home() -> Result<PathBuf, String> {
    if let Some(local_app_data) = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
    {
        return Ok(local_app_data);
    }
    if let Some(home) = std::env::var_os("USERPROFILE")
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
    {
        return Ok(home.join(".cache"));
    }
    Ok(std::env::temp_dir())
}

fn create_directory_if_missing(path: &Path, _mode: u32) -> Result<(), String> {
    let mut builder = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(_mode);
    }
    match builder.create(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => Ok(()),
        Err(_) if path.parent().is_some() => fs::create_dir_all(path).map_err(|nested| {
            format!(
                "cannot prepare journal cache directory {}: {nested}",
                path.display()
            )
        }),
        Err(error) => Err(format!(
            "cannot prepare journal cache directory {}: {error}",
            path.display()
        )),
    }
}

fn verify_real_directory(path: &Path) -> Result<(), String> {
    let metadata = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot inspect M3 receipt journal directory {}: {error}",
            path.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "M3 receipt journal directory must be a real directory: {}",
            path.display()
        ));
    }
    Ok(())
}

#[cfg(unix)]
fn verify_safe_cache_home(path: &Path) -> Result<(), String> {
    use std::os::unix::fs::MetadataExt;

    let metadata = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot inspect journal cache parent {}: {error}",
            path.display()
        )
    })?;
    let euid = unsafe { libc::geteuid() };
    let mode = metadata.mode();
    if metadata.file_type().is_symlink()
        || !metadata.is_dir()
        || (metadata.uid() != 0 && metadata.uid() != euid)
        || (mode & 0o002 != 0 && mode & 0o1000 == 0)
    {
        return Err(format!(
            "journal cache parent has unsafe ownership or permissions: {}",
            path.display()
        ));
    }
    Ok(())
}

fn verify_private_journal_directory(path: &Path) -> Result<(), String> {
    verify_real_directory(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::{MetadataExt, PermissionsExt};

        let euid = unsafe { libc::geteuid() };
        let metadata = fs::symlink_metadata(path).map_err(|error| {
            format!(
                "cannot inspect M3 receipt journal directory {}: {error}",
                path.display()
            )
        })?;
        if metadata.uid() != euid {
            return Err(format!(
                "M3 receipt journal directory is not owned by the current user: {}",
                path.display()
            ));
        }
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).map_err(|error| {
            format!(
                "cannot set private permissions on M3 receipt journal directory {}: {error}",
                path.display()
            )
        })?;
        let protected = fs::symlink_metadata(path).map_err(|error| {
            format!(
                "cannot re-verify M3 receipt journal directory {}: {error}",
                path.display()
            )
        })?;
        if protected.file_type().is_symlink()
            || !protected.is_dir()
            || protected.uid() != euid
            || protected.permissions().mode() & 0o077 != 0
        {
            return Err(format!(
                "M3 receipt journal directory is not private: {}",
                path.display()
            ));
        }
    }
    Ok(())
}

fn open_exclusive_journal_file(path: &Path) -> Result<File, String> {
    let mut options = OpenOptions::new();
    options.read(true).write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;

        options.mode(0o600).custom_flags(libc::O_NOFOLLOW);
    }
    let file = options.open(path).map_err(|error| {
        format!(
            "cannot create M3 receipt journal file {}: {error}",
            path.display()
        )
    })?;
    let metadata = file
        .metadata()
        .map_err(|error| format!("cannot inspect M3 receipt journal file: {error}"))?;
    if !metadata.is_file() {
        return Err(format!(
            "M3 receipt journal path is not a regular file: {}",
            path.display()
        ));
    }
    Ok(file)
}

#[cfg(test)]
mod tests {
    use std::{
        fs::{self, OpenOptions},
        io::{Seek, SeekFrom, Write},
        time::{Duration, Instant},
    };

    use uuid::Uuid;

    use crate::{object_handles::StableHandleTable, test_support::TestDirectory};

    use super::{
        JournalAdmission, JournalFault, JournalLookup, M3ReceiptJournal, M3ReceiptJournalRequest,
        CROSS_LANGUAGE_CALLBACK_DEADLINE, M3_TRANSACTION_PROTOCOL_VERSION, MAX_DEDUP_INDEX_BYTES,
        MAX_DEDUP_INDEX_ENTRY_BYTES, MAX_ENCODED_TRANSACTION_BYTES, MAX_OPERATIONS_PER_BATCH,
        MAX_RECEIPT_JOURNAL_BYTES, MAX_RETAINED_RECEIPT_RECORDS, RECORD_FRAMING_BYTES,
        TICK_PERMIT_DEADLINE, WORLD_SAVE_DEADLINE,
    };

    fn test_request<'a>(
        world_id: Uuid,
        epoch: Uuid,
        sequence: u64,
        idempotency_key: Uuid,
        now: Instant,
        encoded_request: &'a [u8],
    ) -> M3ReceiptJournalRequest<'a> {
        M3ReceiptJournalRequest {
            protocol_version: M3_TRANSACTION_PROTOCOL_VERSION,
            world_id,
            epoch,
            sequence,
            idempotency_key,
            operation_count: 1,
            object_handles: &[],
            encoded_request,
            on_owner_thread: true,
            permit_deadline: now + TICK_PERMIT_DEADLINE,
            callback_deadline: now + CROSS_LANGUAGE_CALLBACK_DEADLINE,
        }
    }

    /// Moves the reservation into its save phase as the tick gate does after Java acknowledges
    /// the applied batch, so each test's commit is the only variable under test.
    fn begin_save_for(journal: &mut M3ReceiptJournal, sequence: u64, key: Uuid, now: Instant) {
        journal
            .begin_save(sequence, key, now)
            .expect("save phase must begin for a reserved batch");
    }

    #[test]
    fn duplicate_key_with_different_request_bytes_fails_closed_after_commit() {
        let dir = TestDirectory::new("m3-journal-digest-committed");
        let start = Instant::now();
        let world_id = Uuid::from_u128(0x6100);
        let epoch = Uuid::from_u128(0x6101);
        let key = Uuid::from_u128(0x6102);
        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert!(matches!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"request-a"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        begin_save_for(&mut journal, 1, key, start);
        journal
            .commit_pending_with_clock(world_id, epoch, 1, key, 1, b"receipt-a", true, || start)
            .unwrap();

        // The same request bytes still replay the original receipt.
        match journal.admit_or_replay_with_clock(
            test_request(world_id, epoch, 1, key, start, b"request-a"),
            |_| true,
            || start,
        ) {
            Ok(JournalAdmission::ReplayCommittedReceipt {
                sequence: 1,
                receipt_bytes,
                ..
            }) => assert_eq!(receipt_bytes, b"receipt-a"),
            other => panic!("identical request must replay, got {other:?}"),
        }
        assert!(journal.summary().admission_open);

        // Same length, different bytes: the digest must reject it, not just the length.
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"request-b"),
                |_| true,
                || start,
            ),
            Err(JournalFault::RequestDigestMismatch)
        );
        let summary = journal.summary();
        assert!(!summary.admission_open);
        assert!(!summary.quarantined);
        assert_eq!(summary.committed_high_water, 1);
        assert_eq!(summary.current_revision, 1);
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, Uuid::from_u128(0x6103), start, b"next"),
                |_| true,
                || start,
            ),
            Err(JournalFault::AdmissionClosed)
        );
    }

    #[test]
    fn duplicate_key_with_different_request_bytes_fails_closed_while_in_flight() {
        let dir = TestDirectory::new("m3-journal-digest-in-flight");
        let start = Instant::now();
        let world_id = Uuid::from_u128(0x6200);
        let epoch = Uuid::from_u128(0x6201);
        let key = Uuid::from_u128(0x6202);
        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert!(matches!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"request-a"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));

        // The identical in-flight request is still plain backpressure, not a fault.
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"request-a"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Backpressure)
        );
        assert!(journal.summary().admission_open);

        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"request-b"),
                |_| true,
                || start,
            ),
            Err(JournalFault::RequestDigestMismatch)
        );
        let summary = journal.summary();
        assert!(!summary.admission_open);
        // Closing an in-flight reservation quarantines the epoch, as every abandoned save does.
        assert!(summary.quarantined);
        assert!(!journal.has_any_pending());
        assert_eq!(summary.committed_high_water, 0);
    }

    #[test]
    fn commit_before_begin_save_fails_closed_without_appending() {
        let dir = TestDirectory::new("m3-journal-commit-before-save");
        let start = Instant::now();
        let world_id = Uuid::from_u128(0x6300);
        let epoch = Uuid::from_u128(0x6301);
        let key = Uuid::from_u128(0x6302);
        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert!(matches!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, start, b"ok"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        let before = journal.summary();

        assert_eq!(
            journal.commit_pending_with_clock(
                world_id,
                epoch,
                1,
                key,
                1,
                b"receipt-before-save",
                true,
                || start,
            ),
            Err(JournalFault::SaveNotBegun)
        );
        let after = journal.summary();
        assert!(after.quarantined);
        assert!(!after.admission_open);
        assert!(!journal.has_any_pending());
        assert_eq!(after.committed_high_water, before.committed_high_water);
        assert_eq!(after.current_revision, before.current_revision);
        assert_eq!(after.physical_bytes, 0, "no frame may reach the epoch file");
        assert_eq!(after.retained_records, 0);
    }

    #[test]
    fn save_phase_is_entered_once_and_commit_follows_it() {
        let dir = TestDirectory::new("m3-journal-save-order");
        let start = Instant::now();
        let world_id = Uuid::from_u128(0x6400);
        let epoch = Uuid::from_u128(0x6401);
        let key = Uuid::from_u128(0x6402);
        let open = |dir: &std::path::Path| {
            M3ReceiptJournal::new_in_directory(
                dir,
                world_id,
                epoch,
                M3_TRANSACTION_PROTOCOL_VERSION,
            )
            .unwrap()
        };
        let reserve = |journal: &mut M3ReceiptJournal| {
            assert!(matches!(
                journal.admit_or_replay_with_clock(
                    test_request(world_id, epoch, 1, key, start, b"ok"),
                    |_| true,
                    || start,
                ),
                Ok(JournalAdmission::Reserved { .. })
            ));
        };

        // A second begin_save for the same batch is an ordering violation, not a retry.
        let mut twice = open(dir.path());
        reserve(&mut twice);
        begin_save_for(&mut twice, 1, key, start);
        assert_eq!(
            twice.begin_save(1, key, start),
            Err(JournalFault::InvalidSequence)
        );
        assert!(twice.summary().quarantined);

        // The accepted order: reserve, begin_save, commit.
        let mut ordered = open(dir.path());
        reserve(&mut ordered);
        begin_save_for(&mut ordered, 1, key, start);
        ordered
            .commit_pending_with_clock(world_id, epoch, 1, key, 1, b"receipt", true, || start)
            .unwrap();
        assert_eq!(ordered.summary().committed_high_water, 1);
        assert_eq!(ordered.summary().current_revision, 1);
    }

    #[test]
    fn java_save_has_a_separate_deadline_after_callback_completion() {
        let directory = TestDirectory::new("m3-journal-save-deadline");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let start = Instant::now();
        let save_started = start + CROSS_LANGUAGE_CALLBACK_DEADLINE - Duration::from_nanos(1);

        for (begins_on_time, completes_on_time) in [(true, true), (false, false), (true, false)] {
            let mut journal = M3ReceiptJournal::new_in_directory(
                directory.path(),
                world_id,
                epoch,
                M3_TRANSACTION_PROTOCOL_VERSION,
            )
            .unwrap();
            let key = Uuid::new_v4();
            assert!(matches!(
                journal.admit_or_replay_with_clock(
                    test_request(world_id, epoch, 1, key, start, b"request"),
                    |_| true,
                    || start,
                ),
                Ok(JournalAdmission::Reserved { .. })
            ));
            journal.begin_save(1, key, save_started).unwrap();
            assert_eq!(journal.summary().committed_high_water, 0);
            let deadline = save_started + WORLD_SAVE_DEADLINE;
            let just_before = deadline - Duration::from_nanos(1);
            let mut clock = [
                if begins_on_time {
                    just_before
                } else {
                    deadline
                },
                if completes_on_time {
                    just_before
                } else {
                    deadline
                },
            ]
            .into_iter();
            let result = journal.commit_pending_with_clock(
                world_id,
                epoch,
                1,
                key,
                1,
                b"receipt",
                true,
                || clock.next().unwrap(),
            );
            if completes_on_time {
                assert!(result.is_ok());
                assert_eq!(journal.summary().committed_high_water, 1);
            } else {
                assert_eq!(result, Err(JournalFault::DeadlineExpired));
                assert_eq!(journal.summary().committed_high_water, 0);
                assert!(journal.summary().quarantined);
            }
        }
    }

    #[test]
    fn request_and_receipt_payload_limits_are_enforced_at_exact_one_mib_boundary() {
        let dir = TestDirectory::new("m3-journal-payload-boundary");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();

        let limit_minus_one = vec![0x41_u8; MAX_ENCODED_TRANSACTION_BYTES - 1];
        let limit_exact = vec![0x42_u8; MAX_ENCODED_TRANSACTION_BYTES];
        let limit_plus_one = vec![0x43_u8; MAX_ENCODED_TRANSACTION_BYTES + 1];

        let key1 = Uuid::new_v4();
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key1, now, &limit_minus_one),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved {
                sequence: 1,
                idempotency_key: key1,
            })
        );
        begin_save_for(&mut journal, 1, key1, now);
        let meta1 = journal
            .commit_pending_with_clock(world_id, epoch, 1, key1, 1, &limit_minus_one, true, || now)
            .unwrap();
        assert_eq!(
            meta1.framed_len as usize,
            RECORD_FRAMING_BYTES + MAX_ENCODED_TRANSACTION_BYTES - 1
        );

        let key2 = Uuid::new_v4();
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, key2, now, &limit_exact),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved {
                sequence: 2,
                idempotency_key: key2,
            })
        );
        begin_save_for(&mut journal, 2, key2, now);
        let meta2 = journal
            .commit_pending_with_clock(world_id, epoch, 2, key2, 2, &limit_exact, true, || now)
            .unwrap();
        assert_eq!(
            meta2.framed_len as usize,
            RECORD_FRAMING_BYTES + MAX_ENCODED_TRANSACTION_BYTES
        );
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, key2, now, &limit_exact),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::ReplayCommittedReceipt {
                sequence: 2,
                revision: 2,
                receipt_bytes: limit_exact.clone(),
            })
        );

        let key3 = Uuid::new_v4();
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 3, key3, now, &limit_plus_one),
                |_| true,
                || now,
            ),
            Err(JournalFault::RequestTooLarge)
        );
        assert!(!journal.summary().admission_open);
        assert_eq!(journal.summary().committed_high_water, 2);
        assert_eq!(journal.summary().current_revision, 2);

        let mut receipt_limit_journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            Uuid::new_v4(),
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let r_epoch = receipt_limit_journal.summary().epoch;
        let r_key = Uuid::new_v4();
        assert!(matches!(
            receipt_limit_journal.admit_or_replay_with_clock(
                test_request(world_id, r_epoch, 1, r_key, now, b"ok"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        begin_save_for(&mut receipt_limit_journal, 1, r_key, now);
        assert_eq!(
            receipt_limit_journal.commit_pending_with_clock(
                world_id,
                r_epoch,
                1,
                r_key,
                1,
                &limit_plus_one,
                true,
                || now,
            ),
            Err(JournalFault::ReceiptTooLarge)
        );
        assert!(!receipt_limit_journal.summary().admission_open);
        assert!(receipt_limit_journal.summary().quarantined);
        assert_eq!(receipt_limit_journal.summary().committed_high_water, 0);
    }

    #[test]
    fn batch_operation_count_and_single_in_flight_backpressure_are_enforced() {
        let dir = TestDirectory::new("m3-journal-batch-backpressure");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();

        let key1 = Uuid::new_v4();
        let mut req1 = test_request(world_id, epoch, 1, key1, now, b"batch-1");
        req1.operation_count = MAX_OPERATIONS_PER_BATCH;
        assert_eq!(
            journal.admit_or_replay_with_clock(req1, |_| true, || now),
            Ok(JournalAdmission::Reserved {
                sequence: 1,
                idempotency_key: key1,
            })
        );

        // Second batch while first is in flight returns Backpressure without closing or mutating.
        let key2 = Uuid::new_v4();
        let req2 = test_request(world_id, epoch, 2, key2, now, b"batch-2");
        assert_eq!(
            journal.admit_or_replay_with_clock(req2, |_| true, || now),
            Ok(JournalAdmission::Backpressure)
        );
        // Repeating the exact in-flight batch also returns Backpressure.
        assert_eq!(
            journal.admit_or_replay_with_clock(req1, |_| true, || now),
            Ok(JournalAdmission::Backpressure)
        );
        assert!(journal.summary().admission_open);
        assert_eq!(journal.summary().backpressure_events, 2);

        begin_save_for(&mut journal, 1, key1, now);
        journal
            .commit_pending_with_clock(world_id, epoch, 1, key1, 1, b"receipt-1", true, || now)
            .unwrap();

        // After commit, seq 2 can reserve, and operation count MAX + 1 is rejected.
        let mut over_ops = test_request(world_id, epoch, 2, key2, now, b"batch-2-over");
        over_ops.operation_count = MAX_OPERATIONS_PER_BATCH + 1;
        assert_eq!(
            journal.admit_or_replay_with_clock(over_ops, |_| true, || now),
            Err(JournalFault::BatchOperationLimitExceeded)
        );
        assert!(!journal.summary().admission_open);
        assert_eq!(journal.summary().committed_high_water, 1);
    }

    #[test]
    fn retained_window_evicts_oldest_at_4097_and_returns_already_committed() {
        let dir = TestDirectory::new("m3-journal-4096-window");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();

        let mut keys = Vec::with_capacity(MAX_RETAINED_RECEIPT_RECORDS + 1);
        for seq in 1..=(MAX_RETAINED_RECEIPT_RECORDS as u64) {
            let key = Uuid::new_v4();
            keys.push(key);
            assert!(matches!(
                journal.admit_or_replay_with_clock(
                    test_request(world_id, epoch, seq, key, now, b"r"),
                    |_| true,
                    || now,
                ),
                Ok(JournalAdmission::Reserved { .. })
            ));
            let body = format!("receipt-{seq}");
            begin_save_for(&mut journal, seq, key, now);
            journal
                .commit_pending_with_clock(
                    world_id,
                    epoch,
                    seq,
                    key,
                    seq,
                    body.as_bytes(),
                    true,
                    || now,
                )
                .unwrap();
        }

        let summary_4096 = journal.summary();
        assert_eq!(summary_4096.retained_records, MAX_RETAINED_RECEIPT_RECORDS);
        assert_eq!(summary_4096.evicted_records, 0);
        assert!(summary_4096.dedup_index_bytes <= MAX_DEDUP_INDEX_BYTES);
        assert!(
            summary_4096.dedup_index_bytes
                <= MAX_RETAINED_RECEIPT_RECORDS * MAX_DEDUP_INDEX_ENTRY_BYTES
        );
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, keys[0], now, b"r"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::ReplayCommittedReceipt {
                sequence: 1,
                revision: 1,
                receipt_bytes: b"receipt-1".to_vec(),
            })
        );

        let key_4097 = Uuid::new_v4();
        let seq_4097 = (MAX_RETAINED_RECEIPT_RECORDS as u64) + 1;
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, seq_4097, key_4097, now, b"r"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved {
                sequence: seq_4097,
                idempotency_key: key_4097,
            })
        );
        begin_save_for(&mut journal, seq_4097, key_4097, now);
        journal
            .commit_pending_with_clock(
                world_id,
                epoch,
                seq_4097,
                key_4097,
                seq_4097,
                b"receipt-4097",
                true,
                || now,
            )
            .unwrap();

        let summary_4097 = journal.summary();
        assert_eq!(summary_4097.retained_records, MAX_RETAINED_RECEIPT_RECORDS);
        assert_eq!(summary_4097.evicted_records, 1);
        assert_eq!(summary_4097.committed_high_water, seq_4097);
        assert_eq!(summary_4097.current_revision, seq_4097);

        // Aged-out sequence 1 returns AlreadyCommitted and does NOT re-execute.
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, keys[0], now, b"r"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::AlreadyCommitted {
                sequence: 1,
                current_revision: seq_4097,
                snapshot_refresh_required: true,
            })
        );
        // Sequence 2 and 4097 remain retained and replay exact bytes.
        assert_eq!(
            journal.lookup_committed(world_id, epoch, 2, keys[1]),
            Ok(JournalLookup::RetainedReceipt {
                sequence: 2,
                revision: 2,
                receipt_bytes: b"receipt-2".to_vec(),
            })
        );
        assert_eq!(
            journal.lookup_committed(world_id, epoch, seq_4097, key_4097),
            Ok(JournalLookup::RetainedReceipt {
                sequence: seq_4097,
                revision: seq_4097,
                receipt_bytes: b"receipt-4097".to_vec(),
            })
        );
    }

    #[test]
    fn sixty_four_mib_physical_limit_evicts_and_compacts_in_place_before_mutation() {
        let dir = TestDirectory::new("m3-journal-64mib-compaction");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();

        let mut keys = Vec::with_capacity(64);
        for seq in 1..=63_u64 {
            let key = Uuid::new_v4();
            keys.push(key);
            let mut body = vec![(seq & 0xff) as u8; MAX_ENCODED_TRANSACTION_BYTES];
            body[0..8].copy_from_slice(&seq.to_le_bytes());
            assert!(matches!(
                journal.admit_or_replay_with_clock(
                    test_request(world_id, epoch, seq, key, now, b"x"),
                    |_| true,
                    || now,
                ),
                Ok(JournalAdmission::Reserved { .. })
            ));
            begin_save_for(&mut journal, seq, key, now);
            journal
                .commit_pending_with_clock(world_id, epoch, seq, key, seq, &body, true, || now)
                .unwrap();
        }

        let metadata_before = fs::metadata(journal.journal_path.as_ref().unwrap()).unwrap();
        let disk_len_63 = metadata_before.len();
        assert_eq!(
            disk_len_63,
            63 * (MAX_ENCODED_TRANSACTION_BYTES as u64 + RECORD_FRAMING_BYTES as u64)
        );
        assert!(disk_len_63 <= MAX_RECEIPT_JOURNAL_BYTES);
        assert_eq!(journal.summary().compactions, 0);

        // The 64th 1 MiB reservation would exceed 64 MiB unless oldest committed records are evicted and compacted.
        let key64 = Uuid::new_v4();
        keys.push(key64);
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 64, key64, now, b"x"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved {
                sequence: 64,
                idempotency_key: key64,
            })
        );
        assert_eq!(journal.summary().evicted_records, 1);
        assert_eq!(journal.summary().compactions, 1);
        assert!(journal.summary().physical_bytes <= MAX_RECEIPT_JOURNAL_BYTES);

        let mut body64 = vec![64_u8; MAX_ENCODED_TRANSACTION_BYTES];
        body64[0..8].copy_from_slice(&64_u64.to_le_bytes());
        begin_save_for(&mut journal, 64, key64, now);
        journal
            .commit_pending_with_clock(world_id, epoch, 64, key64, 64, &body64, true, || now)
            .unwrap();

        let metadata_after = fs::metadata(journal.journal_path.as_ref().unwrap()).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            assert_eq!(metadata_before.ino(), metadata_after.ino());
        }
        let disk_len_64 = metadata_after.len();
        assert_eq!(disk_len_64, journal.summary().physical_bytes);
        assert!(disk_len_64 <= MAX_RECEIPT_JOURNAL_BYTES);
        assert_eq!(journal.summary().retained_records, 63);
        assert_eq!(journal.summary().committed_high_water, 64);

        // Evicted seq 1 reports AlreadyCommitted with current revision 64; seq 2 and 64 replay exact 1 MiB bodies.
        assert_eq!(
            journal.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, keys[0], now, b"x"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::AlreadyCommitted {
                sequence: 1,
                current_revision: 64,
                snapshot_refresh_required: true,
            })
        );
        match journal
            .lookup_committed(world_id, epoch, 2, keys[1])
            .unwrap()
        {
            JournalLookup::RetainedReceipt {
                sequence,
                revision,
                receipt_bytes,
            } => {
                assert_eq!(sequence, 2);
                assert_eq!(revision, 2);
                assert_eq!(receipt_bytes.len(), MAX_ENCODED_TRANSACTION_BYTES);
                assert_eq!(&receipt_bytes[0..8], &2_u64.to_le_bytes());
            }
            other => panic!("unexpected lookup for seq 2 after compaction: {other:?}"),
        }
        match journal
            .lookup_committed(world_id, epoch, 64, key64)
            .unwrap()
        {
            JournalLookup::RetainedReceipt {
                sequence,
                revision,
                receipt_bytes,
            } => {
                assert_eq!(sequence, 64);
                assert_eq!(revision, 64);
                assert_eq!(receipt_bytes, body64);
            }
            other => panic!("unexpected lookup for seq 64 after compaction: {other:?}"),
        }
    }

    #[test]
    fn pending_batch_is_never_evicted_and_disk_corruption_quarantines() {
        let dir = TestDirectory::new("m3-journal-pending-and-corruption");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut tiny = M3ReceiptJournal::with_limits(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
            MAX_RETAINED_RECEIPT_RECORDS,
            crate::m3_receipt_journal::MAX_JOURNAL_RESERVATION_BYTES,
        )
        .unwrap();
        let key1 = Uuid::new_v4();
        assert!(matches!(
            tiny.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key1, now, b"p1"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        let key2 = Uuid::new_v4();
        assert_eq!(
            tiny.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, key2, now, b"p2"),
                |_| true,
                || now,
            ),
            Ok(JournalAdmission::Backpressure)
        );
        assert!(tiny.has_pending(1, key1));
        begin_save_for(&mut tiny, 1, key1, now);
        tiny.commit_pending_with_clock(world_id, epoch, 1, key1, 1, b"r1", true, || now)
            .unwrap();

        // Corrupt 1 byte inside the stored receipt body on disk and verify replay fails closed & quarantines.
        let path = tiny.journal_path.as_ref().unwrap().clone();
        {
            let mut file = OpenOptions::new()
                .read(true)
                .write(true)
                .open(&path)
                .unwrap();
            file.seek(SeekFrom::Start(112)).unwrap();
            file.write_all(&[0x55]).unwrap();
            file.sync_all().unwrap();
        }
        assert_eq!(
            tiny.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key1, now, b"p1"),
                |_| true,
                || now,
            ),
            Err(JournalFault::JournalCorrupted)
        );
        assert!(tiny.summary().quarantined);
        assert!(!tiny.summary().admission_open);
    }

    #[test]
    fn deadlines_handles_identity_and_thread_checks_fail_closed_at_exact_boundaries() {
        let dir = TestDirectory::new("m3-journal-deadlines-handles");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let start = Instant::now();

        let mut handles = StableHandleTable::default();
        let valid_handle = handles.insert("live-object").unwrap();
        let stale_handle = handles.insert("reused-slot").unwrap();
        handles.remove(stale_handle).unwrap();
        let new_handle = handles.insert("replacement").unwrap();

        // Permit deadline boundary: -1ns passes, == fails closed.
        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k1 = Uuid::new_v4();
        let mut req = test_request(world_id, epoch, 1, k1, start, b"ok");
        let valid_raw = [valid_handle.raw(), new_handle.raw()];
        req.object_handles = &valid_raw;
        assert!(matches!(
            journal.admit_or_replay_with_clock(
                req,
                |h| handles.get(h).is_ok(),
                || start + TICK_PERMIT_DEADLINE - Duration::from_nanos(1),
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        // Callback deadline boundary: -1ns still begins the save phase.
        assert!(journal
            .begin_save(
                1,
                k1,
                start + CROSS_LANGUAGE_CALLBACK_DEADLINE - Duration::from_nanos(1)
            )
            .is_ok());
        assert!(journal
            .commit_pending_with_clock(world_id, epoch, 1, k1, 1, b"r1", true, || {
                start + WORLD_SAVE_DEADLINE - Duration::from_nanos(1)
            })
            .is_ok());

        // Save deadline boundary: -1ns passes, == closes and quarantines.
        assert!(journal
            .check_save_deadline(start, start + WORLD_SAVE_DEADLINE - Duration::from_nanos(1))
            .is_ok());
        assert_eq!(
            journal.check_save_deadline(start, start + WORLD_SAVE_DEADLINE),
            Err(JournalFault::DeadlineExpired)
        );
        assert!(journal.summary().quarantined);

        // Separate negative probes for exact permit/callback deadline ==, stale handle, stale epoch, gap, thread.
        let mut g2 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k2 = Uuid::new_v4();
        assert_eq!(
            g2.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, k2, start, b"ok"),
                |_| true,
                || start + TICK_PERMIT_DEADLINE,
            ),
            Err(JournalFault::DeadlineExpired)
        );

        let mut g3 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert!(matches!(
            g3.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, k2, start, b"ok"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        // Callback deadline boundary: == fails closed before the save phase begins.
        assert_eq!(
            g3.begin_save(1, k2, start + CROSS_LANGUAGE_CALLBACK_DEADLINE),
            Err(JournalFault::DeadlineExpired)
        );
        assert!(g3.summary().quarantined);

        // Save deadline boundary for commit: == fails closed and quarantines.
        let mut g6 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k3 = Uuid::new_v4();
        assert!(matches!(
            g6.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, k3, start, b"ok"),
                |_| true,
                || start,
            ),
            Ok(JournalAdmission::Reserved { .. })
        ));
        g6.begin_save(1, k3, start).unwrap();
        assert_eq!(
            g6.commit_pending_with_clock(world_id, epoch, 1, k3, 1, b"r", true, || {
                start + WORLD_SAVE_DEADLINE
            }),
            Err(JournalFault::DeadlineExpired)
        );
        assert!(g6.summary().quarantined);

        let mut g4 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let stale_raw = [stale_handle.raw()];
        let mut stale_req = test_request(world_id, epoch, 1, Uuid::new_v4(), start, b"ok");
        stale_req.object_handles = &stale_raw;
        assert_eq!(
            g4.admit_or_replay_with_clock(stale_req, |h| handles.get(h).is_ok(), || start),
            Err(JournalFault::InvalidOrStaleHandle)
        );

        let mut g5 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert_eq!(
            g5.admit_or_replay_with_clock(
                test_request(world_id, Uuid::new_v4(), 1, Uuid::new_v4(), start, b"ok"),
                |_| true,
                || start,
            ),
            Err(JournalFault::StaleEpoch)
        );

        let mut g6 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        assert_eq!(
            g6.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, Uuid::new_v4(), start, b"ok"),
                |_| true,
                || start,
            ),
            Err(JournalFault::SequenceGap)
        );

        let mut g7 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let mut off_thread = test_request(world_id, epoch, 1, Uuid::new_v4(), start, b"ok");
        off_thread.on_owner_thread = false;
        assert_eq!(
            g7.admit_or_replay_with_clock(off_thread, |_| true, || start),
            Err(JournalFault::OffOwnerThread)
        );
    }

    #[cfg(unix)]
    #[test]
    fn runtime_epoch_has_no_named_file_and_can_replay_a_committed_receipt() {
        use std::os::unix::fs::MetadataExt;

        let directory = TestDirectory::new("m3-journal-runtime-epoch");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let mut journal = M3ReceiptJournal::new_epoch_in_directory(
            directory.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let owner = Uuid::new_v4();
        let now = Instant::now();
        journal
            .admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, owner, now, b"req"),
                |_| true,
                || now,
            )
            .unwrap();
        begin_save_for(&mut journal, 1, owner, now);
        journal
            .commit_pending_with_clock(world_id, epoch, 1, owner, 1, b"receipt", true, || now)
            .unwrap();

        let file = super::lock_file(&journal.journal_file);
        let metadata = file.as_ref().unwrap().metadata().unwrap();
        assert_eq!(metadata.nlink(), 0);
        assert!(metadata.len() > 0);
        drop(file);
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 0);
        assert!(matches!(
            journal.lookup_committed(world_id, epoch, 1, owner),
            Ok(JournalLookup::RetainedReceipt { receipt_bytes, .. }) if receipt_bytes == b"receipt"
        ));
    }

    #[test]
    fn cleanup_files_removes_disk_files_while_preserving_summary() {
        let dir = TestDirectory::new("m3-journal-cleanup-summary");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();

        let mut journal = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let key = Uuid::new_v4();
        journal
            .admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, key, now, b"req"),
                |_| true,
                || now,
            )
            .unwrap();
        begin_save_for(&mut journal, 1, key, now);
        journal
            .commit_pending_with_clock(world_id, epoch, 1, key, 1, b"receipt", true, || now)
            .unwrap();
        let path = journal.journal_path.as_ref().unwrap().clone();
        assert!(path.exists());
        journal.cleanup_files();
        assert!(!path.exists());
        let summary = journal.summary();
        assert_eq!(summary.committed_high_water, 1);
        assert_eq!(summary.current_revision, 1);
        assert_eq!(summary.retained_records, 1);
        assert_eq!(summary.physical_bytes, (RECORD_FRAMING_BYTES + 7) as u64);
    }

    #[test]
    fn negative_raw_object_handles_fail_closed() {
        let dir = TestDirectory::new("m3-journal-negative-handles");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let now = Instant::now();
        let handles = StableHandleTable::<&'static str>::default();

        for &bad_raw in &[0u64, 1u64, 1u64 << 32] {
            let mut journal = M3ReceiptJournal::new_in_directory(
                dir.path(),
                world_id,
                epoch,
                M3_TRANSACTION_PROTOCOL_VERSION,
            )
            .unwrap();
            let raw_handles = [bad_raw];
            let mut req = test_request(world_id, epoch, 1, Uuid::new_v4(), now, b"bad-handle");
            req.object_handles = &raw_handles;
            assert_eq!(
                journal.admit_or_replay_with_clock(req, |h| handles.get(h).is_ok(), || now),
                Err(JournalFault::InvalidOrStaleHandle)
            );
        }
    }

    #[test]
    fn pending_batch_quarantines_on_close_or_admission_fault_and_expires_at_callback_deadline() {
        let dir = TestDirectory::new("m3-journal-pending-quarantine-deadline");
        let world_id = Uuid::new_v4();
        let epoch = Uuid::new_v4();
        let t0 = Instant::now();

        // (a) close_admission(false) while a batch is pending must quarantine.
        let mut j1 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k1 = Uuid::new_v4();
        assert!(matches!(
            j1.admit_or_replay_with_clock(
                test_request(world_id, epoch, 1, k1, t0, b"in-flight"),
                |_| true,
                || t0,
            ),
            Ok(JournalAdmission::Reserved { sequence: 1, .. })
        ));
        j1.close_admission(false);
        assert!(!j1.summary().admission_open);
        assert!(j1.summary().quarantined);
        assert_eq!(
            j1.lookup_committed(world_id, epoch, 1, k1),
            Err(JournalFault::JournalCorrupted)
        );

        // (b) An admission fault while a batch is pending must quarantine.
        let mut j2 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k2 = Uuid::new_v4();
        j2.admit_or_replay_with_clock(
            test_request(world_id, epoch, 1, k2, t0, b"in-flight"),
            |_| true,
            || t0,
        )
        .unwrap();
        let mut off_owner = test_request(world_id, epoch, 2, Uuid::new_v4(), t0, b"bad");
        off_owner.on_owner_thread = false;
        assert_eq!(
            j2.admit_or_replay_with_clock(off_owner, |_| true, || t0),
            Err(JournalFault::OffOwnerThread)
        );
        assert!(!j2.summary().admission_open);
        assert!(j2.summary().quarantined);

        // (c) Pending callback_deadline expiry fails closed and quarantines on subsequent admit.
        let mut j3 = M3ReceiptJournal::new_in_directory(
            dir.path(),
            world_id,
            epoch,
            M3_TRANSACTION_PROTOCOL_VERSION,
        )
        .unwrap();
        let k3 = Uuid::new_v4();
        j3.admit_or_replay_with_clock(
            test_request(world_id, epoch, 1, k3, t0, b"in-flight"),
            |_| true,
            || t0,
        )
        .unwrap();
        let just_before = t0 + CROSS_LANGUAGE_CALLBACK_DEADLINE - Duration::from_nanos(1);
        assert_eq!(
            j3.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, Uuid::new_v4(), just_before, b"queued"),
                |_| true,
                || just_before,
            ),
            Ok(JournalAdmission::Backpressure)
        );
        let at_expiry = t0 + CROSS_LANGUAGE_CALLBACK_DEADLINE;
        assert_eq!(
            j3.admit_or_replay_with_clock(
                test_request(world_id, epoch, 2, Uuid::new_v4(), at_expiry, b"late"),
                |_| true,
                || at_expiry,
            ),
            Err(JournalFault::DeadlineExpired)
        );
        assert!(!j3.summary().admission_open);
        assert!(j3.summary().quarantined);
    }
}

#[cfg(test)]
mod bridge_contract_tests;
