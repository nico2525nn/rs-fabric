# RS-Fabric Goal Status

Updated: 2026-10-19T09:42:04Z

- Base `main` SHA: `0cef42e446e686172fa615b81253b618a5e35fda`
- Working branch / worktree: `goal/m1-fulljava` / `/run/media/nico/d/学校/app/rs-fabric-m1-fulljava`
- Current milestone: M1 — installed FULL_JAVA launch path
- Draft PR: [#55](https://github.com/nico2525nn/rs-fabric/pull/55). Product commits `12c1c61a`, `b6e6ca97`, and `957ca16f` are pushed; the report-reservation process regression uses a deterministic stdin barrier. The strict review of prior head `ce470ed4` found only stale push-state wording in the ledgers; no source or verification defect. This update replaces that wording. Keep the PR Draft and unmerged until the latest pushed head has a clean independent review.
- Last verified merge: PR [#54](https://github.com/nico2525nn/rs-fabric/pull/54), merged at `114962f4b179c7136ca0ef0be232887c47e6310d`; merge commit is the base SHA above.

## Progress

- M0 is complete and merged by PR #54. Its seven ledgers, plan copy, baseline checks, and limitations are recorded in this directory.
- Reviews of PR #55 heads `7ccad874` and `f162e112` found Mod snapshot/metadata binding, action-label, report-retention, and stale-ledger issues. The preceding fixes bind Fabric API metadata to immutable verified Mod bytes, distinguish protocol-client from server-console actions, and bound report retention to 256 entries. Commit `8ddf07da` serializes report allocation and retention and adds a 257-way concurrency/capacity regression; `bf7b74f1` bounds a test-only descriptor-inheritance retry without relaxing its final authority assertion. The latest local review finding was that the Java shutdown hook could outlive the supervisor's report lock. Commit `12c1c61a` passes that lock descriptor through the existing explicit child-FD handoff. Commit `957ca16f` makes the process regression deterministic: the child pauses at an stdin barrier while the reaper runs, then publishes the report before exit.
- The exact pushed source tree now passes a three-cycle ordinary Fabric/Mixin server smoke and a three-cycle real Prism GUI client smoke. The GUI client changed and queried a block through chat; cycles 2–3 confirmed it after restart, and each cycle saved player/world data and reported post-Mixin evidence. The probe block now uses the initially loaded spawn chunk; this fixed an observed fixture assumption that had made an earlier run fail with `That position is not loaded`. Final-head reports and screenshots are under `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-final-957ca16/`.
- The ordinary server smoke also passed three protocol-763 login/disconnect and stop/restart cycles. Server-console block set/verify operations are labeled separately from the protocol client's login/disconnect; duplicate-start refusal, EULA preservation, post-Mixin observer evidence, and unique current-run report paths passed. Final-head report is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-final-957ca16/server-report.json`.
- The Rust matrix passes on final product commit `957ca16f`: default tests (175 library, 4 binary, 1 CLI gate passed; 1 ignored), `jvm-callback` tests (181 library, 6 binary passed; 1 ignored), Clippy (exit 0 with existing 25 library / 29 test warning debt), release build, formatting, and whitespace checks. Python tests and syntax checks pass on `957ca16f` (19 unit tests). The exact logs and command environment are in the latest section of `VERIFICATION.md`. GitHub Actions were not run; all results are local.
- M1 remains open until PR #55 passes the exact-head strict-review gate and is merged. Keep the PR Draft while any review finding remains; repeat affected local verification after each fix.

## Not proved

- Rust Only or Hybrid as the ordinary production mode; a unified Rust/Fabric world; general Vanilla behavior; broad unknown Modpack compatibility; Create Hybrid; comparative performance; the M7 failure matrix; M10 soaks/cross-platform guarantees; release packaging or licensing.
- M2–M12 acceptance. No short Phase, GUI run, or long process run substitutes for their specified evidence.
- GitHub Actions were not run for M1. Local results are not described as hosted CI results.

## Environment and evidence

- Linux x86_64; Rust/Cargo 1.98.1; build-host OpenJDK 25.0.4.1; runtime Temurin Java 17.0.20.1; Gradle Wrapper 9.8.1.
- Cargo/Gradle caches, reports, screenshots, logs, and `TMPDIR` are on persistent storage under `/home/nico/.cache/rs-fabric-goal-m1` or `/run/media/nico/d/学校/app/rs-fabric-cache`; no large artifact or cache was placed in `/tmp`.
- The installed-server fixture is isolated and marked at `/home/nico/.cache/rs-fabric-goal-m1/fabric-installation-fixture`; the dedicated Prism instance is separately marked under the Prism data root. No repository user world is used.

## Next executable actions

1. Keep PR #55 Draft until the latest pushed SHA has an independent strict review with zero findings; after any finding, fix it, repeat affected checks locally, and review the new exact SHA.
2. After the review gate is clear, merge PR #55 and verify the merged integration locally.
3. Continue M2 through M12 in dependency order on dedicated work branches/worktrees, updating the durable ledgers after each implementation and verification step. Keep this Goal active until M12's same-release-candidate acceptance is proved.

## Recovery notes

- `PLAN.md` remains the architecture source. `docs/goal/MASTER_PLAN.md` is the byte-for-byte M0–M12 plan copy. The original `PLAN2.md` remains untouched.
- This branch starts at M0 merge `0cef42e446e686172fa615b81253b618a5e35fda`; main was not directly modified. The M1 product and its verification ledgers are on the isolated `goal/m1-fulljava` branch. Before merge, compare the strict review with the latest PR head.
- Keep raw Prism logs and account data local. The committed ledger contains test scope and sanitized results only.
- Keep the Goal active through M12's same-RC acceptance audit.
