# Goal Blockers and Risks

Updated: 2026-10-19T04:33:34Z. These are work items, not reasons to stop the Goal. Continue independent safe work and update each item with exact evidence.

| ID | Severity | Gap / evidence | Required next action | Status |
|---|---|---|---|---|
| B-M3 | Critical | Phase 4's Rust protocol server and embedded Fabric harness are separate worlds; no single player/network/world authority exists across both. | Specify the real shared-world topology and authority contract under `PLAN.md`; implement and exercise one saveable world before calling Hybrid integrated. | Open |
| B-M4 | Critical | `StartupMode` only has `FullJava`; ordinary `--select-launch` always chooses it. | Build a conservative production selector that uses exact verified profile inputs and chooses FullJava before world claim when anything is unknown. | Open |
| B-M5 | Critical | Rust Phase 1 covers a bounded protocol/world flow, not full Minecraft 1.20.1 gameplay and persistence. | Complete the same-seed Java/Rust feature matrix and make unsupported features ineligible for RUST_ONLY. | Open |
| B-M6 | Critical | JNI/Fabric/Create work uses fixtures and does not share the production world's authoritative state. | Integrate real events and world state only after M3/M4; preserve unknown behavior in Java. | Open |
| B-M7 | Critical | PR #53 and M0's local re-run on PR #54 head `f8f630f2` prove one pinned Linux fixture promotion, same-world inode, saved player/world state, lease retention, and refusal of unpinned/changed profiles plus an injected save-proof rejection. The injected rejection is not a simulated filesystem write failure. They do not prove normal-selector production use, two distinct allowed mods, three repeated successful runs, or the complete write/crash/timeout failure matrix. | Rebase/review promotion work after M3–M6; prove one lease across worker stop/save/restart and test actual OS-level failures across the planned profile/repetition matrix. | Open |
| B-M8 | High | Fabric/Mixin and Create evidence covers pinned fixtures; Create FullJava does not prove Hybrid, addons, contraptions, or broad Mod compatibility. | Build a hash-pinned compatibility matrix with safe FullJava fallback for unknown profiles. | Open |
| B-M9 | High | No representative server-level baseline demonstrates the planned Rust performance improvement; the one Create JNI candidate was slower. | Establish a fixed workload and Java baseline first; optimize only end-to-end winners. | Open |
| B-M10 | High | No 24-hour RC or 72-hour final soak evidence; cross-platform world authority/promotion guarantees are limited. | Establish reproducible fault-injection and soak harnesses; publish supported platform boundaries. | Open |
| B-M11 | Critical | Repository is public but GitHub reports no license, no top-level README exists, and no release is listed. Project license requires the repository owner's explicit choice. | The Goal can continue on code and documentation; distribution cannot complete until the owner selects licensing terms and required notices are settled. | External decision required for release |
| B-M12 | Critical | M12's same-head release acceptance has not been met. | Keep the Goal active; audit all acceptance conditions on one RC SHA only after M0–M11 evidence exists. | Open |
| B-M0-W | Medium | Baseline Clippy exits successfully but reports 26 library / 30 test lints, and the proposed manual CI step currently reports rather than rejects those warnings. | Separate correctness/unsafe warnings from stylistic lints, resolve substantive findings in focused PRs, then decide whether to establish a zero-warning gate without hiding existing debt. | Open |

## Environment risks

- D drive: 74 GiB free at baseline, 85% used. Existing shared caches/build targets are large. Keep outputs on D, do not delete caches belonging to other worktrees, and recheck free space before builds/soaks.
- `/tmp` is a 31 GiB tmpfs; all goal commands use `/run/media/nico/d/学校/app/rs-fabric-cache/tmp`.
- Java 17 and Java 25 are installed. Exact paths and Gradle pins are in `VERIFICATION.md`.
- Existing normal-feature Rust compilation emits dead-code warnings when `jvm-callback` is disabled. This is observed baseline output; it is not evidence of test failure. Reassess warnings with feature-aware Clippy and tests, without hiding substantive diagnostics.
