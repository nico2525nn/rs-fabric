# RS-Fabric Goal Status

Updated: 2026-10-19T08:33:36Z

- Base `main` SHA: `0cef42e446e686172fa615b81253b618a5e35fda`
- Working branch / worktree: `goal/m1-fulljava` / `/run/media/nico/d/学校/app/rs-fabric-m1-fulljava`
- Current milestone: M1 — installed FULL_JAVA launch path
- Draft PR: [#55](https://github.com/nico2525nn/rs-fabric/pull/55), currently pushed at `7ccad874e0e5fc4ad40e7eee9e9c62fdad69e391`; verified code fix commit `22162d4a` and evidence-ledger changes are local and need a push and exact-head review.
- Last verified merge: PR [#54](https://github.com/nico2525nn/rs-fabric/pull/54), merged at `114962f4b179c7136ca0ef0be232887c47e6310d`; merge commit is the base SHA above.

## Progress

- M0 is complete and merged by PR #54. Its seven ledgers, plan copy, baseline checks, and limitations are recorded in this directory.
- Independent review of PR #55 head `7ccad874` found three issues: observer reports accumulated in the launch snapshot cache, server-console world checks were labeled as client reads, and Fabric API metadata could disagree with the copied Mod bytes. The local fixes move reports into a separate private directory with 256-report retention, bind API metadata to the verified snapshot, and report server and client actions separately.
- The real GUI-client acceptance now passes locally on this worktree. A licensed Minecraft 1.20.1 Prism instance connected through the GUI to the marked installed Fabric server for three cycles. GUI commands changed and queried a block; the same block was queried again after each restart; server logs show successful world and player saves; and each cycle ran real Fabric/Mixin with the pinned probe Mod. Evidence is in `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-review-fix-gui-report.json`, the three `m1-gui-server-run-*.log` files, and the screenshots. No Prism credentials or raw account logs are committed.
- A fresh ordinary installed-server integration run also passed three protocol-763 login/disconnect and server stop/restart cycles. The server console, not the protocol client, set the initial block and verified its saved state. Duplicate-start refusal, EULA preservation, post-Mixin observer evidence, and per-launch report paths passed. See `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-review-fix-server-report.json`.
- The current local tree passes default Rust tests (172 library, 4 binary, 1 CLI gate; 1 ignored), `jvm-callback` Rust tests (178 library, 6 binary; 1 ignored), Clippy (exit 0 with the documented existing lint warnings), release build, all 19 Python tests and Python compilation, both real server smokes, and GUI acceptance. GitHub Actions were not run; all checks were local.
- M1 is not complete yet. The implementation/evidence changes have not been committed or pushed, and an independent strict review of the resulting exact PR head is still required. Keep PR #55 Draft and unmerged until that review has no unresolved findings and all M1 evidence remains valid on the reviewed head.

## Not proved

- Rust Only or Hybrid as the ordinary production mode; a unified Rust/Fabric world; general Vanilla behavior; broad unknown Modpack compatibility; Create Hybrid; comparative performance; the M7 failure matrix; M10 soaks/cross-platform guarantees; release packaging or licensing.
- M2–M12 acceptance. No short Phase, GUI run, or long process run substitutes for their specified evidence.
- GitHub Actions were not run for M1. Local results are not described as hosted CI results.

## Environment and evidence

- Linux x86_64; Rust/Cargo 1.98.1; build-host OpenJDK 25.0.4.1; runtime Temurin Java 17.0.20.1; Gradle Wrapper 9.8.1.
- Cargo/Gradle caches, reports, screenshots, logs, and `TMPDIR` are on persistent storage under `/home/nico/.cache/rs-fabric-goal-m1` or `/run/media/nico/d/学校/app/rs-fabric-cache`; no large artifact or cache was placed in `/tmp`.
- The installed-server fixture is isolated and marked at `/home/nico/.cache/rs-fabric-goal-m1/fabric-installation-fixture`; the dedicated Prism instance is separately marked under the Prism data root. No repository user world is used.

## Next executable actions

1. Commit the evidence-ledger update separately from implementation commit `22162d4a`, then push both commits to PR #55.
2. Obtain an independent strict review of that exact pushed head. Fix any finding, repeat affected verification, and request another exact-head review before marking the PR ready or merging.
3. Continue M2 through M12 in dependency order on dedicated work branches/worktrees, updating the durable ledgers after each implementation and verification step. Keep this Goal active until M12's same-release-candidate acceptance is proved.

## Recovery notes

- `PLAN.md` remains the architecture source. `docs/goal/MASTER_PLAN.md` is the byte-for-byte M0–M12 plan copy. The original `PLAN2.md` remains untouched.
- This branch starts at M0 merge `0cef42e446e686172fa615b81253b618a5e35fda`; the currently pushed PR head is `7ccad874`. Main was not directly modified. Continue from the isolated M1 worktree.
- Keep raw Prism logs and account data local. The committed ledger contains test scope and sanitized results only.
- Keep the Goal active through M12's same-RC acceptance audit.
