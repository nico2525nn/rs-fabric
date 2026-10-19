# RS-Fabric Goal Status

Updated: 2026-10-19T03:39:29Z
Base main SHA: `672c5d30c30a9efa5a41c5a5832b41658cca9a84`
Working branch / worktree: `goal/m0-baseline` / `/run/media/nico/d/学校/app/rs-fabric-m0-baseline`
Current milestone: M0 — baseline and risk ledger
Last verified merge: PR #53 at `672c5d30c30a9efa5a41c5a5832b41658cca9a84`

## What is proved (exact scope / environment)

- The latest fetched `origin/main` is `672c5d30`; the old `rs-fabric-phase4` worktree is clean but 103 commits behind and is not used for work.
- `cargo test --locked -p rs-fabric-runtime` passed on Linux x86_64, Rust 1.98.1, at this base: 156 library tests, 4 binary tests, and 1 CLI feature-gate test passed; 1 generated-Gradle-input test was intentionally ignored. The durable log is under `rs-fabric-cache/goal-m0-baseline/logs/`.
- `cargo test --locked --features jvm-callback -p rs-fabric-runtime` passed: 162 library and 6 binary tests passed; 1 generated-input test was intentionally ignored. Clippy completed with exit 0 and reported 26 library / 30 test lints, recorded as existing warning debt.
- `cargo fmt --all -- --check`, the pinned Fabric frontend's `./gradlew ... clean test build` (55 tasks), and the small Python smoke-selection suite (13 tests) passed.
- `scripts/phase1-smoke.py` passed against a freshly started local Rust server on a random loopback port: protocol 763 status/login, compression, 49 chunks, and Keep Alive. The harness terminated the process after the check.
- Gradle Wrapper reports 9.8.1 on JDK 25.0.4.1. Temurin JDK 17.0.20.1 and JDK 25 are available. Caches and temporary files are directed to the D-drive `rs-fabric-cache`.
- Repository visibility is public; `licenseInfo` is null, no top-level `README` or `LICENSE` is in the main tree, and no GitHub release is listed.
- The ordinary `--select-launch` selector currently returns `FullJava` unconditionally. Rust protocol, embedded Fabric, and the FullJava child are separate runtime paths; Phase 4 does not prove a single shared Minecraft world.
- M0 is in progress. Historical Phase 1–12 claims are summarized with their exact limits in `COMPATIBILITY.md`; they are not treated as new verification on this goal.

## What is NOT proved

- M0's full baseline matrix, CI behavior, and independent review are not complete.
- Ordinary RUST_ONLY and HYBRID selection, one integrated world authority, general Vanilla gameplay, general Mod compatibility, Create Hybrid, production promotion through the ordinary selector, comparative server performance, fault recovery coverage, endurance, and release readiness are not proven.
- No milestone after M0 is complete.

## In progress

- Running M0's existing Rust, Gradle, Minecraft/Fabric, Create, and promotion checks locally on the pinned base.
- The seven persistent goal ledgers are in place; `MASTER_PLAN.md` matches the untracked source plan by SHA-256. A manually dispatched fast-check workflow is staged. The M0 PR will avoid an automatic Actions run; local results remain separately recorded.
- Reviewing the four open draft PRs without closing or merging them.

## Blockers / risks

- Major work remains in M3–M12; see `BLOCKERS.md`.
- Public distribution is blocked on an owner-approved project license. No license has been inferred or added.
- Existing draft PRs are stale or stacked; their disposition is recorded in `DECISIONS.md`.
- D-drive has 74 GiB free (85% used). Existing Rust/Gradle artifacts already consume substantial space; use the shared persistent cache and inspect free space after major builds.

## Tests on current head

- Source/base under test: `672c5d30c30a9efa5a41c5a5832b41658cca9a84`; environment and exact commands are in `VERIFICATION.md`.
- No-JNI and JNI Rust unit tests, Clippy, frontend build/tests, Python selection tests, and the bounded Phase 1 live client are recorded under `logs/` on the persistent D-drive cache.
- `phase4-smoke.py --include-phase8-runtime-guard` is running; the remaining FullJava/Create/promotion live checks are pending.
- GitHub Actions were not run. Existing path filters do not match this goal-ledger-only change; the new fast-check workflow is manual-dispatch only.

## Next three executable actions

1. Finish and archive the Phase 4 runtime-guard smoke, then run the Phase 8 FullJava/promotion and Phase 9–11 Create checks.
2. Push the docs/workflow branch as a Draft PR, then update the ledger with each completed live verification.
3. Complete the independent strict review, resolve findings, and rerun checks on the final PR head before considering merge.

## Recovery notes

- The source `PLAN2.md` is an untracked user file in the original workspace and remains untouched. `MASTER_PLAN.md` was copied byte-for-byte; SHA-256 is recorded in `VERIFICATION.md`.
- Restart from this worktree and branch. Logs/cache are under `/run/media/nico/d/学校/app/rs-fabric-cache/goal-m0-baseline/`; no large build output is written to `/tmp`.
- Do not start feature implementation until M0 exits; do not mark the Goal complete until every M12 acceptance item is proven on one release candidate head.
