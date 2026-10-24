# M3 mutation persistence progress r2 — 2026-10-24

- Private Draft PR: [#177](https://github.com/nico2525nn/rs-fabric/pull/177)
- Base `main`: `fea8a68382cbe8490947a6ef5d279768ff307abc`
- Tested product source: `65aa9c07df524a1d99d383badc730ad3b73f5a3a` / tree `da12764ab1519f618e285de2467658192f8dde06`
- `PLAN.md` SHA-256 remains `fd8b14c36751d03981f0a804f1b714e49eae01697ce52623059ef7ef909db79d`; no architecture change.

## Verified

- Real Minecraft 1.20.1 cross-target smoke: queued-write crash exit 74 discarded target B while retaining committed target A; region-write crash exit 76 promoted B after exact MCA force/readback. It also hid the loaded-position entry during the retained serializer callback and verified shutdown's deferred unload retry. Rust default and `jvm-callback` suites passed in the smoke.
- Fresh Gradle clean/test: **330 tests / 51 suites**, zero failures/errors/skips. Python Phase 4: **123 passed**. Python Phase 1: **39 passed**. Exact log locations, sizes, and SHA-256 values are in `m3-production-mutation-final.json` and `../VERIFICATION.md`.
- After logs were captured, the M3 Cargo target cleanup removed 5,368 files / 4.4 GiB; project `.gradle`, `build`, and Python bytecode were also cleaned. Local root free space was 51 GiB. No external disk or large `/tmp` output was used.

## Relocation and workspace audit

- The active project is `/home/nico/dev/rs-fabric` on local `/dev/nvme0n1p2` ext4 storage. All 16 registered worktrees are under `/home/nico/dev`; no symlink into the former external volume or stale worktree metadata was found.
- During this five-file ledger update, the census was 14 dirty worktrees / 290 status entries and two clean worktrees. The two unresolved paths in `/home/nico/dev/rs-fabric-phase8-f-promotion-v1` were identified (`runtime-rust/src/execution_profile.rs`, `runtime-rust/src/world_authority.rs`) and preserved. Root `PLAN2.md` and `plan.md`, all other dirty worktrees, and the open Phase 8 draft PRs were also preserved.
- No worktree-local `target`, `build`, `.gradle`, or `__pycache__` directories were found through depth four, and no Cargo/Gradle build was running. The local cache root was 5.32 GB, M3 task cache 548 MB, and free space 51 GiB. Remaining cache content consists of shared dependencies, toolchains, and retained test/evidence data.

## Review

Independent strict review of source head `65aa9c07` scored **7/10**. It found one P2 evidence-ledger mismatch: the current status, progress, machine-readable evidence, and PR body still reflected initial source commit `1486ec08` and omitted the new live cross-target run. Docs-only commit `fdcbd82f` corrected those records and preserves r1 as the historical initial checkpoint. The exact-head review of `fdcbd82f` also scored **7/10** and found a P2: the PR body's statement that reverting restores the old journal behavior was false after schema 4 is saved, because the base reader rejects schema 4. This correction discloses that downgrade is unsupported and requires a full pre-schema-4 world backup; no downgrade converter is implemented or tested. The final exact-head review of `064ee4d8529a0f2566e5b1b110e94588b2a76364` / tree `c2fd4c6d7c6095c8a9f4b8cec79e471c5bcefe8e` scored **8/10 with zero actionable findings**. Private PR #177 was squash-merged as `9ba87a9319bde23283c655c583a371730cfb0da1`; merge tree equals reviewed tree. The product test source remains `65aa9c07` and was unchanged by docs commits.

## Limits and next actions

This is an opt-in Java physical-writer persistence fixture. It does not prove production Rust writes, actual power-loss recovery, one production World Authority, ordinary Rust Only/Hybrid selection, broad Fabric/Mixin/Create compatibility, complete M3, or M4-M12. Downgrade to the base schema-3 reader after a schema-4 journal is written is unsupported; a complete world backup from before the first schema-4 save is required to return to base code. PR #177 is merged after exact-head review. Its M3 task cache and source worktree were removed; evidence logs remain available. Continue the long RS-Fabric Goal through M12.


## Post-merge cleanup

- The dedicated M3 source worktree and local/remote branch were removed. Its exact 547,926,016-byte task-specific Gradle/TMP cache was deleted after confirming no Cargo/Gradle process remained. The shared cache root is 4,772,941,824 bytes; raw evidence logs remain under `/home/nico/.cache/rs-fabric-goal-m3/logs`.
- The post-cleanup census has 15 registered worktrees, 13 dirty / 285 status entries, and two clean. All are local under `/home/nico/dev`; the root plan files and existing Phase 8 conflict paths were preserved. Local storage reports 51 GiB free.
