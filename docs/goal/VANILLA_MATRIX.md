# Vanilla 1.20.1 feature and compatibility matrix

Updated: 2026-10-19. Scope: M2 gap measurement for Minecraft 1.20.1 / Protocol 763. This matrix describes tested behavior of the pinned Java baseline and the current standalone Rust candidate. `PASS_*` is restricted to the named operation; it does not promote adjacent, broader behavior. `UNSUPPORTED` means the current Rust implementation lacks that behavior by source inspection. `UNPROVEN` means no sufficient runtime evidence exists yet.

## Reproducible fixtures

| Test ID | Setup and operation | Evidence boundary |
|---|---|---|
| `M2-PROTOCOL` | Run `scripts/m2-vanilla-matrix.py` with the pinned runtime, marked Fabric server fixture, Fabric API, Java 17/25, and persistent cache/report/TMPDIR paths. It creates a new Java world with `level-seed=0`; the Rust generator is pinned to seed 0. Across three server cycles per candidate, one Protocol 763 probe sends a coalesced handshake plus status/login start, accepts the login-compression threshold, declines each login plugin request with the protocol's `successful=false` response, acknowledges server position and keepalive, sends Client Information with view distance 2, receives Chunk Data, disconnects, and repeats. The matrix owns a private Xvfb display for its real-client subtest; it does not need or use the caller's desktop display. | Proves only the listed offline status/login/chunk protocol path. Java emits Fabric login plugin requests; the synthetic probe declines them. This does not model a Fabric client. The Java server's chunk count and Rust's chunk count are diagnostic, not parity criteria. Online authentication, packet fragmentation and gameplay are outside this test. |
| `M2-REAL-CLIENT` | During a Rust candidate cycle, launch the existing licensed Prism Minecraft 1.20.1 instance with its pinned Java 17 path against the loopback Rust server on a fresh Xvfb display allocated by `-displayfd`. Save the XWD screenshot and the client's latest-log SHA-256 under the persistent report directory. The harness removes inherited `XAUTHORITY`, and closes windows only on the private display it started. It checkpoints the client log before launch and accepts only a new connection entry. Inspect the screenshot for an in-world scene and HUD; retain the visual result alongside the run report. | This is the only M2 client-rendering proof for Rust. One login and one rendered world do not establish gameplay, persistence, or broad client compatibility. The caller's desktop Minecraft window is outside the private display and cannot be selected by this cleanup. |
| `M1-JAVA-WORLD` | Existing M1 fixture: real Prism 1.20.1 client connects to installed Fabric/Mixin FULL_JAVA, changes/queries a block using chat commands, stops/restarts, reconnects, and verifies saved world/player state. See `VERIFICATION.md` M1 post-merge evidence for the exact merge-tree reports and commands. | Java-only fixture evidence. It does not demonstrate Native behavior. The M2 comparison separately uses a new seed-0 Java world and the shared protocol probe. |

The exact M2 command, source/artifact hashes, local environment, timestamps, logs, JSON reports, and screenshot SHA-256 are recorded in `VERIFICATION.md`. Reports and licensed-client logs/screenshots stay outside Git under `/home/nico/.cache/rs-fabric-goal-m2/`.

## Network

