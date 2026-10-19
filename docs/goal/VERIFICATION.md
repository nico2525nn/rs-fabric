# Goal Verification Ledger

All results must name the exact source SHA, command, environment, timestamp, result, and persistent log path. Historical documentation is not a substitute for retesting a modified head.

## Baseline identity

- Remote: `https://github.com/nico2525nn/rs-fabric`
- Default branch: `main`
- Baseline SHA: `672c5d30c30a9efa5a41c5a5832b41658cca9a84` (`feat(phase8): prove supervised Hybrid promotion [skip ci]`)
- Fetched and verified against `origin/main` on 2026-10-19 UTC.
- The previous `rs-fabric-phase4` worktree is clean on `main` at `a269f1a`, 103 commits behind; it was not modified.
- Baseline tag: none. See ADR-0002.

## Local environment

| Component | Observed value | Storage / notes |
|---|---|---|
| OS / architecture | Linux 7.0.0-34-generic, x86_64 | D drive is mounted as FUSE (`fuseblk`) |
| Rust | `rustc 1.98.1`, `cargo 1.98.1` | Cargo lockfile used |
| Java runtime/build host | OpenJDK `25.0.4.1` | `/usr/lib/jvm/java-25-openjdk-amd64` |
| Minecraft toolchain | Temurin `17.0.20.1`; `javac 17.0.20.1` | `/run/media/nico/d/学校/app/rs-fabric-cache/toolchains/jdk-17` |
| Gradle | Wrapper `9.8.1`, distribution SHA-256 pinned in `gradle-wrapper.properties` | `GRADLE_USER_HOME` under the persistent D-drive cache |
| Cargo cache / target | `cargo-home` / `cargo-target` | `/run/media/nico/d/学校/app/rs-fabric-cache` |
| Temporary files | `tmp` | `/run/media/nico/d/学校/app/rs-fabric-cache/tmp`; do not put large outputs in `/tmp` |
| Disk | D drive 477 GiB total, 404 GiB used, 74 GiB free (85%); `/tmp` is a 31 GiB tmpfs with 23 GiB free | Check free space before/after heavyweight runs |

## Dependency pins and artifact identities

- Pumpkin `f15db29d2966727da35a813eb7e0aaa4ba62a6d0`; Valence `c4177cab47ae109c848a431756d5d7c0207c05ed`.
- Minecraft `1.20.1`; Fabric Loader `0.19.5`; Fabric API `0.92.12+1.20.1`; Yarn `1.20.1+build.10`; Loom `1.18.3`; Gradle `9.8.1`; runtime Java `17`; Gradle host Java `25+`.
- Create Fabric `6.0.8.1+build.1744-mc1.20.1`; its SHA-512 is recorded in `PLAN.md` and `scripts/create_artifact.py`.
- Gradle wrapper distribution checksum is in `fabric-frontend/gradle/wrapper/gradle-wrapper.properties` and is verified by Gradle Wrapper.
- Goal plan copy SHA-256: `410b06f62a66abb5fe7de3cb7d7069329d821a7720c6dfac3a48f0b1aacaed70`, matching the original untracked `PLAN2.md` byte-for-byte.

## Baseline test matrix

