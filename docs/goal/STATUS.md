# RS-Fabric Goal Status

Updated: 2026-10-19T09:03:41Z

- Base `main` SHA: `0cef42e446e686172fa615b81253b618a5e35fda`
- Working branch / worktree: `goal/m1-fulljava` / `/run/media/nico/d/学校/app/rs-fabric-m1-fulljava`
- Current milestone: M1 — installed FULL_JAVA launch path
- Draft PR: [#55](https://github.com/nico2525nn/rs-fabric/pull/55). The last remotely verified head is `f162e1122bb8aa6165b330c23e9da6dfba13de3d`; local commits `8ddf07da` and `bf7b74f1` fix the remaining report-retention race and a parallel test flake. Ledger updates are being prepared before pushing the source and evidence together. Do not merge until a fresh independent review of the exact pushed head has no findings.
- Last verified merge: PR [#54](https://github.com/nico2525nn/rs-fabric/pull/54), merged at `114962f4b179c7136ca0ef0be232887c47e6310d`; merge commit is the base SHA above.

## Progress

- M0 is complete and merged by PR #54. Its seven ledgers, plan copy, baseline checks, and limitations are recorded in this directory.
- Independent review of PR #55 head `7ccad874` found three issues: observer reports accumulated in the launch snapshot cache, server-console world checks were labeled as client reads, and Fabric API metadata could disagree with the copied Mod bytes. The prior fixes move reports into a separate private directory, bind API metadata to the verified snapshot, and report server and client actions separately. Review of `f162e112` then found that the 256-report policy was not a hard bound under concurrent launches and that the ledger was stale. Commit `8ddf07da` reserves report paths under a shared allocation lock, holds each reservation for the supervised child lifetime, counts active launches against the retention limit, and adds a 257-way concurrent capacity/cleanup regression test. Commit `bf7b74f1` bounds retries for one test-only fork/exec descriptor inheritance race while preserving the final authority assertion.
- The real GUI-client acceptance now passes locally on this worktree. A licensed Minecraft 1.20.1 Prism instance connected through the GUI to the marked installed Fabric server for three cycles. GUI commands changed and queried a block; cycles 2–3 verified the same block after restart; server logs show successful world and player saves; and each cycle ran real Fabric/Mixin with the pinned probe Mod. Latest evidence is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-observer-reservation-gui-report.json` with three XWD captures and `m1-gui-server-run-{1,2,3}.log`. No Prism credentials or raw account logs are committed.
- A fresh ordinary installed-server integration run also passed three protocol-763 login/disconnect and server stop/restart cycles. The server console, not the protocol client, set the initial block and verified its saved state. Duplicate-start refusal, EULA preservation, post-Mixin observer evidence, and per-launch report paths passed. Latest evidence is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-observer-reservation-server-final-report.json`.
- The current source tree passes default Rust tests twice (174 library, 4 binary, 1 CLI gate; 1 ignored), `jvm-callback` Rust tests (180 library, 6 binary; 1 ignored), Clippy (exit 0 with 25 library/29 test warnings in existing lint debt), release build, `cargo fmt`, both real server smokes, and three real GUI-client save/restart/reconnect cycles. The Python suite (19 tests and compilation) passed on the preceding source commit; the current changes are Rust-only. GitHub Actions were not run; all checks were local.
- M1 is not complete yet. The report-reservation source fix and test-hardening commit are local and not yet pushed; ledger updates and a new independent strict review of the resulting exact PR head remain. Keep PR #55 Draft and unmerged until that review has no findings and M1 evidence remains valid on the reviewed head.

## Not proved

- Rust Only or Hybrid as the ordinary production mode; a unified Rust/Fabric world; general Vanilla behavior; broad unknown Modpack compatibility; Create Hybrid; comparative performance; the M7 failure matrix; M10 soaks/cross-platform guarantees; release packaging or licensing.
- M2–M12 acceptance. No short Phase, GUI run, or long process run substitutes for their specified evidence.
- GitHub Actions were not run for M1. Local results are not described as hosted CI results.

## Environment and evidence

- Linux x86_64; Rust/Cargo 1.98.1; build-host OpenJDK 25.0.4.1; runtime Temurin Java 17.0.20.1; Gradle Wrapper 9.8.1.
- Cargo/Gradle caches, reports, screenshots, logs, and `TMPDIR` are on persistent storage under `/home/nico/.cache/rs-fabric-goal-m1` or `/run/media/nico/d/学校/app/rs-fabric-cache`; no large artifact or cache was placed in `/tmp`.
- The installed-server fixture is isolated and marked at `/home/nico/.cache/rs-fabric-goal-m1/fabric-installation-fixture`; the dedicated Prism instance is separately marked under the Prism data root. No repository user world is used.

## Next executable actions

1. Commit the updated verification/status/blocker ledgers separately, then push the source and ledger commits to PR #55.
2. Obtain an independent strict review of the exact pushed head. Fix any finding, repeat affected verification, and request another exact-head review before marking the PR ready or merging.
3. Continue M2 through M12 in dependency order on dedicated work branches/worktrees, updating the durable ledgers after each implementation and verification step. Keep this Goal active until M12's same-release-candidate acceptance is proved.

## Recovery notes

- `PLAN.md` remains the architecture source. `docs/goal/MASTER_PLAN.md` is the byte-for-byte M0–M12 plan copy. The original `PLAN2.md` remains untouched.
- This branch starts at M0 merge `0cef42e446e686172fa615b81253b618a5e35fda`; the currently pushed PR head is `7ccad874`. Main was not directly modified. Continue from the isolated M1 worktree.
- Keep raw Prism logs and account data local. The committed ledger contains test scope and sanitized results only.
- Keep the Goal active through M12's same-RC acceptance audit.
