# Performance Evidence Ledger

## Claims allowed at baseline

- No production server speedup claim is currently supported.
- Phase 11 measured one pinned Create kinetic candidate on real Fabric/Minecraft fixtures and correctly rejected its Rust/JNI path. The canonical `PLAN.md` contains the two-run details, bit-parity rules, and cleanup proof.
- The Phase 11 table reported `Create/Rust snapshot` ratios below 1 for all four run/fixture rows (0.834, 0.775, 0.564, 0.774) and `Java/Rust kernel` ratios below 1 (0.540, 0.455, 0.534, 0.460). The Rust/JNI candidate was slower; it was not connected to Create production execution.
- These measurements are historical single-host, steady-state microbenchmarks, not a representative Rust-vs-Java server workload and not evidence of a server MSPT improvement.

## M9 measurement contract

Before optimization, choose a reproducible representative workload and pinned Java/Fabric baseline. Record full machine/OS/JDK/mod hashes, seed, world state, player/tick sequence, warmup, sample method, CPU use, MSPT/p50/p95/p99, GC and heap, RSS, JNI calls, and Rust/Java ownership. Compare the same workload and output semantics. Keep raw data in a bounded persistent artifact, not in Git.

The plan's target is a repeatable p95 MSPT gain on an eligible workload. If the gain is not measured or semantic parity fails, do not connect the optimization or claim a speedup. A microkernel win does not substitute for end-to-end measurement.
