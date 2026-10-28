# M3 Authority Contract

This document records the implemented ownership boundary for the current M3 fixtures. It refines execution and evidence under [`PLAN.md`](../../PLAN.md); it does not replace that architecture, enable ordinary Hybrid selection, or declare M3 complete. “Authority” means the component that decides and commits the next state for a domain. “Physical writer” means the component that mutates the live Minecraft object or durable file. A Java setter can therefore project a Rust-owned state without becoming a second semantic owner.

## Mode ownership

| Mode / profile | Tick authority | World-state authority | Player-session authority | Physical world and player persistence | Evidence limit |
|---|---|---|---|---|---|
| `RUST_ONLY` | Rust for implemented native domains | Rust for the exact native feature set admitted by the runtime | Rust network session | Rust runtime | The current protocol fixture proves only a small Protocol 763 path. It is not a complete Vanilla server and is not selected by the ordinary launcher. Unsupported behavior remains ineligible. |
| Ordinary `HYBRID` | Not selectable by the ordinary launcher yet | Not a current production profile | Not a current production profile | Not applicable | M4 selector and M6 production dispatch are still open. |
| Opt-in M3 Java-world / Rust-time profile | `M3TickGate` grants one `TickPermitCoordinator` permit for each admitted Fabric server tick; Java acknowledges that same tick | Rust owns only the Overworld `time` tick domain. Java owns the other ten listed tick domains for every loaded dimension. | Rust owns transport admission, player UUID, session generation, packet sequence, and action admission. One exact Java `ServerPlayerEntity` is the Fabric/Vanilla simulation object; Java owns its mutable inventory and other entity state. | Java writes the Minecraft world, region, playerdata, stats, and advancements. M3 WAL/checkpoint receipts are validated across the Rust/Java boundary. | Pinned loopback fixture only; one tick grant/ack, one exact player object, and the listed world-time path. |
| Opt-in M3 Rust player-action mutation profile | Same single Rust-gated tick path as above | `M3WorldBlockAuthority` owns only the exact admitted Overworld target cell and revision. All other block state remains Java-owned. Rust validates the action and chooses the bounded transition; Java’s guarded `World.setBlockState` calls materialize that state. | Same Rust transport/session identity and exact Java player object. The allowlisted inventory callback remains Java-owned and is reported to Rust as a bounded receipt. | Java is the sole physical writer. The forced participant intent, guarded projection, region force/readback, committed receipt, and Rust checkpoint form one durability protocol. | A small Glass break and the exact pinned Fabric callback are proven. This does not establish arbitrary block, inventory, entity, dimension, Mod, or Create ownership. |
| `FULL_JAVA` | Java server thread | Java | Java server session | Java server | This is the only mode selected by the ordinary launch path today. Rust may supervise the process and hold the existing world lease, but it does not own Minecraft simulation domains in this mode. |

The tick-domain map and the player-action cell authority are separate contracts. A world-time owner map does not silently claim block, entity, inventory, or player-data ownership. Unknown domains and untracked cells remain Java-owned; invalid or stale M3 permits are rejected. The bounded implementation is in [`M3WorldOwnerMap`](../../runtime-rust/src/m3_world_owner.rs), [`M3TickGate`](../../runtime-rust/src/m3_tick_gate.rs), and [`M3WorldBlockAuthority`](../../runtime-rust/src/m3_world_mutation.rs).

## Exact Rust-owned block transaction

```mermaid
sequenceDiagram
    participant C as Protocol 763 client
    participant R as Rust transport and authority
    participant G as Rust tick gate
    participant J as Java server thread and exact ServerPlayer
    participant W as Java World / Mixin projection
    participant D as Java persistence participant and region file
    C->>R: bounded action packets
    R->>G: action identity + world, epoch, generation, sequence
    G-->>J: one-use permit for the admitted tick and exact cell
    J->>R: observed Glass state and action result
    R->>R: validate transition; reserve revision; update Rust authority
    R-->>J: versioned, bounded projection permit
    J->>D: force write-ahead intent and hold target-chunk save
    J->>W: apply only the permitted state through the guarded setter
    W-->>J: setter returns; admitted Fabric callback may run
    J-->>R: enqueue outbound frames in the bounded FIFO mailbox, tagged with this tick
    R->>R: stop polling at the first frame held by the durable gate
    J->>W: read exact live state at tick RETURN
    W-->>J: exact world state readback
    J->>R: submit world snapshot
    J->>G: acknowledge the admitted tick
    G-->>J: tick acknowledgment
    J->>D: replay a full world save and force region and participant
    D-->>J: exact participant and region readback
    J->>R: submit the exact durable commit receipt
    R-->>J: receipt accepted
    J->>R: release only the matching tick's outbound gate
    R-->>C: forward queued frames in FIFO order
    Note over R,C: A mismatched receipt or failed commit keeps packets blocked and closes the session.
```

