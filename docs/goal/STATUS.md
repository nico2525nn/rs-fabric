# RS-Fabric Goal Status

Updated: 2026-10-19T04:27:56Z
Base main SHA: `672c5d30c30a9efa5a41c5a5832b41658cca9a84`
Working branch / worktree: `goal/m0-baseline` / `/run/media/nico/d/学校/app/rs-fabric-m0-baseline`
Open Draft PR: [#54](https://github.com/nico2525nn/rs-fabric/pull/54). Exact head `46f8c88fdf95eafe4598d5aa30ba1899f5b3e09c` passed the final local workflow-equivalent matrix; the following ledger update records that run and must receive an exact-head review before merge.
Current milestone: M0 — baseline and risk ledger
Last verified merge: PR #53 at `672c5d30c30a9efa5a41c5a5832b41658cca9a84`

## What is proved (exact scope / environment)

- The latest fetched `origin/main` is `672c5d30`; the old `rs-fabric-phase4` worktree is clean but 103 commits behind and is not used for work.
- `cargo test --locked -p rs-fabric-runtime` passed on Linux x86_64, Rust 1.98.1, at this base: 156 library tests, 4 binary tests, and 1 CLI feature-gate test passed; 1 generated-Gradle-input test was intentionally ignored. The durable log is under `rs-fabric-cache/goal-m0-baseline/logs/`.
- `cargo test --locked --features jvm-callback -p rs-fabric-runtime` passed: 162 library and 6 binary tests passed; 1 generated-input test was intentionally ignored. Clippy completed with exit 0 and reported 26 library / 30 test lints, recorded as existing warning debt.
- `cargo fmt --all -- --check`, the pinned Fabric frontend's `./gradlew ... clean test build` (55 tasks), and the small Python smoke-selection suite (13 tests) passed.
- `scripts/phase1-smoke.py` passed against a freshly started local Rust server on a random loopback port: protocol 763 status/login, compression, 49 chunks, and Keep Alive. The harness terminated the process after the check.
- `scripts/phase4-smoke.py --include-phase8-runtime-guard` passed through real Fabric/Mixin server startup and the Phase 4–8 guard fixtures: no-op/native dispatch stayed at zero; Hybrid ticks ran against the same `MinecraftServer` identity; Java-owned block-entity, stable-handle and contamination probes passed; the unplanned runtime class definition latched a FullJava requirement, closed dispatch and stopped the server. The concurrent protocol-763 probes passed. This is bounded fixture evidence, not general world-authority or Mod compatibility proof.
- `scripts/phase8-launch-attestation-smoke.py` passed after explicitly selecting the required Java 25 Gradle host and Java 17 runtime toolchain. Gradle generated the launch configuration and the production Rust resolver accepted its attestation.
- `scripts/phase8-full-java-smoke.py` passed on Linux: a real Fabric 0.19.5 / Minecraft 1.20.1 server loaded 49 mods, accepted protocol-763 status/login, saved/reconnected player state, passed parent-death checkpoint checks, rejected a duplicate runtime and session-path replacement, and rejected a post-Mixin decoy. These are pinned FullJava safety fixtures, not evidence for Rust Only, Hybrid, Create, or broad compatibility.
- `scripts/phase8-promotion-smoke.py` passed on PR head `f8f630f2f5a2b245fb7337f24055f692e3f59fd5` with exit code 0. On one pinned Linux fixture, Hybrid saved world state at sequence 41; FullJava reopened the same world inode and restored a player with 3 diamonds while the authority lease remained held across the handoff. The smoke also refused an unpinned profile before world claim, refused a Modpack fingerprint change before FullJava restart, and kept the world closed after injected save-proof rejection. A runtime-class guard latched FullJava and stopped the Hybrid worker. This is one fixed-profile successful run with targeted refusal fixtures; it does not prove three repeated promotions, two allowed Mod profiles, normal-selector promotion, or the complete OS-level write/crash/timeout matrix.
- `scripts/phase9-create-smoke.py` passed with Create Fabric `6.0.8.1+build.1744-mc1.20.1` at the pinned SHA-512. The dedicated Fabric server loaded Create and measured an actual creative motor/shaft at 16.0 RPM across two network ticks in a new fixture, then found the persisted motor network at 16.0 RPM on restart. The smoke also completed its FullJava authority/path-adversary checks. This proves only the fixed Create FullJava fixture; it does not prove Create Hybrid. The log includes duplicate Night Config class and absent client/FTBChunks mixin target warnings; the fixture still loaded and passed, and the warnings are kept visible for M8 compatibility triage.
- `scripts/phase10-create-spatial-smoke.py` passed with the same pinned Create hash. Real `com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity` registration was admitted as `create:motor`; three motors across three chunks went through replacement, unclassified-furnace negative coverage, removal, and full contamination cleanup. A second Fabric startup verified the persisted motor type/location and removal checkpoint. Hybrid callback and protocol-763 probes passed concurrently. This remains a fixed type/spatial probe, not general Create Hybrid simulation or one shared Rust/Java game world.
- `scripts/phase4-smoke.py --phase11-only` passed on PR head `b46b7b6a93fbe89996fa9d6b1cdac9e0363a2e6e` with Create Fabric pinned by SHA-512 `6edaddb93bc87bf8204376d3ceddd3e3dfec1d716556a5925802f2ade59ce5a660ded50088fa94188842ff83fc29445363dfa5d423e425b1574092833b6fa896`. The live Create fixture measured 64- and 1024-member stress reductions, checked raw float-bit parity on finite and non-finite cases, recorded 6,676 native calls, cleaned its fixture, and completed Create Hybrid spatial checks plus concurrent protocol-763 login/chunk traffic. At both sizes the Rust snapshot/JNI candidate was slower than the Create Java method and the Java kernel-only path; it remains disconnected from production. Full numbers and limits are in `PERFORMANCE.md`.
- At PR head `46f8c88fdf95eafe4598d5aa30ba1899f5b3e09c`, the final local workflow-equivalent matrix passed: Rust formatting, Clippy (exit 0, with the existing 26 library / 30 test warnings), default and `jvm-callback` Rust tests (156+4+1 and 162+6 passed; one ignored generated-input test in each library suite), Gradle `clean test build` (55 tasks), 13 Python selection tests, syntax compilation of seven smoke runners, and actionlint 1.7.12. Per-command UTC log capture times and paths are in `VERIFICATION.md`. The run introduced only an empty generated `fabric-frontend/logs/latest.log`, which was removed.
- Local `actionlint` 1.7.12 caught and then cleared the new workflow's invalid `runner.temp` expressions in job-level `env`; the current workflow file passes actionlint. Its release archive SHA-256 matched the published checksum.
- Gradle Wrapper reports 9.8.1 on JDK 25.0.4.1. Temurin JDK 17.0.20.1 and JDK 25 are available. Caches and temporary files are directed to the D-drive `rs-fabric-cache`.
- Repository visibility is public; `licenseInfo` is null, no top-level `README` or `LICENSE` is in the main tree, and no GitHub release is listed.
- The ordinary `--select-launch` selector currently returns `FullJava` unconditionally. Rust protocol, embedded Fabric, and the FullJava child are separate runtime paths; Phase 4 does not prove a single shared Minecraft world.
- M0's baseline, risk ledger, workflow validation, and bounded integration evidence are assembled. The milestone remains in progress until the final ledger commit is independently reviewed and PR #54 is merged. Historical Phase 1–12 claims are summarized with their exact limits in `COMPATIBILITY.md`; they are not treated as new verification on this goal.

## What is NOT proved

- GitHub Actions did not run for the final local matrix; the manual workflow has local actionlint evidence only. An independent strict review of exact PR head `46f8c88fdf95eafe4598d5aa30ba1899f5b3e09c` scored 8.8/10 with no actionable findings and rated it merge-ready. Since this ledger is being updated after that review, the resulting exact head still needs a final independent review.
- Ordinary RUST_ONLY and HYBRID selection, one integrated world authority, general Vanilla gameplay, general Mod compatibility, Create Hybrid, production promotion through the ordinary selector, comparative server performance, fault recovery coverage, endurance, and release readiness are not proven.
- No milestone after M0 is complete.

## In progress

- Completing the M0 ledger update, independent exact-head review, and PR integration. Phase 11 completed on PR head `b46b7b6a`; its failed first invocation (missing the explicit pinned Create environment) is retained separately from the successful run. Phase 8 promotion completed on `f8f630f2`; all logs are on the persistent D-drive cache. Phase 9's first invocation was rejected before Minecraft startup because the mounted D-drive XDG cache parent is mode `0777`; the production snapshot code correctly requires a private cache parent. The retry used the default private persistent `$HOME/.cache` only for launch snapshots and passed.
- The seven persistent goal ledgers are in place; `MASTER_PLAN.md` matches the untracked source plan by SHA-256. The new fast-check workflow is restricted to `workflow_dispatch`; a push-time zero-job failure was observed because the first draft used an invalid context, then the workflow was corrected and linted locally. No Action job ran and no rerun is planned for M0.
- Independent strict review of PR #54 head `2bdeae5d` scored 7.5/10 and found one P2: several verification rows lacked UTC capture timestamps. UTC capture timestamps were added, and review of `46f8c88f` scored 8.8/10 with no actionable findings. The final local matrix has since passed at that head; its evidence is being committed and requires one more exact-head review before merge.
- Existing PR #9/#35/#37/#39 dispositions are recorded in `DECISIONS.md`; their GitHub state was not changed during M0.

## Blockers / risks

- Major work remains in M3–M12; see `BLOCKERS.md`.
- Public distribution is blocked on an owner-approved project license. No license has been inferred or added.
- Existing draft PRs are stale or stacked; their disposition is recorded in `DECISIONS.md`.
- D-drive has 74 GiB free (85% used). Existing Rust/Gradle artifacts already consume substantial space; use the shared persistent cache and inspect free space after major builds.

## Tests on baseline product code and PR ledger heads

- The PR changes contain no Rust or Java product implementation. Existing baseline matrix checks use source tree `672c5d30c30a9efa5a41c5a5832b41658cca9a84`; the Phase 11 and Phase 8 live runs used PR ledger heads `b46b7b6a93fbe89996fa9d6b1cdac9e0363a2e6e` and `f8f630f2f5a2b245fb7337f24055f692e3f59fd5`. Exact commands and logs are in `VERIFICATION.md`.
- No-JNI and JNI Rust unit tests, Clippy, frontend build/tests, Python selection tests, and the bounded Phase 1 live client are recorded under `logs/` on the persistent D-drive cache.
- Phase4 runtime-guard, generated launch-attestation acceptance, bounded FullJava world-authority/recovery probes, Create FullJava kinetic fixture, Create type/spatial Hybrid fixture with persisted-world reload, Phase 11 Create stress benchmark, and Phase 8 promotion checks passed locally. Phase 8 tested one pinned promotion and targeted unpinned/profile-change/save-proof refusal cases. On PR head `2bdeae5d`, actionlint, `cargo fmt --all -- --check`, the 13-test Python selection suite, and syntax compilation of seven smoke runners passed again; their logs end in `-final.log`. The first Phase 9 attempt failed its private-cache precondition before Minecraft startup; the retry passed without weakening that check. The first Phase 11 invocation also stopped before its benchmark because its direct command omitted the explicit Create pin; the successful retry supplied the pinned jar and digest. Current source tree remains the baseline product code from main; PR commits so far update goal ledgers and the manual-only workflow.
- GitHub run `39195786338` was created on the branch push and failed with zero jobs, zero check runs, and no retrievable log. Local actionlint identified the invalid job-level `runner` context used by that draft; it is now moved into a setup step using `RUNNER_TEMP`/`GITHUB_ENV`. GitHub supplied no run diagnostic, so the exact platform-side failure remains unconfirmed. No Actions rerun or manual dispatch has been made.

## Next three executable actions

1. Commit and push this final-matrix evidence to PR #54.
2. Obtain an independent strict review of the exact updated PR head, including the complete diff against main, workflow behavior, plan fidelity, and evidence accuracy; resolve findings and rerun affected local checks.
3. If review and local checks are clean, mark PR #54 ready and merge the M0 ledger PR; keep the Goal active and continue with M1.

## Recovery notes

- The source `PLAN2.md` is an untracked user file in the original workspace and remains untouched. `MASTER_PLAN.md` was copied byte-for-byte; SHA-256 is recorded in `VERIFICATION.md`.
- Restart from this worktree and branch. Logs/cache are under `/run/media/nico/d/学校/app/rs-fabric-cache/goal-m0-baseline/`; no large build output is written to `/tmp`.
- Do not start feature implementation until M0 exits; do not mark the Goal complete until every M12 acceptance item is proven on one release candidate head.