| Check | Exact command / scope | Result on baseline SHA | Persistent log |
|---|---|---|---|
| Rust formatting | `cargo fmt --all -- --check` | Pass | `logs/cargo-fmt.log` |
| Rust unit/integration, default features | `cargo test --locked -p rs-fabric-runtime` | Pass: 156 library + 4 binary + 1 CLI feature-gate; one Gradle-generated-input test intentionally ignored | `logs/cargo-test-no-jni.log` |
| Rust JNI callback feature | `cargo test --locked --features jvm-callback -p rs-fabric-runtime` | Pass: 162 library + 6 binary; one Gradle-generated-input test intentionally ignored | `logs/cargo-test-jvm-callback.log` |
| Gradle wrapper version | `./gradlew --no-daemon -Dorg.gradle.java.home=... -Dorg.gradle.java.installations.paths=... --version` | Pass: Gradle 9.8.1, launcher/daemon JDK 25.0.4.1 | `logs/gradle-version.log` |
| Cargo lint | `cargo clippy --locked -p rs-fabric-runtime --all-targets --features jvm-callback` | Exit 0; reports 26 library and 30 test lints. No `-D warnings` threshold is configured; warning debt remains visible in the log. | `logs/cargo-clippy.log` |
| Gradle unit/build | `./gradlew --no-daemon -Dorg.gradle.java.home=... -Dorg.gradle.java.installations.paths=... clean test build` | Pass: `BUILD SUCCESSFUL`, 55 tasks | `logs/gradle-build.log` |
| Protocol 763 | `python3 scripts/phase1-smoke.py` against a local `cargo run --locked -p rs-fabric-runtime` loopback server, random port, offline-auth test switch | Pass: status/login, protocol 763, 49 chunks, compression, Keep Alive; child stopped by test harness | `logs/phase1-smoke.log` |
| Fabric/Mixin/runtime guard | `python3 scripts/phase4-smoke.py --include-phase8-runtime-guard` | Pass: real Fabric/Mixin startup; native/no-op path and Hybrid tick callback; Java-owned BE, stable handle, contamination and runtime guard; protocol 763 clients ran concurrently. A requirement latch closed dispatch and the guarded server stopped. Scope is limited to the pinned probes. | `logs/phase4-runtime-guard.log` |
| Generated launch attestation | `python3 scripts/phase8-launch-attestation-smoke.py` with `RS_FABRIC_CACHE_ROOT`, `RS_FABRIC_JDK17_HOME`, `RS_FABRIC_GRADLE_JDK_HOME`, `CARGO_HOME`, `CARGO_TARGET_DIR`, `GRADLE_USER_HOME`, and persistent `TMPDIR` set to the D-drive cache | Pass: Gradle generated the launch config on Java 25; the production Rust resolver accepted its attestation (1 focused ignored test). An initial invocation without the explicit Gradle JDK selection failed before test execution because the preexisting Gradle user config selected Java 21; this environment issue was corrected for the passing run. | `logs/phase8-launch-attestation.log` |
| FullJava world authority / recovery | `python3 scripts/phase8-full-java-smoke.py` with the pinned Java 17/25 toolchains and persistent D-drive cache | Pass: 49-mod Fabric/Minecraft startup; status/login and save/reconnect; valid NBT checkpoint before/after supervisor death; parent death stopped the Java child; duplicate runtime and path replacement were rejected; post-Mixin decoy did not reach readiness. The report also confirms authority lock retention/release and snapshot cleanup. Scope is the pinned Linux probe profile, not general Hybrid/Mod compatibility. | `logs/phase8-full-java.log`; report `/run/media/nico/d/学校/app/rs-fabric-cache/phase8-full-java/run-cd27f81a97784ac591bb79e6da817ec6/phase8-full-java-report.json` |
| Create FullJava kinetic fixture | `python3 scripts/phase9-create-smoke.py` with `RS_FABRIC_CACHE_ROOT`, Java 17/25 toolchains, and persistent `TMPDIR`; default `/home/nico/.cache` used for private launch snapshots | Pass: Create `6.0.8.1+build.1744-mc1.20.1`, SHA-512 `6edaddb93bc87bf8204376d3ceddd3e3dfec1d716556a5925802f2ade59ce5a660ded50088fa94188842ff83fc29445363dfa5d423e425b1574092833b6fa896`. Fixed server fixture placed a creative motor and shaft; measured both at 16.0 RPM over 2 ticks; restart found the existing kinetic network at 16.0 RPM. The FullJava world-authority/path adversary suite also passed with Create installed. Startup emitted duplicate Night Config remap warnings and missing client/optional FTBChunks mixin target warnings; they remain visible in the log and are not represented as general compatibility evidence. The first attempt with XDG cache on the mode-0777 D-drive mount was rejected before Minecraft startup; see its separate rejection log. | `logs/phase9-create.log`; first attempt `logs/phase9-create-insecure-xdg-rejection.log`; report `/run/media/nico/d/学校/app/rs-fabric-cache/phase8-full-java/run-0da825e324c9474aab323e58e4622b17/phase8-full-java-report.json` |
| Create type/spatial Hybrid fixture | `python3 scripts/phase10-create-spatial-smoke.py` with pinned Java 17/25, persistent D-drive test cache, and default private HOME snapshot cache | Pass: exact Create SHA-512 recorded above; real `CreativeMotorBlockEntity` registered for `create:motor`; three motors in three chunks verified replacement, furnace negative coverage, removals, and zero residual object/chunk state; second Fabric startup verified persisted type/location/removal checkpoints; Hybrid callbacks and protocol-763 clients passed concurrently. Scope remains fixed type/spatial tracking, not general Create simulation or one shared production world. | `logs/phase10-create-spatial.log` |
| Phase 11 Create stress benchmark | `python3 scripts/phase4-smoke.py --phase11-only` | Pass on PR head `b46b7b6a93fbe89996fa9d6b1cdac9e0363a2e6e`: real pinned Create fixture at 64 and 1,024 members; raw float-bit parity including non-finite cases; 6,676 native calls; fixture cleanup; Create Hybrid spatial checks and concurrent protocol-763 status/login/chunk traffic. The Rust/JNI candidate was slower than the equivalent Java paths and is not enabled in production. | `logs/phase11-benchmark.log`; rejected first invocation before benchmark `logs/phase11-benchmark-missing-create-env.log` |
| Hybrid promotion | `python3 scripts/phase8-promotion-smoke.py` | Pending | `logs/phase8-promotion.log` |
| CI selection tests | `python3 -m unittest discover -s scripts -p 'test_phase4_smoke.py'`; Python syntax check | Pass: 13 unit tests and syntax compilation for six smoke runners | `logs/smoke-selection.log` |
| Goal workflow validation | `actionlint -color=false .github/workflows/goal-fast-checks.yml` using actionlint 1.7.12 | Pass after correction. The first draft failed because `runner` is not allowed in `jobs.<job_id>.env`; `RUNNER_TEMP` is now consumed inside a shell step and exported with `GITHUB_ENV`. The release archive hash matched the published checksum. | `logs/actionlint-goal-workflow.log` |

