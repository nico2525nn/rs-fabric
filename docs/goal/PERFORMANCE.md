# Performance Evidence Ledger

PR #436 and PR #437 use grant/ACK agreement to verify reconnect and restart behavior. Representative workload timing and throughput remain unmeasured for these paths. [Verification](VERIFICATION.md#m3-hybrid-reconnect-checkpoint-pr436-pr437)

PR #434 verifies action, callback, persistence and tick-grant agreement. No representative latency, throughput or speedup measurement was taken for this profile. [Verification](VERIFICATION.md#m3-hybrid-fabric-after-repeat-pr434)

PR #432 counts tick grants and acknowledgements as execution evidence. Representative workload latency and throughput remain unmeasured for this path. [Verification](VERIFICATION.md#m3-persistent-hybrid-repeat-pr432)

## Claims allowed at baseline

- No production server speedup claim is currently supported.
- Phase 11 measured one pinned Create kinetic candidate on real Fabric/Minecraft fixtures and correctly rejected its Rust/JNI path. The canonical `PLAN.md` contains the two-run details, bit-parity rules, and cleanup proof.
- The Phase 11 table reported `Create/Rust snapshot` ratios below 1 for all four run/fixture rows (0.834, 0.775, 0.564, 0.774) and `Java/Rust kernel` ratios below 1 (0.540, 0.455, 0.534, 0.460). The Rust/JNI candidate was slower; it was not connected to Create production execution.
- These measurements are historical single-host, steady-state microbenchmarks, not a representative Rust-vs-Java server workload and not evidence of a server MSPT improvement.

## M0 pinned rerun (2026-10-19)

Source checkout: PR #54 head `b46b7b6a93fbe89996fa9d6b1cdac9e0363a2e6e`. Command: `python3 scripts/phase4-smoke.py --phase11-only`, with Create Fabric `6.0.8.1+build.1744-mc1.20.1` pinned to SHA-512 `6edaddb93bc87bf8204376d3ceddd3e3dfec1d716556a5925802f2ade59ce5a660ded50088fa94188842ff83fc29445363dfa5d423e425b1574092833b6fa896`. The live Minecraft fixture used 512 warmup iterations per path, then 9 samples of 128 iterations; each reported value is the median nanoseconds per invocation. It ran one process with two fixture sizes, checked identical raw float result bits across Create Java, Java snapshot, Rust snapshot/JNI, and both kernel-only paths, and confirmed fixture cleanup.

| Members | Create Java (ns) | Java snapshot (ns) | Rust snapshot/JNI (ns) | Java kernel (ns) | Rust kernel (ns) | Create Java / Rust snapshot | Java / Rust kernel |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 64 | 3,988 | 5,146 | 6,497 | 491 | 586 | 0.614 | 0.838 |
| 1,024 | 33,507 | 41,521 | 44,392 | 747 | 1,673 | 0.755 | 0.447 |

Ratios below 1 mean the Java reference took less time. The Rust snapshot/JNI route was 1.63x and 1.32x the Create Java time for 64 and 1,024 members; its kernel-only route was 1.19x and 2.24x the Java kernel time. The probe also recorded 6,676 native calls, parity for NaN/infinity/signed-zero cases, cleanup, and concurrent protocol-763 traffic. The raw log is `logs/phase11-benchmark.log` in the persistent goal cache. This single-process probe confirms the earlier rejection decision; it is not an end-to-end server performance result, and M9 remains unproved.

## M0 current-main baseline rerun (2026-11-03)

The pinned Create stress/parity fixture also passed on the M0 current-main test source. It retained exact result-bit equality across Java/Create and Rust paths, non-finite-value checks, protocol traffic, and fixture cleanup. The measured medians were:

| Members | Create Java (ns) | Java snapshot (ns) | Rust snapshot/JNI (ns) | Java kernel (ns) | Rust kernel (ns) | Create Java / Rust snapshot | Java / Rust kernel |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 64 | 5,495 | 7,900 | 8,440 | 300 | 542 | 0.651 | 0.554 |
| 1,024 | 36,991 | 45,272 | 53,756 | 762 | 1,663 | 0.688 | 0.458 |

Ratios below 1 mean Java was faster. The Rust snapshot/JNI path and Rust kernel were slower at both sizes. The candidate remains unconnected to production. This local one-process microbenchmark is not a representative server workload and does not satisfy M9's end-to-end MSPT requirement. Raw output is `/home/nico/dev/rs-fabric-cache/m0-baseline/logs/m0-phase11-benchmark-2026-11-03.log` (267,745 bytes; SHA-256 `18fe9c44aaf8075b5a74d85d9fa5c81af5182a8bde20545056cdaf9b421de619`); the complete audit artifact table is in [the M0 manifest](evidence/m0-baseline-audit-2026-11-03.json).

## M9 measurement contract

Before optimization, choose a reproducible representative workload and pinned Java/Fabric baseline. Record full machine/OS/JDK/mod hashes, seed, world state, player/tick sequence, warmup, sample method, CPU use, MSPT/p50/p95/p99, GC and heap, RSS, JNI calls, and Rust/Java ownership. Compare the same workload and output semantics. Keep raw data in a bounded persistent artifact, not in Git.

The plan's target is a repeatable p95 MSPT gain on an eligible workload. If the gain is not measured or semantic parity fails, do not connect the optimization or claim a speedup. A microkernel win does not substitute for end-to-end measurement.
