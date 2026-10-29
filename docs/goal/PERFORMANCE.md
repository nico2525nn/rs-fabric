# Performance Evidence Ledger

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

## M3 save-latency diagnostic — 2026-10-29

This is diagnostic timing from two bounded offline synthetic-client runs, not M9 performance evidence. The probe is activated only by the offline durable-action mode's explicit JVM property and measures `completeAll()`, chunk batch save, server save, and `saveAll`.

| Run | Action Overworld `completeAll` | Action chunk batch | Action `MinecraftServer.save` | Action `saveAll` | Shutdown Overworld `completeAll` |
|---|---:|---:|---:|---:|---:|
| Fresh fixture `003178b5b3124e888df466440a65f9f8` | 3.411 s | 4.061 s | 4.676 s | 4.689 s | 14.295 s |
| c946 offline replay `cbd6c8c756ed46b886661a3e51921f3e` | 0.331 s | 0.402 s | 1.034 s | 1.053 s | 8.481 s |

The historical authenticated c946 run logged durable intent at `23:37:27` and all dimensions saved at `23:38:19`, about 52 seconds later, without this instrumentation. The replay changed authentication and M3 metadata and did not reproduce the delay; byte-for-byte equality with the historical replay source cannot be independently verified because that copy manifest was not retained. The cause remains unknown; these values do not show an improvement or a fix. Full run identities, raw log hashes, and reproduction limits are in [the verification record](VERIFICATION.md#m3-offline-durable-probe-and-c946-save-latency-diagnostic-2026-10-29).

### Online authenticated diagnostic follow-up — 2026-10-29

Run `aad4dc3bbd024c53a8cdef27440612b4` used one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online and accepted one durable Glass-to-Air action. For that action, the Overworld `completeAll()` took 3.954 s, the chunk batch save took 4.636 s, `MinecraftServer.save` took 5.463 s, and `saveAll` took 5.479 s. During shutdown, the Overworld `completeAll()` took 12.354 s. This is a single fresh-fixture diagnostic sample, not a benchmark and not a like-for-like reproduction of c946. The original c946 delay remains unresolved; these measurements show no improvement or root cause. Exact command, raw log hashes, and limitations are recorded in [the online M3 verification entry](VERIFICATION.md#m3-online-durable-save-timing-and-silent-private-prism-2026-10-29).

## M9 measurement contract

Before optimization, choose a reproducible representative workload and pinned Java/Fabric baseline. Record full machine/OS/JDK/mod hashes, seed, world state, player/tick sequence, warmup, sample method, CPU use, MSPT/p50/p95/p99, GC and heap, RSS, JNI calls, and Rust/Java ownership. Compare the same workload and output semantics. Keep raw data in a bounded persistent artifact, not in Git.

The plan's target is a repeatable p95 MSPT gain on an eligible workload. If the gain is not measured or semantic parity fails, do not connect the optimization or claim a speedup. A microkernel win does not substitute for end-to-end measurement.
