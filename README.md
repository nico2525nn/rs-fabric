# rs-fabric (archived)

**Status: archived on 2026-12-11. It is not maintained, and it is not a working server.**

rs-fabric tried to run a Minecraft Java 1.20.1 server on a Rust runtime by default and fall back to Java only where a Fabric mod needs it. Fabric mods must run unchanged, and Create Fabric was the flagship target. The design is in [`PLAN.md`](PLAN.md) (Japanese) and the milestones are in [`docs/goal/`](docs/goal/).

## What exists

Built from 2026-10-08 to 2026-12-11: about 650 commits.

| Language | Lines (approx.) | Role |
|---|---|---|
| Rust | 66k | Runtime, protocol, M3 single-writer/receipt machinery |
| Java | 71k | Fabric frontend, Mixins, bridge, observer agent |
| C | 11k | Native shim |
| Python | 100k | Live verification harnesses and their tests |

- Modes: `RUST_ONLY`, `HYBRID` and `FULL_JAVA`, selected by mod fingerprint. An unknown fingerprint runs as `FULL_JAVA`.
- Rust game features: almost none. [`VANILLA_MATRIX.md`](docs/goal/VANILLA_MATRIX.md) lists block ticks, fluids, redstone, light, entities, inventories, saving and the Nether/End as `UNSUPPORTED`. The block-state adapter maps five states.
- M3 (one authoritative owner for world state shared by Rust and Java) stayed **Critical/Open**. Its proven scope is a few blocks and the Overworld clock, under live fault injection.

## What we learned

1. **Changing the language does not make Minecraft faster.** The server cost comes from its structure: one thread, polling every tick, and GC. Phase 11 measured the one native candidate, Create's kinetic stress solver, on real fixtures. The Rust/JNI path was slower than Java: Java/Rust kernel ratios of 0.45 to 0.84, and Create Java/Rust snapshot ratios of 0.56 to 0.83. HotSpot matches Rust on numeric kernels, and fine-grained JNI crossings lose. See [`PERFORMANCE.md`](docs/goal/PERFORMANCE.md). No server speedup claim was ever supported.
2. **Fabric compatibility and Rust ownership exclude each other.** Mixins need the real, mixed-in Java instances with their identity, so any state a mod can touch must live in Java. Deeply invasive mods such as Create taint nearly everything, so practical modpacks end up `FULL_JAVA`: a normal Fabric server plus supervision overhead.
3. **The work was a product of two very large problems.** Reimplementing vanilla in Rust and proving it equal to Java (M5) is a project the size of Pumpkin. On top of that, a single authoritative writer had to be kept across two runtimes (M3).
4. **Proof outgrew features.** Every change required live, fault-injected evidence, and the proof machinery hardened faster than the product widened. The Python harness is larger than the runtime.

## Possibly reusable

- Observation of post-Mixin bytecode and mod fingerprinting, usable as a compatibility gate.
- Differential verification against Java, and the fault-injection harness patterns in `scripts/`.
- The measured negative results above.

A smaller follow-up that stays inside the JVM could use this repo's methods. For example: a harness that checks optimization mods (such as Lithium) against vanilla by comparing per-tick state hashes, for the same seed and inputs. Measure it by outside numbers, such as MSPT on a fixed load or the count of divergences found.

## Notes

- Commit hashes before 2026-12-10 were rewritten to remove a personal email. [`docs/goal/history-rewrite-2026-12-10.tsv`](docs/goal/history-rewrite-2026-12-10.tsv) maps old to new.
- Absolute home paths in docs and evidence were replaced with `/home/user/...`. SHA-256 values recorded for the changed evidence files were updated to match.
- Licensing: vendored code keeps its own license (`runtime-rust/vendor/`). Pumpkin and Valence are MIT.