The Java writer is an adapter at the Minecraft boundary, not a second decision maker for the admitted cell. The Mixin guard checks the live server thread, exact world and position, expected before/after state IDs, session generation, and one-use permit. A mismatch does not receive a Rust commit. The Java persistence participant records the write-ahead intent before projection and only reports a durable commit after the target region and participant state are forced and verified. For the opt-in durable player-action path, `serverTick()` places outbound frames in the existing generation-scoped mailbox. Frames queued while the action's gate is pending carry its exact tick sequence; Rust stops polling at the first such frame, preserving FIFO order. After Rust accepts the tick snapshot, Java replays a full world save with flush enabled, forces and reads back the exact region and participant state, then submits the durable `Snapshot` to Rust. Java releases that gate only after Rust accepts a snapshot exactly equal to the pre-forced candidate, including its world, epoch, tick key, revision, state IDs, and digest. A mismatch or a failed commit leaves the frames blocked and fails the session closed. The focused Protocol 763 smoke verifies the receipt/release log order and client-observed block update; one run measured a 3,989 ms tick during the forced save (79 ticks behind), so this opt-in durability path makes no performance claim and needs later M7 performance work. This bounded proof does not establish general production Hybrid behavior or M3 Exit. The Rust owner checkpoint restores only after startup reconciliation validates the persisted world identity and live state.

The implementation is concentrated in [`M3PlayerSessionBridge`](../../fabric-frontend/src/main/java/dev/rsfabric/frontend/M3PlayerSessionBridge.java), [`MinecraftServerTickGateMixin`](../../fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/MinecraftServerTickGateMixin.java), [`m3_player_transport.rs`](../../runtime-rust/src/m3_player_transport.rs), [`M3PlayerActionWorldWriteIntentMixin`](../../fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/M3PlayerActionWorldWriteIntentMixin.java), [`M3WorldCommitPersistentState`](../../fabric-frontend/src/main/java/dev/rsfabric/frontend/M3WorldCommitPersistentState.java), and [`WorldAuthorityLease`](../../runtime-rust/src/world_authority.rs). The lease remains held across the embedded runtime and its world access.

## Supported Fabric AFTER callback profile evidence

Private PR #238 merged as `1afeea22f0931d44a3bf370f4a585283660d35ce` after its exact head received an independent 9/10 review with zero actionable findings. The exact-tree post-merge run `54602d34af42450b80f2d359d2dc6d8e` repeats one bounded real-client route through the registered Fabric `PlayerBlockBreakEvents.AFTER` event. The exact licensed Prism player breaks the admitted Glass cell; Rust permits the vanilla Glass-to-Air transition and then issues one-use authorization for the callback to project Air-to-Gold at the same world, player, server thread, and position. Java's guarded world setter remains the sole physical writer. A forced pre-mutation intent, region/participant force and readback, accepted Rust durable receipt, and packet gate release were observed in that order. In world `41cbee8a-b0bd-41db-a642-8951917cda40` at `(-2,73,-7)`, the saved result was Gold state `2091`. A fresh runtime authenticated the same licensed identity and read that exact state from the same world with `write=false`; action and reload tick/ACK counts were 796/796 and 470/470. The Rust runtime and four Fabric/native artifact copies, stable client logs, and screenshots are recorded in [`the post-merge M3 callback evidence`](evidence/m3-pr238-post-merge-verification-2026-10-28.json) and [`VERIFICATION.md`](VERIFICATION.md).