| ID | Feature and minimum reproducible real-client test | Java baseline | Rust candidate | Evidence / limit |
|---|---|---|---|---|
| NET-01 | Server list status: request status for protocol 763 and assert name/version. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL`, three server cycles each. |
| NET-02 | Offline login and initial Game Join: connect, receive Login Success/Game Join, accept spawn position, and confirm a real client reaches the world. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL` proves Login Success/Game Join/position acknowledgement for both servers. `M1-JAVA-WORLD` shows a real client operating on the Java world; `M2-REAL-CLIENT` shows the Rust candidate in Minecraft 1.20.1. |
| NET-03 | Compression: accept Set Compression, decode compressed frames and receive Chunk Data. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL`; Java path also exercises two Fabric Login Plugin Requests before Game Join. |
| NET-04 | Encryption and online authentication: set `online-mode=true`, connect a licensed client, and verify encrypted login plus authenticated UUID. | `UNPROVEN` | `UNPROVEN` | M2 fixture explicitly disables online mode; Rust test explicitly sets loopback-only `RS_FABRIC_OFFLINE_AUTH=1`. |
| NET-05 | Disconnect/reconnect after three server stop/start cycles. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL` repeats login on each fresh process. It does not assert retained player state for Rust. |
| NET-06 | Keep Alive: receive server challenge and echo the exact 64-bit ID. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL`, three cycles each. |
| NET-07 | Initial game state: receive Game Join and server-authoritative spawn/position. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL`; the Rust GUI screenshot shows the in-world survival HUD. Later game-state transitions remain unproven. |
| NET-08 | Inventory sync: open inventory, move an item, close/reopen, and compare server state. | `UNPROVEN` | `UNSUPPORTED` | No inventory model or inventory update path exists in the current Rust candidate. |
| NET-09 | Server-mediated block update: use `/setblock`, observe the update through the client, save and reconnect. | `PASS_JAVA` | `UNSUPPORTED` | `M1-JAVA-WORLD` covers the Java command path and persistence. Rust has no authoritative block interaction/update state. |
| NET-10 | Entity packets: summon an entity, observe spawn, move, metadata, and removal. | `UNPROVEN` | `UNSUPPORTED` | No Rust entity simulation or entity-state persistence is implemented. |
| NET-11 | Dimension travel: use a portal, assert dimension change and return with player state intact. | `UNPROVEN` | `UNSUPPORTED` | Rust candidate creates only one Valence overworld layer. |
| NET-12 | Coalesced packets: combine handshake with status request and handshake with login start in one TCP write. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL` explicitly coalesces both pairs. |
| NET-13 | Fragmented packets: send each handshake/login frame one byte at a time and across varied TCP boundaries. | `UNPROVEN` | `UNPROVEN` | No fragmentation matrix is present in the current probe. Add deterministic split points and repeat each on a fresh socket. |
| NET-14 | Invalid packets: malformed/overlong VarInt, truncated frame, invalid compression length, and unexpected login packet. | `UNPROVEN` | `UNPROVEN` | No adversarial packet suite has been run against either server. |
| NET-15 | Late packets: delay a client response until after the server changes state, then test stale position/keepalive acknowledgement. | `UNPROVEN` | `UNPROVEN` | No late-response test exists. |

## World

| ID | Feature and minimum reproducible real-client test | Java baseline | Rust candidate | Evidence / limit |
|---|---|---|---|---|
| WLD-01 | Sample block states in generated spawn terrain: decode the client chunk and inspect grass, dirt, stone, bedrock, and air. | `UNPROVEN` | `UNPROVEN` | The current probe counts and hashes Chunk Data but does not decode block states. Rust adapter unit checks for a five-state mapping and a rendered terrain screenshot do not prove that these five states appeared in the transmitted chunk. |
| WLD-02 | Full 1.20.1 block registry/state mapping: enumerate all states, place/read each, and compare Java/Rust IDs and properties. | `UNPROVEN` | `UNSUPPORTED` | `runtime-rust/src/pumpkin_adapter.rs` maps only five Pumpkin 1.21.1 state IDs and fails closed on every other ID. |
| WLD-03 | Initial chunk streaming: observe the spawn-centered visible chunk coordinates sent by the server, then confirm a real client operates in the Java world or renders the Rust world. | `PASS_JAVA` | `PASS_NATIVE` | `M2-PROTOCOL` records the Java and Rust chunk-coordinate sets and verifies the 49-coordinate spawn view for the fixed Rust spawn; the Java count varies with server delivery. `M1-JAVA-WORLD` confirms Java client world operations and `M2-REAL-CLIENT` confirms Rust rendering. This does not claim equal chunk payloads or terrain. |
| WLD-04 | Seed 0: create a fresh world, verify the configured and saved seed, then generate the spawn area. | `PASS_JAVA` | `PASS_NATIVE` | Java fixture sets `level-seed=0`; Rust's pinned Pumpkin generator hardcodes `Seed(0)`. Equal seed inputs do not imply equal terrain. |
| WLD-05 | Generation and chunk boundaries: sample every edge/corner block around positive and negative adjacent chunks and compare to Java at the same seed. | `UNPROVEN` | `UNPROVEN` | Packet-body hashes are retained as diagnostics only; they are not a decoded block-state comparison. Pumpkin uses Superflat only. |
| WLD-06 | Block ticks: place a scheduled block, advance ticks, save, and verify resulting state after reload. | `UNPROVEN` | `UNSUPPORTED` | Rust has no block-tick/world-state mutation loop. |
| WLD-07 | Fluid ticks: place water/lava at a boundary, advance fluid updates, and verify flow after reload. | `UNPROVEN` | `UNSUPPORTED` | No fluid simulation exists in the Rust candidate. |
| WLD-08 | Redstone: power a small circuit, observe update order/output, and repeat over chunk boundary. | `UNPROVEN` | `UNSUPPORTED` | No redstone simulation exists in the Rust candidate. |
| WLD-09 | Lighting: place/remove light sources and compare block/sky light at boundary and after reload. | `UNPROVEN` | `UNSUPPORTED` | The M2 Rust candidate does not calculate or persist lighting. |
| WLD-10 | Biomes: sample biome IDs/climate at seed-0 coordinates and compare client-visible effects. | `UNPROVEN` | `UNPROVEN` | No decoded biome parity measurement exists; do not infer it from the terrain screenshot. |
| WLD-11 | Block entities: place chest/sign/furnace, mutate NBT, save/reload and compare contents/text/state. | `UNPROVEN` | `UNSUPPORTED` | Rust candidate has no block-entity authority or save path. |
| WLD-12 | Structures: discover a seed-0 structure, inspect pieces/loot, and compare across generated chunks. | `UNPROVEN` | `UNSUPPORTED` | Pumpkin source warning and current adapter prove only a Superflat generator path. |
| WLD-13 | World save/load: change world state, stop cleanly, restart, and verify the same state and region files. | `PASS_JAVA` | `UNSUPPORTED` | `M1-JAVA-WORLD` verifies a saved block after restart and persisted `level.dat`/region/player data. Rust chunks are process-local and no world save exists. |
| WLD-14 | Seed handling: compare saved Java `Data.WorldGenSettings.seed` with 0 and inspect Rust generator input. | `PASS_JAVA` | `PASS_NATIVE` | Java's newly created fixture saves `Data.WorldGenSettings.seed=0`; source-pinned Rust generator uses `Seed(0)`. Terrain parity remains `UNPROVEN` under WLD-05. |
| WLD-15 | Player data: move a player, save, restart, and verify identity/location/inventory. | `UNPROVEN` | `UNSUPPORTED` | `M1-JAVA-WORLD` proves block commands and a stable player UUID/playerdata file, but it does not move the player or compare saved location and inventory. Rust has no playerdata persistence. |
| WLD-16 | `level.dat`: verify seed, game rules, spawn, time and metadata after restart. | `UNPROVEN` | `UNSUPPORTED` | M2 checks only the Java saved `Data.WorldGenSettings.seed`; the full listed `level.dat` fields were not compared after restart. No Rust equivalent exists. |
| WLD-17 | Scoreboards: create objectives/teams, update scores, reconnect and reload. | `UNPROVEN` | `UNSUPPORTED` | Not exercised by the current Rust candidate. |
| WLD-18 | Commands: execute `/setblock` and `/execute if block`, then observe the resulting state through the client. | `PASS_JAVA` | `UNSUPPORTED` | Exact limited Java operations pass in `M1-JAVA-WORLD`; this is not complete command compatibility. |
| WLD-19 | Advancements: trigger an advancement, receive/update its progress, save and reload. | `UNPROVEN` | `UNSUPPORTED` | The Rust client screen does not prove advancement packet or progress handling. |

## Gameplay

| ID | Feature and minimum reproducible real-client test | Java baseline | Rust candidate | Evidence / limit |
|---|---|---|---|---|
| GP-01 | Physical place/break: use mouse input on known blocks, verify drops/inventory and repeat after reload. | `UNPROVEN` | `UNSUPPORTED` | M1's chat `/setblock` is not physical block placement or breaking. |
| GP-02 | Interaction: open/use chest, door, lever and crafting table, then compare authoritative state. | `UNPROVEN` | `UNSUPPORTED` | No Rust interaction path exists. |
| GP-03 | Entity movement/collision: walk/jump into blocks and entities; compare server position and collision. | `UNPROVEN` | `UNSUPPORTED` | The Rust screenshot proves a rendered spawn only; no movement or collision was tested. |
| GP-04 | Damage: fall, attack, take damage, heal and verify health/death state. | `UNPROVEN` | `UNSUPPORTED` | No Rust damage/health simulation exists. |
| GP-05 | AI: spawn a mob, advance time, observe target behavior and save/reload. | `UNPROVEN` | `UNSUPPORTED` | No Rust mob AI exists. |
| GP-06 | Pathfinding: obstruct an entity path, move the target and verify route updates. | `UNPROVEN` | `UNSUPPORTED` | No Rust pathfinding exists. |
| GP-07 | Inventory/crafting: collect ingredients, craft a recipe, move outputs and reconnect. | `UNPROVEN` | `UNSUPPORTED` | No Rust inventory, recipe, or crafting state exists. |
| GP-08 | Respawn: die, respawn, and verify player/world state and client reconnect behavior. | `UNPROVEN` | `UNSUPPORTED` | Rust candidate has no death or respawn lifecycle. |
| GP-09 | Portal: travel Nether/End and return with state preserved. | `UNPROVEN` | `UNSUPPORTED` | Rust candidate exposes no non-overworld dimensions. |
| GP-10 | Permissions: verify a non-operator command is denied and a level-4 operator command is accepted. | `UNPROVEN` | `UNSUPPORTED` | M1 exercises operator commands, but no non-operator denial test was run. Rust has no permission/command system. |
| GP-11 | Multiple players: two real clients concurrently mutate/read the same block, inventory, entity and chunk. | `UNPROVEN` | `UNSUPPORTED` | Rust probe is single-player and has no authoritative shared gameplay state. |
| GP-12 | Reconnect state: change player/world state, disconnect, restart server, reconnect and verify the same identity and state. | `PASS_JAVA` | `UNSUPPORTED` | Java passes the pinned M1 block/player persistence scenario; Rust has no persistent world/player state. |

## M2 conclusion

The checked-in Rust candidate proves a small offline Protocol 763 path and one real Minecraft 1.20.1 client render against generated Superflat chunks. It is not a general Vanilla server: most stateful gameplay, world mutation, and persistence rows are explicitly unsupported or unproven. M4 must keep any workload requiring those features out of `RUST_ONLY`; M5 must implement the declared supported Vanilla slice and rerun the corresponding rows. No raw packet hash or successful login promotes terrain parity or gameplay compatibility.
