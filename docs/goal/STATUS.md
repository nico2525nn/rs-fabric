# RS-Fabric Goal Status

Updated: 2026-10-19T12:06:44Z

- Base `main` SHA: `ed13a88442080215aa0408bf3dc2c1e258271258`
- Working branch / worktree: `goal/m2-vanilla-matrix` / `/run/media/nico/d/学校/app/rs-fabric-m2-vanilla-matrix`
- Current milestone: M2 review corrections pass the full local Python/Rust gates and dirty-tree Java/Rust plus real-client integration. Commit/push, clean exact-head rerun, zero-finding independent re-review, and merge remain.
- Merged PR: [#55](https://github.com/nico2525nn/rs-fabric/pull/55), squash merge `05c7b763fb89dfc756c07524a9efb9587e0efcb7`. Independent strict review of head `bff0b5db6a777038c832687ca6dfd6c51bb19a8a` found zero remaining findings and scored the PR 8/10; the reviewer did not run tests or Actions.
- Merged M1 follow-up PR: [#56](https://github.com/nico2525nn/rs-fabric/pull/56), reviewed head `bb1a0afbc33e1fc686967c8a672b7eef8f1296fb`, squash merge `0478f67899d99e9d9c55afb646db3b4162ea9c9c`. Independent exact-head strict review found zero findings and scored 8/10. The probe is `(512,90,-768)` in chunk `(32,-48)` and region `(1,-2)`; both runners check the unloaded/load transition and report `region/r.1.-2.mca`. Server and real Prism GUI integrations were repeated after merge on the same Git tree. Evidence and the build-artifact correction are in `VERIFICATION.md`.

## Progress

- M0 is complete and merged by PR #54. Its seven ledgers, plan copy, baseline checks, and limitations are recorded in this directory.
- Reviews of PR #55 heads `7ccad874` and `f162e112` found Mod snapshot/metadata binding, action-label, report-retention, and stale-ledger issues. The preceding fixes bind Fabric API metadata to immutable verified Mod bytes, distinguish protocol-client from server-console actions, and bound report retention to 256 entries. Commit `8ddf07da` serializes report allocation and retention and adds a 257-way concurrency/capacity regression; `bf7b74f1` bounds a test-only descriptor-inheritance retry without relaxing its final authority assertion. The latest local review finding was that the Java shutdown hook could outlive the supervisor's report lock. Commit `12c1c61a` passes that lock descriptor through the existing explicit child-FD handoff. Commit `957ca16f` makes the process regression deterministic: the child pauses at an stdin barrier while the reaper runs, then publishes the report before exit.
- Product source commit `957ca16f` passed three-cycle server and GUI smokes before merge. A post-merge run on the identical tree `05c7b763` failed at `setblock 0 90 0` with `That position is not loaded`; the fixture spawn was `(144,79,-288)`. Strict reviews found incorrect non-origin `/forceload` coordinates, a stale GUI acknowledgement, and persistence measurements taken from the wrong region. The current probe is `(512,90,-768)` in chunk `(32,-48)` and region `(1,-2)`. Every cycle confirms unloaded state before force-load and loaded state afterward; reports explicitly identify `region/r.1.-2.mca`. Current reports are under `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-loaded-chunk-fixture/final-region-report/`.
- The ordinary server smoke also passed three protocol-763 login/disconnect and stop/restart cycles. Server-console block set/verify operations are labeled separately from the protocol client's login/disconnect; duplicate-start refusal, EULA preservation, post-Mixin observer evidence, and unique current-run report paths passed. Final-head report is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-final-957ca16/server-report.json`.
- The Rust matrix passes on final product commit `957ca16f`: default tests (175 library, 4 binary, 1 CLI gate passed; 1 ignored), `jvm-callback` tests (181 library, 6 binary passed; 1 ignored), Clippy (exit 0 with existing 25 library / 29 test warning debt), release build, formatting, and whitespace checks. Python tests and syntax checks pass on `957ca16f` (19 unit tests). The exact logs and command environment are in the latest section of `VERIFICATION.md`. GitHub Actions were not run; all results are local.
- M1 follow-up is complete: PR #56 was exact-head reviewed and merged, then tree `402ed681d2693b4dd0e41ada3a27e849851f7e74` on `main` passed a clean Gradle `test build` and three-cycle installed Fabric/Mixin server and licensed Prism GUI rechecks using artifacts rebuilt from that tree. Both reports identify `region/r.1.-2.mca`; GUI cycles 2–3 verify the persisted block after restart. Full results and the initial stale-artifact/precondition diagnostics are recorded in `VERIFICATION.md`.
- M2 implements a feature-level Network/World/Gameplay matrix for every M2 row. The first exact PR head `134bc89f23c7e655027d8e66dbebd54a2061026c` passed its initial local gates, but strict review scored it 3/10 with eight findings. Corrections now downgrade WLD-15/WLD-16/GP-10 to `UNPROVEN`, cite real Java client evidence for Java compatibility rows, cap protocol frames/decompression/retained diagnostics, isolate real-client GUI work on a private Xvfb display, and supervise the Java, harness, and dedicated Prism process groups. On the corrected dirty worktree, all 56 Python tests, both Rust test configurations, Clippy, formatting, release build, three Java and three Rust Protocol 763 cycles, and a visually inspected licensed Prism screenshot passed. The report is `/home/nico/.cache/rs-fabric-goal-m2/reports/m2-review-fixes-working-tree-r4-report.json`; the Rust screenshot hash is `357cf26b29005767b7613f5719176269d404d9405b590340be4516ea09a9d620`. This proves only the bounded offline protocol/client path, not terrain parity or general Vanilla gameplay.
- The correction code and updated ledgers remain uncommitted in the dedicated worktree based on `origin/main` `ed13a88442080215aa0408bf3dc2c1e258271258`. PR #58 remains open Draft on `goal/m2-vanilla-matrix`. `PLAN.md` is unchanged. The clean exact pushed head and independent zero-finding strict review are still required before merge.

## Not proved

- Rust Only or Hybrid as the ordinary production mode; a unified Rust/Fabric world; general Vanilla behavior; broad unknown Modpack compatibility; Create Hybrid; comparative performance; the M7 failure matrix; M10 soaks/cross-platform guarantees; release packaging or licensing.
- M2's corrected implementation on an exact clean pushed PR head, and M3–M12 acceptance on their final pushed/merged heads and the same M12 release candidate. No short Phase, GUI run, or long process run substitutes for later milestone evidence.
- GitHub Actions were not run for M1. Local results are not described as hosted CI results.

## Environment and evidence

- Linux x86_64; Rust/Cargo 1.98.1; build-host OpenJDK 25.0.4.1; runtime Temurin Java 17.0.20.1; Gradle Wrapper 9.8.1.
- Cargo/Gradle caches, reports, screenshots, logs, and `TMPDIR` are on persistent storage under `/home/nico/.cache/rs-fabric-goal-m1` or `/run/media/nico/d/学校/app/rs-fabric-cache`; no large artifact or cache was placed in `/tmp`.
- The installed-server fixture is isolated and marked at `/home/nico/.cache/rs-fabric-goal-m1/fabric-installation-fixture`; the dedicated Prism instance is separately marked under the Prism data root. No repository user world is used.

## Next executable actions

1. Commit and push the validated M2 corrections on PR #58, then rerun the complete bounded gates on the exact clean pushed head with Actions minimized.
2. Obtain zero-finding independent strict review of that exact head, update final evidence, and merge PR #58 only after every finding is closed.
3. Continue M3–M12 in dependency order using separate worktrees/PRs; keep the Goal active through M12's same-RC acceptance audit.

## Recovery notes

- `PLAN.md` remains the architecture source. `docs/goal/MASTER_PLAN.md` is the byte-for-byte M0–M12 plan copy. The original `PLAN2.md` remains untouched.
- M1 follow-up #56 was merged at `0478f678`, M1 evidence PR #57 was merged as `ed13a884`, and `main` was not directly modified for M2. The dedicated M2 worktree remains isolated; PR #58's initial head is pushed while its review corrections are currently local.
- Keep raw Prism logs and account data local. The committed ledger contains test scope and sanitized results only.
- Keep the Goal active through M12's same-RC acceptance audit.