This is one opt-in Linux fixture on Minecraft 1.20.1 / Fabric Loader 0.19.5 / Protocol 763. The Java fixture listener is `online-mode=false`; the separate Rust Valence listener uses online authentication and loopback binding. Manual screenshot review confirms a loaded first-person world and visible Gold after reload, while the generated report deliberately keeps its automated visual verdict `REQUIRED`/false. The proof does not grant the callback general Mod authority, establish Java online-mode behavior, close the full failure/recovery matrix, enable ordinary Hybrid, or complete M3.

## Supported callback fault-injection and restart evidence

The exact-source local run `3562ee7726df1d94dbec3b7e0d5a129b874a80b9` exercised four failure cuts through the registered `PlayerBlockBreakEvents.AFTER` path. A failed Java `World.setBlockState` left the participant pending and uncommitted; restart discarded it and read Glass. Revoking the durable commit property after Rust acceptance caused the installed guard to reject projection before the setter body; restart again discarded the participant and read Glass. A process halt after callback setter return but before region force recovered to Glass. A process halt after region and directory force but before the participant commit record recovered by promoting the participant and reading Gold. Exact positions, exit codes, participant resolutions, local test totals, log hashes, and retained runtime artifacts are in [the fault-matrix verification entry](VERIFICATION.md#m3-supported-fabric-callback-fault-and-restart-matrix-local-exact-source-verification-2026-10-28) and [structured evidence](evidence/m3-supported-callback-fault-matrix-2026-10-28.json).

The fixture is opt-in, runs a deterministic Protocol 763 client against a Java listener with `online-mode=false`, and keeps Java as the physical writer. The abrupt-halt probes exercise process recovery after the indicated file-force boundary; they are not physical power-loss tests. This narrows four callback recovery cases only. It does not establish Java online-mode behavior, arbitrary Mod/Create side-effect handling, Rust physical world writes, normal Hybrid selection, or complete B-M3/M3 acceptance.

## Rust-authenticated online profile and Java listener mode binding — 2026-10-28 (merged private PR #245)

The isolated online M3 profile now derives the expected Java `online-mode` value from the same Rust profile that configures Valence Online. Rust hashes and snapshots the exact `server.properties` bytes; the Java pre-bind bridge checks that immutable snapshot, the live `ServerProperties` value, loopback endpoint, and disabled RCON/query listeners before the Rust transport becomes ready. The resulting bridge JAR is pinned by SHA-256 `02e9287fc1d2058fb2049363eb816181694501b1873f1f941d93cced7672d52a` in the M3 pre-bind gate.

On exact source `7b9af1c24a4c78d3f5b4fef07f18b7d581cec9b5`, licensed Prism run `397436b39d904876969bf9fda49dd3d3` authenticated through loopback Valence Online while the live Java listener verified `online-mode=true`. The exact authenticated session bound to one Java player; its real Glass break invoked the supported `PlayerBlockBreakEvents.AFTER` callback to produce Gold under a Rust one-shot write permit. The participant/region state was forced and read back, one durable receipt was accepted, and only then were packets released. A fresh runtime on the same world and same licensed identity read Gold with `write=false`; Rust grants equaled Java ACKs (811/811 and 485/485). The companion offline regression kept Java `online-mode=false` and read saved Air after a same-world Protocol 763 action/reload.

The online action and reload screenshots were manually inspected and show first-person world rendering with the target Gold under the crosshair. The smoke report keeps `automatedLoginWorldLoadVerdict=UNVERIFIED_BY_AUTOMATION`; the separate hash-pinned visual review is recorded in [`structured evidence`](evidence/m3-online-java-online-mode-binding-2026-10-28.json). The client authenticates through Valence Online. This does not exercise direct Java `ServerLoginNetworkHandler`/Mojang session authentication. It verifies one loopback listener/profile binding and one bounded durable callback, not general Mod behavior or M3 Exit. Java remains the physical Minecraft writer; ordinary Hybrid/Rust Only remain disabled.

See the [exact-source verification entry](VERIFICATION.md#m3-online-java-online-mode-binding-and-same-world-action-reload-2026-10-28) for commands, tests, and artifact hashes.

Private PR #245 merged at `2026-10-28T21:59:59Z` as `669421eff5b55ccbc94f3a0c93ddaa6e8bf131cd`; its merge tree equals the final independently reviewed head tree. Post-merge Rust, Gradle/JUnit, Python, and offline action/reload checks passed on that exact tree. Full identities and cleanup are in the [merge verification entry](VERIFICATION.md#pr-245-final-review-merge-post-merge-verification-and-cleanup--2026-10-28) and [structured post-merge evidence](evidence/m3-online-java-postmerge-2026-10-28.json). This bounded slice does not close B-M3 or M3 Exit.

## Failure and ownership transfer

- Before a Rust decision is committed, an unknown transition, stale identity, wrong thread, wrong world, state mismatch, or exhausted bound rejects the permit before the target receives an authorized write.
- After a write begins, the save fence prevents an unacknowledged world revision from being persisted as a normal completed tick. An unresolved transaction quarantines persistence; it is not reported as a successful commit.
- At restart, the exact participant journal, owner, world identity, revision, checkpoint cells, and live target state must agree before Rust resumes that cell. If M3 mutation is disabled, a persisted Rust-owned checkpoint is verified and transferred to Java before the first Java-owned write. A failed transfer remains fail-closed.
- Ownership changes are explicit. A projection or startup handoff does not infer ownership from a Mod name, a class name, or the presence of a Java object.

PR #232 extends the transport proof to one licensed Prism profile authenticated through Valence Online and bound to the exact Java player for one Glass-to-Air action. The Rust listener is loopback-only; the internal Java fixture listener remains `online-mode=false`, and the accepted receipt is `durable=false`. PR #236 adds one bounded online-authenticated durable Glass-to-Air action through the vanilla player-action/handler Mixin path, with a revision-1 receipt, then opens the same world in a fresh JVM and reads the saved Air state as the same licensed identity with `write=false`; action ticks match 780/780 and reload ticks 490/490. That run did not register or trigger Fabric `PlayerBlockBreakEvents.AFTER`. PR #236 by itself does not establish Java online-mode behavior, a supported Fabric AFTER durable transaction, broad online gameplay, or a complete failure matrix. The earlier pinned callback evidence uses the separate opt-in Phase4EventProbeMod profile and did not close the supported-profile requirement. PR #238 later proves one bounded supported-profile `PlayerBlockBreakEvents.AFTER` durable transaction and same-world reload, as described above; this closes that exact callback slice only. It does not establish general Mod callback compatibility. PR #245 binds `online-mode` to the Rust Valence auth mode but still authenticates its Prism connection through Valence. PR #247 separately exercises direct Java online authentication in the ordinary `FULL_JAVA` fixture; see the next section. Neither proof enables ordinary Hybrid or closes M3 Exit. See exact commands, artifact identities, and remaining limits in [`VERIFICATION.md`](VERIFICATION.md) and the M3 rows in [`COMPATIBILITY.md`](COMPATIBILITY.md).

## Direct Java online login and Full Java persistence — candidate PR #247

The isolated test-only extension to `scripts/m1-official-client-smoke.py` supports opt-in `--java-online-auth`. The ordinary `--select-launch` path must select `FULL_JAVA`; an existing licensed Prism client connects directly to the Java loopback listener, while the disposable Java fixture explicitly uses `online-mode=true`. Each of three clean cycles requires vanilla's successful player-UUID marker to equal the active Prism profile UUID, checks the corresponding playerdata file after shutdown, changes Emerald to Diamond through the real client, and on cycles 2–3 reads the saved Diamond state after the same world is reopened. A separate offline-default three-cycle run passes with Java `online-mode=false`.

This establishes the direct Java session handler and same-player persistence path for one pinned Linux Minecraft 1.20.1 / Fabric Loader 0.19.5 fixture. It is separate from the Rust-authenticated M3 path: it proves no Rust player-session ownership, shared Hybrid session, Rust physical writer, broad online gameplay, complete M3 failure matrix, or M3 Exit. The direct login report keeps the profile UUID SHA-256 only and does not collect Prism launcher output. Exact run records and hashes are in [`the direct-login verification entry`](VERIFICATION.md#m3-direct-java-online-auth-fulljava-2026-10-28) and [`structured evidence`](evidence/m3-direct-java-online-auth-2026-10-28.json).
