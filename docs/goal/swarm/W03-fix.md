# W03 fix: participant WAL isolation, first-save playerdata recovery, and region promotion verification

Branch `goal/m3-participant-wal-isolation`, based on `origin/main` `41e4f476`. Findings are PR #474 (`goal/m3-live-os-faults`), unchanged.

## 1. Region action-2 promotions: not a torn promotion

`region.write.enospc.action2` and `region.write.eacces.action2` promoted revision 2 without a durable region force before the fault. Evidence:

- The fault hit vanilla's background save of chunk `[5, 12]` (`Failed to store chunk [5, 12]`). M3 latched `REGION_WRITE_FAILURE` and `durable_receipt=false`. Phase 1 failed closed.
- The restart's recovery forced the region file (`region_file_force=true`), read the exact cell back (`block=minecraft:air`), and resolved `outcome=promoted` only after `participant_readback=true`.
- The kept world (reproduced as `region.write.enospc.action2`, fixture `eb232bf508b74f6fb72f978d4fcb6041`) decodes completely: header sector 198, 2 sectors, 7,010-byte zlib payload, 50,098 bytes after decompression, `Status=minecraft:full`. Its cell is air, which is revision 2's after-state.

Verdict: the promoted data was complete and verified on disk after the restart's own force. The classifier was too strict (it counted only durability before the fault), so it now also accepts a restart-verified promotion. Test: `restart_verified_promotion_needs_region_force_and_participant_readback`. The `eacces` action-2 fixture was deleted; that verdict rests on the same markers in its logs.

Not proven: which write in the failed save reported the error after the payload was already complete.

## 2. Finding 1 fixed: the participant WAL is owned only by its atomic publish

Root cause. `M3WorldCommitPersistentState` is a vanilla `PersistentState` registered under `DATA_ID`, so its file is `data/rsfabric_m3_world_commit.dat`, which is also the participant WAL path. `persistAndVerify` called `markDirty()` and then `PersistentStateManager.save()`. Vanilla writes that file with `NbtIo.writeCompressed` in place (truncate, then write), and autosave rewrites the same path whenever the state is dirty. An ENOSPC during that save left a 0-byte WAL, and startup could not reconcile it.

Fix:
- `isDirty()` returns false, so vanilla never writes the WAL.
- `persistAndVerify` publishes through `writeParticipantFileAtomically`: stage with `CREATE_NEW`, write, `force(true)`, `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`. The caller forces the file and parent directory, as before.
- Intermediate states (pending intents) use `encodeParticipantState`, which writes the same gzip NBT layout vanilla used, so existing canonical files still read. Cleared candidates keep their `encodeParticipantCandidate` check.

A live regression caught during this work: routing intermediate states through the cleared-candidate check rejected the durable intent (`M3 final participant candidate is not a cleared committed receipt`). The split above fixes it, and the no-fault control now passes.

Compatibility: no migration is needed for the format. A canonical file already damaged by the old in-place write (0 bytes) still fails closed at startup with the refusal cause logged. There is no automatic repair; that is an operator decision.

Tests (`M3WorldCommitPersistentStateTest`): dirty ownership; atomic replace leaves no staging residue; a failed publish keeps the previous canonical file (skipped when the directory stays writable, e.g. running as root).

## 3. Finding 2 fixed: first-save playerdata refusal

The refusal reason was not logged. It now appears as `RS_FABRIC_M3_STARTUP_REFUSAL_CAUSE site=after-world-load chain=IllegalStateException: M3 playerdata WAL could not reconcile ... <- IOException: M3 playerdata WAL recovery found no canonical or vanilla backup file`.

Decision: the refusal was over-strict. With no player file, the prior state is the absent inventory. That is the before state when the recorded before count is zero. The after state cannot be durable without a file, so the only correct resolution is discard, and the file stays absent.

Fix: with no canonical file, no backup, and no surviving entry for the player (an unverified temporary still refuses, as the existing test requires), recovery discards only when the recorded before count is zero. Promotion without the file stays refused. Tests: discard creates no file; promotion without the file is refused; a non-zero before state is refused; an unverified temporary still refuses.

## 4. Pins (frontend jar changed)

- Final frontend jar: 548,865 bytes, SHA-256 `782990a0ec8dfe71510fbe12854dd065ead75b9066c2073844e4f1627e9c0518`.
- Persistent modpack digest recomputed with the fingerprint algorithm (SHA-256 over length-prefixed fields: `rs-fabric-modpack-fingerprint-v1`, `1.20.1`, `0.19.5`, `0.92.12+1.20.1`, then sorted files as path, u64 length, SHA-256). The algorithm was validated by reproducing the previous pin `cf1d5267...` from the previous inputs. New digest: `42d0530121ad1cdc1433fd57e6990b4c325beb12561ad5ec76ae5315083a00c7`.
- Unchanged and matching their pins: bridge `522025db...`, agent `e4b04cd7...`, world-authority `5b99b58a...`, probe mod `e939664f...`.
- Pins updated in `runtime-rust/src/execution_profile/fabric_install.rs`, `runtime-rust/src/execution_profile.rs`, `scripts/m3-persistent-rust-time-smoke.py`, `scripts/m3-tick-callback-live-trace.py`.

Expected conflict: PR #469 also changes these pins (see its `W04.md`). On rebase, take the newer frontend jar and re-derive with the same procedure.

## 5. Verification

- `cargo test --locked -p rs-fabric-runtime`: all test binaries pass (lib 399 passed, 1 ignored; 35; 4; 11; 1; 1).
- `cargo test --locked --features jvm-callback -p rs-fabric-runtime`: all pass (lib 524 passed, 2 ignored; 70; 4; 11; 1; 1).
- `cargo clippy --locked -p rs-fabric-runtime --all-targets --features jvm-callback -- -D clippy::correctness -D clippy::suspicious -D unsafe_op_in_unsafe_fn`: exit 0.
- `./gradlew clean test`: BUILD SUCCESSFUL, 71 suites, 550 tests, 0 failures, 0 errors, 0 skipped.
- `python3 -m unittest discover -s scripts -p 'test_*.py'`: 961 tests OK on rerun. The first run had 3 signal-timing errors (`test_host_focus_observer`, `test_m2_vanilla_matrix`) that pass in isolation and on rerun.

## 6. Live checks on the final build (`runs/W03`, kept logs, not in git)

| Case | Result | Meaning |
|---|---|---|
| `control.nofault` (normal durable action, restart, no shim) | PASS-CONTROL: air, 1 diamond, `minecraft:full` | the fix does not break the normal path |
| `participant-staging.write.enospc.action1` (atomic publish fault) | PASS: restart discards, glass, 0 diamonds | publish failed before rename; no canonical created |
| `playerdata.open.enospc.action1` (first save) | PASS: `outcome=discarded`, file absent, glass, 0 diamonds | refusal removed; prior state restored |
| `participant-canonical.write.enospc.action1` | NOT-RUN | expected: nothing writes the canonical path in place any more |

## Not proven / open

- The canonical `fsync` rows (`participant-canonical.fsync.*`) were not rerun on this build.
- Existing worlds already damaged by the old in-place write are not repaired automatically.
- The exact byte sequence of the region action-2 failure is not isolated.
- Online-auth and Prism client paths are untested.