Every live smoke uses `RS_FABRIC_CACHE_ROOT=/run/media/nico/d/学校/app/rs-fabric-cache`; Cargo targets, Gradle home, generated worlds, downloaded Create jars, and `TMPDIR` stay on the persistent D drive. The Phase 11 successful run also set `RS_FABRIC_CREATE_MOD_JAR` to the pinned Create artifact and `RS_FABRIC_CREATE_SHA512=6edaddb93bc87bf8204376d3ceddd3e3dfec1d716556a5925802f2ade59ce5a660ded50088fa94188842ff83fc29445363dfa5d423e425b1574092833b6fa896`. Its first direct invocation omitted those two variables and was rejected by the script before Minecraft startup; that log is kept separately. The D drive is mounted as `fuseblk` with mode `0777`, so its directories cannot serve as the launch snapshot cache parent: production code rejects world-readable/writable cache parents. The FullJava run used the default private `/home/nico/.cache` for launch snapshots (74 MiB while active, reduced to 4 KiB after cleanup); it wrote no output to `/tmp`. Keep that small security-sensitive cache on the persistent home filesystem and put bulk test artifacts on D. The first launch-attestation attempt omitted explicit JDK 25 selection and failed before build/test because the existing Gradle user config selected Java 21; the rerun with `RS_FABRIC_GRADLE_JDK_HOME=/usr/lib/jvm/java-25-openjdk-amd64` passed. A CI workflow dispatch or Actions status is not implied by local success.

## Existing CI and PR inventory

- `.github/workflows/phase4-smoke-selection.yml`: `pull_request` with narrow path filter and `workflow_dispatch`; 5-minute Ubuntu unit/syntax job.
- `.github/workflows/world-authority-platform.yml`: `pull_request` for Rust/workflow paths and `workflow_dispatch`; three-OS matrix with 30-minute per-job timeout.
- The M0 ledger PR changes neither existing workflow's selected inputs. `goal-fast-checks.yml` is `workflow_dispatch` only. GitHub run `39195786338` was recorded on the branch push with failure, zero jobs, zero check runs, and no log; the draft workflow had an invalid runner context that local actionlint caught. The context was corrected. No Action job ran and no rerun is planned for M0.
- `workflow_dispatch` can be triggered only after the workflow file is present on the default branch; see [GitHub's manual-run documentation](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow). Until then this branch only has local actionlint validation.
- Draft PR inventory and decision: see `DECISIONS.md` (PRs #9/#35/#37/#39). No draft PR has been merged or closed.
