# Compatibility Evidence Ledger

This table separates implemented fixtures from ordinary production selection. Historical Phase 1–12 results are described in the canonical `PLAN.md`; this ledger records their scope and limits. `UNPROVEN` means no release claim is allowed.

| Capability | Existing evidence / mode | Status at M0 verification |
|---|---|---|
| Minecraft target and protocol | Minecraft 1.20.1, protocol 763, pinned Pumpkin world generation and Valence networking; Phase 1 coalesced status/login/chunk/keepalive smoke is documented. | Limited Rust protocol fixture; not a complete Vanilla server. |
| Fabric Loader / Mixin | Real Loader 0.19.5, Fabric API 0.92.12+1.20.1, Knot class loading, Mixin transformation, post-Mixin observation and real tick event are used in pinned fixtures. | Fixed fixture evidence only; arbitrary Modpack support is unproven. |
| Ordinary `--select-launch` | `StartupMode` currently contains `FullJava`; `select_startup_mode()` returns it unconditionally. | FULL_JAVA is the only ordinary selected mode. RUST_ONLY/HYBRID selection is absent. |
| RUST_ONLY | The protocol-763 Rust process can serve its bounded Phase 1 flow without creating a JVM. | No proof of complete Vanilla gameplay, world persistence parity, or general server compatibility. |
| HYBRID | Embedded Fabric event, Mixin, JNI object-handle, and Create type/spatial probes exist as fixtures. | No single integrated Minecraft world/network/player authority; not production Hybrid. |
| FULL_JAVA | The pinned Fabric Java child has readiness, world lock/session, bind, save, and player reconnect fixtures on Linux. Unknown profiles select FullJava. | Narrow pinned proof. General Modpack compatibility, other OSes, and user installation are not established. |
| Single World Authority | Linux world identity/descriptor lease and child handoff are tested for the Phase 8 FullJava/promotion fixture. | No proof that the separate Rust protocol world and Fabric world are one shared authoritative game world. |
| Hybrid → FullJava recovery | PR #53 and the M0 local re-run on PR #54 head `f8f630f2` record one pinned Linux promotion with saved world/player state, same world inode, and authority lease retained across handoff. The M0 smoke also refuses an unpinned profile, a changed fingerprint, and an injected save-proof rejection. | Fixture-only: not reached through the normal selector; three repeated promotions, two allowed Mod profiles, ordinary server mode, and the full OS-level write/crash/timeout matrix remain unproven. |
| Create Fabric | M0 re-ran pinned Create `6.0.8.1+build.1744-mc1.20.1` FullJava kinetics and a Hybrid type/spatial fixture with exact SHA-512 in `VERIFICATION.md`; motor speed and saved location/type/removal state were checked. | Fixed Create FullJava behavior and Hybrid type/spatial tracking only, not general Create Hybrid simulation or a single production world. No addon/contraption matrix. Duplicate Night Config remap and missing client/optional FTBChunks mixin target warnings remain observable for M8 triage. |
| Nativeization / performance | Phase 11 records a Create `calculateStress()` Java/JNI/Rust comparison where Rust/JNI lost end-to-end. | Candidate intentionally not connected to production; no representative server speedup claim. |
| Stability / security | Targeted negative tests exist for world paths, readiness, class origin/admission, process shutdown, and promotion. | No 24-hour release-candidate or 72-hour final soak proof; fault matrix incomplete. |
| Distribution | Public GitHub repository; no top-level README, license file, or listed release at baseline. | User installation, platform support, third-party notices, and licensed release are unproven. |

## Required evidence before M12

- Record exact mod/artifact hashes and Java, OS, Fabric, and Create versions for every compatibility row.
- Use a normal launch path and real Minecraft clients for RUST_ONLY, HYBRID, and FULL_JAVA. Show the same world/player state across supported transitions.
- Unknown versions, hashes, Mod behavior, or incomplete evidence must choose Java before opening a world; no guessed Rust ownership.
- Mark a claim as proved only at its evidence level in `MASTER_PLAN.md`; never promote a fixture result to production compatibility.
