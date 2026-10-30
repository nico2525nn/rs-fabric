# M3 crash/restart progress — 2026-10-30

Private Draft PR #258, code/test commit `83f8c523c6762c2da4c577625a4f2de7d49b5c99` / tree `9fbb12cb2b4f1f89d15a14cb5d817f652df95fda`, now contains a stricter post-ACK region-write crash probe and verifier. The verifier requires `awaiting_before=true` and ordered deferred-save → explicit save request → exit-76 region-write halt.

Exact local checks pass: Gradle `clean test build` (438 / 58 reports, zero failures/errors/skips), Python discovery (395), Rust default and `jvm-callback`, and a headless Minecraft 1.20.1 / Fabric 0.19.5 / Protocol 763 crash/restart integration. That run completed the force-before-participant-commit cut and restarted the same world, promoting the exact pending Iron block write at revision 2. Logs and hashes are recorded in [VERIFICATION.md](../VERIFICATION.md#m3-post-ack-region-write-crash-recovery-2026-10-30) and [structured evidence](m3-chunk-serializer-crash-restart-2026-10-30.json).

Cargo target cleanup removed 4,716 files / 4.3 GiB from internal storage. No Actions or GUI ran. The PR stays Draft/unmerged pending a fresh independent exact-head strict review, remaining serializer/force/readback failure cuts, and diagnosis of `c946`; M3 Exit and M4–M12 remain open.
