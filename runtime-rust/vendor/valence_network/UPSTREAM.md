# Valence network downstream patch

This crate is copied from Valence commit `c4177cab47ae109c848a431756d5d7c0207c05ed`. The only behavior change is in `src/connect.rs`: offline profiles use Minecraft Java's UUIDv3 input, `OfflinePlayer:<username>`, rather than Valence's SHA-256 username hash. Online authentication and forwarded profile UUIDs do not use this offline derivation.

The root workspace patches only the `valence_network` package from the pinned Valence Git source. Its other Valence dependencies continue to resolve from the same Git revision, avoiding a duplicate `valence_server` source or facade fork.

When changing Valence revisions, reapply or remove this downstream patch only after verifying the Protocol 763 login UUID against Minecraft 1.20.1's Java offline-login implementation and the Rust-to-Java-to-Java-restart playerdata continuity scenario.
