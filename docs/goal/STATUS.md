# RS-Fabric Goal Status

Updated: 2026-10-19T10:39:33Z

- Base `main` SHA: `05c7b763fb89dfc756c07524a9efb9587e0efcb7`
- Working branch / worktree: `goal/m1-loaded-chunk-fixture` / `/run/media/nico/d/学校/app/rs-fabric-m1-loaded-chunk-fixture`
- Current milestone: M1 follow-up — deterministic persistence-probe chunk loading
- Merged PR: [#55](https://github.com/nico2525nn/rs-fabric/pull/55), squash merge `05c7b763fb89dfc756c07524a9efb9587e0efcb7`. Independent strict review of head `bff0b5db6a777038c832687ca6dfd6c51bb19a8a` found zero remaining findings and scored the PR 8/10; the reviewer did not run tests or Actions.
- Follow-up Draft PR: [#56](https://github.com/nico2525nn/rs-fabric/pull/56), branch `goal/m1-loaded-chunk-fixture`, source commit `db65aba8`, latest reviewed head `4a57c409b1b869a35d5f8e9a9b9dcbc1abbd1d73`. Strict review found that origin coordinates masked both `/forceload add` block-coordinate semantics and a stale GUI log expectation; the next review found persistence checks were reading the wrong region. The candidate uses a distant probe, verifies unload before every force-load, derives the GUI acknowledgement from the shared position, and derives/reports `region/r.1.-2.mca` from the probe chunk. Independent strict review of exact head `4a57c409` found zero findings and scored 8/10; 26 Python tests, `py_compile`, and `git show --check` passed on that same head. The reviewer did not run tests or Actions. The PR remains unmerged pending review of this ledger-updated head, merge, and post-merge integration checks.

## Progress

- M0 is complete and merged by PR #54. Its seven ledgers, plan copy, baseline checks, and limitations are recorded in this directory.
- Reviews of PR #55 heads `7ccad874` and `f162e112` found Mod snapshot/metadata binding, action-label, report-retention, and stale-ledger issues. The preceding fixes bind Fabric API metadata to immutable verified Mod bytes, distinguish protocol-client from server-console actions, and bound report retention to 256 entries. Commit `8ddf07da` serializes report allocation and retention and adds a 257-way concurrency/capacity regression; `bf7b74f1` bounds a test-only descriptor-inheritance retry without relaxing its final authority assertion. The latest local review finding was that the Java shutdown hook could outlive the supervisor's report lock. Commit `12c1c61a` passes that lock descriptor through the existing explicit child-FD handoff. Commit `957ca16f` makes the process regression deterministic: the child pauses at an stdin barrier while the reaper runs, then publishes the report before exit.
- Product source commit `957ca16f` passed three-cycle server and GUI smokes before merge. A post-merge run on the identical tree `05c7b763` failed at `setblock 0 90 0` with `That position is not loaded`; the fixture spawn was `(144,79,-288)`. Strict reviews found incorrect non-origin `/forceload` coordinates, a stale GUI acknowledgement, and persistence measurements taken from the wrong region. The current probe is `(512,90,-768)` in chunk `(32,-48)` and region `(1,-2)`. Every cycle confirms unloaded state before force-load and loaded state afterward; reports explicitly identify `region/r.1.-2.mca`. Current reports are under `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-loaded-chunk-fixture/final-region-report/`.
- The ordinary server smoke also passed three protocol-763 login/disconnect and stop/restart cycles. Server-console block set/verify operations are labeled separately from the protocol client's login/disconnect; duplicate-start refusal, EULA preservation, post-Mixin observer evidence, and unique current-run report paths passed. Final-head report is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-final-957ca16/server-report.json`.
- The Rust matrix passes on final product commit `957ca16f`: default tests (175 library, 4 binary, 1 CLI gate passed; 1 ignored), `jvm-callback` tests (181 library, 6 binary passed; 1 ignored), Clippy (exit 0 with existing 25 library / 29 test warning debt), release build, formatting, and whitespace checks. Python tests and syntax checks pass on `957ca16f` (19 unit tests). The exact logs and command environment are in the latest section of `VERIFICATION.md`. GitHub Actions were not run; all results are local.
- M1 remains open until PR #56's final ledger-updated head is independently reviewed with zero findings and merged, then the merged tree passes server and GUI integration checks. The source commit `db65aba8` passes all 26 Python tests, syntax and whitespace checks, and fresh three-cycle installed-server and real Prism GUI smokes. Each report explicitly names `region/r.1.-2.mca`; GUI cycles 2–3 observed the saved block after restart. Exact artifacts, review result, and capture times are in `VERIFICATION.md`.

## Not proved

- Rust Only or Hybrid as the ordinary production mode; a unified Rust/Fabric world; general Vanilla behavior; broad unknown Modpack compatibility; Create Hybrid; comparative performance; the M7 failure matrix; M10 soaks/cross-platform guarantees; release packaging or licensing.
- M2–M12 acceptance. No short Phase, GUI run, or long process run substitutes for their specified evidence.
- GitHub Actions were not run for M1. Local results are not described as hosted CI results.

## Environment and evidence

- Linux x86_64; Rust/Cargo 1.98.1; build-host OpenJDK 25.0.4.1; runtime Temurin Java 17.0.20.1; Gradle Wrapper 9.8.1.
- Cargo/Gradle caches, reports, screenshots, logs, and `TMPDIR` are on persistent storage under `/home/nico/.cache/rs-fabric-goal-m1` or `/run/media/nico/d/学校/app/rs-fabric-cache`; no large artifact or cache was placed in `/tmp`.
- The installed-server fixture is isolated and marked at `/home/nico/.cache/rs-fabric-goal-m1/fabric-installation-fixture`; the dedicated Prism instance is separately marked under the Prism data root. No repository user world is used.

## Next executable actions

1. Record the latest review and exact-head local checks, synchronize the PR description with the resulting pushed head, and obtain a clean independent strict review of that exact final head.
2. Merge only after the exact-head gate is clear, then verify that main contains the reviewed tree and repeat server/GUI integration checks.
3. Start M2 on its existing dedicated worktree only after the M1 correction is cleanly merged. Continue M2–M12 in dependency order and keep this Goal active through M12 same-RC acceptance.

## Recovery notes

- `PLAN.md` remains the architecture source. `docs/goal/MASTER_PLAN.md` is the byte-for-byte M0–M12 plan copy. The original `PLAN2.md` remains untouched.
- This follow-up starts at M1 merge `05c7b763fb89dfc756c07524a9efb9587e0efcb7`; main was not directly modified. The separate M2 worktree `goal/m2-vanilla-matrix` is clean but still based on the prior main. Leave it untouched until M1 follow-up is merged, then fast-forward it to the new main.
- Keep raw Prism logs and account data local. The committed ledger contains test scope and sanitized results only.
- Keep the Goal active through M12's same-RC acceptance audit.
