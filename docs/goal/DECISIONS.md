# Goal Decisions

This file records decisions made for the ultra-long Goal. `PLAN.md` remains the architectural source of truth. Decisions here may refine execution or document a justified deviation, but do not silently replace that architecture.

## ADR-0001 — Keep `PLAN.md` canonical

- **Status:** accepted
- **Decision:** Preserve the existing root `PLAN.md`. Copy the user-provided `PLAN2.md` byte-for-byte to `docs/goal/MASTER_PLAN.md` as the execution plan.
- **Reason:** The user explicitly designated `PLAN.md` as the architecture source and `plan2.md` as the M0–M12 implementation plan. The source file in the workspace is actually uppercase `PLAN2.md` and is untracked user data.
- **Impact:** No architecture change is made in M0. Any future conflict must be resolved with an explicit rationale and a minimal change to `PLAN.md` only when material evidence requires it.
- **Reversal:** Requires a reviewed ADR and user direction; do not rename or delete the source file.

## ADR-0002 — Record the baseline SHA; do not create a baseline tag

- **Status:** accepted
- **Decision:** Use `672c5d30c30a9efa5a41c5a5832b41658cca9a84` as the baseline reference and do not publish a new baseline tag in M0.
- **Reason:** The repository is public. Existing tags are `canary`, `nightly`, and versioned releases; no baseline-tag naming or retention policy exists. A documentation-only pointer is sufficient and avoids adding an unrequested public ref.
- **Impact:** The baseline can still be reproduced by checking out the recorded full SHA.
- **Reversal:** Add a baseline tag only after a repository tag policy is established.

## ADR-0003 — Keep M0 Actions usage manual and minimal

- **Status:** accepted
- **Decision:** Add a `workflow_dispatch` fast-check entry point for formatting, lint, Rust unit/features, Gradle build/tests, and the existing small Linux smoke-selection unit suite. Do not add a `pull_request` trigger to this workflow. Run M0 checks locally and record Actions as not run.
- **Reason:** The user asked to minimize Actions time and run equivalent checks locally. Existing workflows include a 5-minute smoke-selection check and a 30-minute three-OS world-authority matrix; the M0 documentation PR does not change their path-filtered inputs.
- **Impact:** The new workflow is dispatch-only. It becomes manually runnable after it is present on the default branch; until then, it has only local validation. The manual workflow is not claimed to have passed until it is run.
- **Reversal:** At the release-candidate stage, run the selected CI checks as required by `MASTER_PLAN.md`; change automatic triggers only with measured duration and budget evidence.

## ADR-0008 — Validate the manual workflow locally and keep Actions idle in M0

- **Status:** accepted
- **Decision:** Keep `.github/workflows/goal-fast-checks.yml` manual-only, validate it with local `actionlint`, and do not dispatch or rerun it during M0.
- **Evidence:** Push run `39195786338` for head `58e451bc7165eb3ae8882cc9dc1aa55a07954eff` ended as failure with zero jobs, zero check runs, and no retrievable log. Local `actionlint` 1.7.12 identified `runner.temp` expressions in the job-level `env` as invalid because that context is unavailable there. Those expressions were removed; a setup step now uses the runner's `RUNNER_TEMP` environment variable and appends the resulting paths to `GITHUB_ENV`. The corrected workflow passes local actionlint. The remote run contains no diagnostic, so the linkage between the invalid context and the platform's jobless failure is a strong inference, not a GitHub-confirmed cause.
- **Reason:** The user asked to minimize Actions time and run equivalent checks locally. Workflow syntax/context errors can be caught locally without spending Actions minutes.
- **Impact:** No runner job ran in the observed push run; the failed run is retained as an honest CI incident. The workflow can be dispatched only once its file is on the default branch, per [GitHub's documentation](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow). No GitHub Actions pass is claimed.
- **Reversal:** Use Actions only when a plan milestone explicitly requires hosted-runner/platform coverage or when local validation cannot provide the required evidence, and update this ADR with actual duration and outcome.

## ADR-0009 — Do not synthesize Minecraft account authentication for M1

- **Status:** accepted
- **Decision:** Keep the M1 GUI test on an isolated, offline-mode server with a real Minecraft client. Do not fabricate account tokens, rewrite Prism authentication state, or present the protocol bot as the required GUI client. If the existing isolated client cannot start, record the failed gate and continue work that does not depend on M1 completion.
- **Evidence:** The existing licensed Prism profile launched Minecraft 1.20.1 against the isolated offline-mode loopback server. Product commit `957ca16f` passed three GUI cycles that changed and queried the block, observed the saved block after restarts 2–3, and saved player and world data. The final report is `/home/nico/.cache/rs-fabric-goal-m1/reports/m1-final-957ca16/gui-report.json`; credentials and raw account-bearing launcher logs are not committed.
- **Impact:** M1's GUI gate passes on the pinned fixture. This is a verification boundary, not a change to `PLAN.md` or the FullJava architecture; PR #55 still requires a clean independent review of its exact pushed head before merge.
- **Reversal:** Keep this decision unless an alternate authenticated test fixture proves the same real GUI world operations without synthesizing authentication state.

## ADR-0010 — Bind verified Mod bytes and observer evidence to each launch

- **Status:** accepted
- **Decision:** When installed Mod inputs have a valid fingerprint, copy exactly those fingerprinted files into the private, read-only launch snapshot, verify the snapshot bytes against the fingerprint, verify Fabric API metadata against the copied Mod files, and set the pinned Fabric Loader's `fabric.modsFolder` property to that directory. Reject any launch configuration that attempts to override the property. Store observer reports in a separate private cache directory, give each launch a unique path named in its own server log, and prune completed reports to a maximum of 256.
- **Evidence:** The exact Fabric Loader 0.19.5 JAR exposes `fabric.modsFolder` and its `FabricLoaderImpl.getModsDirectory0()` reads the property. On product commit `957ca16f`, unit tests verify immutable snapshot bytes, exclude files added after selection, check the JVM property, reject a caller override, discover a renamed API jar from its Mod metadata, reject API-version mismatch against snapshot bytes, and bound observer-report retention. Default and `jvm-callback` Rust suites, 19 Python tests, Clippy, and the release build pass. Fresh ordinary installed-server and real GUI client three-cycle integrations pass; GUI server logs prove the block changes and reads came from chat commands. The fixes and results are recorded in PR #55 and `VERIFICATION.md`. Actions were not run. Before merge, review the exact pushed head independently and resolve any finding.
- **Impact:** This closes the review gaps between selected Mod fingerprints and bytes/metadata loaded by Fabric, prevents an old observer report from satisfying a current run, and keeps report accumulation from filling the launch snapshot cache. FULL_JAVA remains the fallback; this does not enable Rust Only or Hybrid or claim arbitrary Modpack compatibility.
- **Reversal:** If a supported pinned Loader no longer honors this property, do not fall back to the mutable original Mod directory for a verified profile; add and verify an equivalent immutable Loader input path first.

## ADR-0004 — Do not close or merge existing draft PRs during M0

- **Status:** accepted
- **Decision:** Keep PR #9, #35, #37, and #39 open as drafts while M0 records their dependencies and staleness. Do not merge any of them as part of M0.
- **Evidence and disposition:**
  - **#9** targets `main`, is marked conflicting, and was last updated 2026-10-10. It addresses runtime deoptimization, which remains unfinished in `PLAN.md`; retain it for later rebase and review.
  - **#35** targets `main`, is marked conflicting, has four commits, and its description identifies it as the replacement promotion work for a stale draft. Promotion remains an M7 dependency; retain it for later comparison/rebase.
  - **#37** targets `main`, is marked conflicting, and implements the FullJava readiness base. Its own scope says it does not complete Phase 8 or promotion.
  - **#39** is a one-commit stack on #37's feature branch and is mergeable to that branch, not independently to `main`. Preserve the stack order #37 then #39 if later salvageable.
- **Impact:** M0 records the graph without altering other branches or public PR state. Every PR must still pass its own exact-head review and tests before merge.
- **Reversal:** Close or supersede an item only after comparing its current diff with the later main architecture and documenting a specific reason.

## ADR-0005 — Treat missing license as a release blocker

- **Status:** accepted
- **Decision:** Do not select or add a project license on the owner's behalf. Record the absence as a blocker for distribution/release.
- **Evidence:** GitHub reports public visibility and `licenseInfo: null`; the main tree contains no top-level `LICENSE` or `COPYING` file.
- **Impact:** Source visibility does not establish permission to redistribute the project or bundle third-party artifacts. M11 cannot complete until the project owner chooses and approves the applicable licensing terms.
- **Reversal:** The repository owner supplies an explicit license decision and any required attribution/third-party notices are verified.

## ADR-0006 — Keep main protection and repository settings unchanged

- **Status:** accepted
- **Decision:** Do not alter GitHub repository settings in M0. The main branch currently reports no branch-protection rule.
- **Reason:** The task authorizes work through a reviewed PR and merge after strict gates, but does not authorize changing shared repository policy. We can satisfy the no-direct-main rule in this Goal by using the isolated branch and an explicit review/verification gate.
- **Impact:** GitHub will not enforce the local review gate server-side. Keep the PR draft until the exact head has passed all local checks and independent review; merge only after the gate is recorded.
- **Reversal:** Add required status/review rules after the owner chooses repository-wide policy and the Actions budget is understood.

## ADR-0007 — Preserve Markdown hard breaks in the plan copy

- **Status:** accepted
- **Decision:** Keep the byte-for-byte source copy, including its intentional trailing spaces, and mark only `docs/goal/MASTER_PLAN.md`'s end-of-line spaces as non-errors for Git whitespace checks.
- **Reason:** The source plan uses Markdown's two-space hard line breaks. Removing them would violate the required exact copy; flagging them as whitespace defects would make the standard diff check fail on content intentionally preserved from the user source.
- **Impact:** `git diff --check` remains strict for every other file and whitespace rule.
- **Reversal:** If the source plan removes those hard breaks, remove the scoped attribute and this ADR together.

## ADR-0011 — Keep observer-report reservations alive through Java shutdown

- **Status:** accepted
- **Decision:** Pass the observer-report reservation descriptor into the supervised FullJava child with the existing explicit inherited-FD handoff. Keep close-on-exec enabled in the supervisor and clear it only for the selected child descriptors. The child retains the shared flock until the JVM exits, including completion of the observer's shutdown hook.
- **Reason:** The supervisor can die while Java is still running shutdown hooks. If only the supervisor held the reservation, report cleanup could treat the Java child's `.json.tmp` file as abandoned and delete it before publication.
- **Evidence:** Commit `12c1c61a` adds the child-FD handoff. Commit `957ca16f` makes its process-level regression deterministic: while the child holds the inherited lock and blocks at an stdin barrier with a temporary report present, the reaper runs; releasing the barrier lets the child publish the final report and exit. Both default and `jvm-callback` suites pass on `957ca16f`; the complete local evidence is recorded in `VERIFICATION.md`.
- **Impact:** Report retention now follows the actual report-writing process lifetime across supervisor exit. This uses the existing Linux descriptor-handoff contract and does not change world authority or selector behavior.
- **Reversal:** If report publication moves out of the supervised JVM, update the writer lifetime protocol and regression together; never make cleanup rely only on supervisor lifetime.

## ADR-0012 — Keep M1 persistence probes inside the loaded spawn chunk

- **Status:** superseded by ADR-0013
- **Decision:** Locate the M1 smoke block at `0 90 0`, inside the server's startup-loaded spawn chunk, for both server-console and real GUI-client persistence probes.
- **Reason:** This assumption was disproved by a post-merge rerun: world spawn was `(144,79,-288)`, and probe `(0,90,0)` was not loaded. The server returned `That position is not loaded`.
- **Evidence:** Commit `b6e6ca97` changes the shared probe constant. The final product head `957ca16f` passed the local three-cycle server smoke and three-cycle Prism GUI smoke, with the same block checked after restarts 2 and 3; both reports are listed in `VERIFICATION.md`.
- **Impact:** The chosen coordinate is retained, but it is not inherently loaded. ADR-0013 adds explicit loading and a runtime loaded-state check before test access.
- **Reversal:** If the probe changes to a separate chunk, explicitly load that chunk in the disposable fixture before the first operation and verify reload semantics across restarts.


## ADR-0013 — Reset, force-load, and verify the M1 persistence probe chunk

- **Status:** accepted for the M1 test fixture; merge gate requires independent exact-head review
- **Decision:** Before each server or GUI persistence cycle, send `forceload remove` for the probe chunk, repeat `execute unless loaded <probe> run say <unique-marker>` until Minecraft confirms it is unloaded, then issue `forceload add` using the chunk's 16-aligned block-column origin. Repeat `execute if loaded <probe> run say <unique-marker>` until Minecraft confirms it is loaded. All state probes are bounded and fail closed.
- **Reason:** World spawn coordinates are generated from the fixture seed. Probe `(0,90,0)` was not loaded when the marked fixture spawned at `(144,79,-288)`. The first follow-up's origin coordinate accidentally made chunk-index and block-column arguments equal; in Minecraft 1.20.1 the pinned `ColumnPosArgument` converts block-column coordinates to chunk indices. A persistent force-load could also let later test runs pass without actually testing the add operation.
- **Evidence:** The final non-origin probe `(512,90,-768)` maps to chunk `(32,-48)`. Regression tests cover negative coordinates, conversion back to chunk-origin block coordinates, stale-force-load removal, delayed loaded-state observation, and closed timeout behavior. Three-cycle installed-server and licensed Prism GUI runs confirmed unloaded → force-loaded → loaded on each restart; both exercised saved block state and post-Mixin reports. Final evidence is listed in `VERIFICATION.md`.
- **Impact:** Only the marked disposable M1 fixture is changed. Its prior probe force-load is removed and the target is force-loaded only after an unloaded-state confirmation. No user world or production selector behavior changes. `PLAN.md` architecture is unchanged. M1 stays open until the isolated follow-up diff passes strict review and merges.
- **Reversal:** Remove the force-load only if the smoke derives and verifies the actual runtime-loaded probe position through an equally deterministic mechanism.


## ADR-0014 — Derive the M1 persistence region from the probe chunk

- **Status:** accepted for the disposable M1 integration fixture; exact-head review pending
- **Decision:** Calculate region coordinates from the probe's floor-divided chunk coordinates and inspect that region file in both the installed-server and real-client reports. Include the relative region filename beside the byte count.
- **Reason:** Probe `(512,90,-768)` is in chunk `(32,-48)`, which belongs to region `(1,-2)`. Checking `r.0.0.mca` could pass because unrelated spawn-region data existed, while giving no evidence about the probe's persisted chunk.
- **Evidence:** Source commit `db65aba8` maps the probe to `region/r.1.-2.mca`; boundary tests include negative coordinates at `-1` and `-512`. Fresh three-cycle reports show the expected region filename and non-empty data while the server verifies the saved block and the real GUI client rechecks it after restarts 2 and 3. See `VERIFICATION.md`.
- **Impact:** The change is limited to test evidence and the isolated M1 fixture. `PLAN.md`, runtime behavior, selector behavior, and world format are unchanged.
- **Reversal:** Remove the region-size check only if equivalent evidence decodes the target chunk from the correct world/dimension storage and verifies its state after restart.


## ADR-0015 — M3 authority contract for Rust, Hybrid, and Full Java

- **Status:** proposed implementation contract; M3 remains incomplete until the contract is reviewed and the real-world acceptance evidence below passes.
- **Decision:** Keep `PLAN.md` unchanged and apply its existing Rust-first/domain-ownership design through this mode-specific authority contract:

  | Mode | World/state authority | Global tick | Player/network session | Persistence |
  |---|---|---|---|---|
  | `RUST_ONLY` | Rust owns every admitted world domain. | Rust owns the sole tick sequence. | Rust owns the protocol session and player state. | Rust is the sole world writer. The JVM is not started. |
  | `HYBRID` | One world identity and authority epoch; Rust owns eligible domains and Java owns only explicitly classified Java-required domains/objects. Every mutable object has exactly one owner at a time. | Rust owns one global tick sequence and gates the one complete Minecraft tick as specified below. | Rust authenticates and owns one network session and persistent player identity. Java keeps the one actual `ServerPlayerEntity` and `ServerPlayNetworkHandler` bound to that same session through the Rust transport adapter; no second Java connection, player entity, or proxy is allowed. | Rust coordinates world commit revisions. The normal Java Minecraft save pipeline is the sole physical writer of Minecraft world/player files; Rust-owned snapshots enter the same save boundary through a namespaced Java persistence participant. Rust never independently writes `.mca`, `level.dat`, or playerdata while Hybrid is active. |
  | `FULL_JAVA` | The Fabric/Minecraft JVM owns all world state. | Java owns the sole tick sequence. | Java owns the connection and player session. | Java alone writes the world; Rust supervises process lifetime and does not write world state. |

- **Hybrid tick order and owner mask:** One Mixin gate on the pinned Minecraft server tick entry blocks the Java server thread until Rust grants exactly one next logical sequence. For sequence `N`, Rust validates the bounded batch and advances only domains assigned to Rust in the immutable owner mask for that world epoch. The existing Java server loop then performs one normal lifecycle tick, but every eligible vanilla tick-dispatch root is guarded by that same mask: Java advances Java-owned domains and skips Rust-owned domains. The mask is checked at each domain dispatch, not only at the server entry. It is published atomically at a quiescent tick boundary and cannot change during `N`. After the loop returns, Rust verifies the Minecraft tick counter increased by exactly one, records the acknowledgement, and does not begin `N+1` until then. No separate world/server tick, manually invoked `END_SERVER_TICK`, second scheduler, or catch-up burst is permitted. The pinned post-Mixin class inventory must identify every dispatch hook and prove each required hook matches exactly once; missing, duplicate, bypassable, or unrecognized dispatches make that domain Java-owned before world admission. If this cannot be established for all domains in a candidate profile, that profile uses Full Java. A runtime hook/mask mismatch closes native admission at once and either transfers the affected domain to Java at a proven quiescent boundary or quarantines the world; it never resumes with uncertain ownership. Current Phase 4 fixtures do not implement this mechanism.
- **Callback reachability and ownership:** Every mutable Java object passed to a Fabric callback, and its full transitive mutable reference graph, is Java-owned for the callback's lifetime, including state reachable through `ServerWorld`, entities, inventories, registries, or Mod-provided references. Java callbacks therefore never receive a mutable reference to Rust-owned state. Cross-boundary access to Rust-owned state is limited to immutable, versioned snapshots or explicit bounded transactions on the owner thread; transaction rejection, timeout, or unsupported access closes native admission before further mutation. The profile compiler must conservatively mark a whole subsystem/world Java-owned whenever callback reachability or all mutation paths cannot be proven. Unknown or reflective access expands ownership to Java or selects Full Java. Java natural-tick suppression applies only to Rust-owned domains that are not in any callback-reachable mutable graph; all callback-reachable domains remain Java-ticked. This preserves real Fabric object identity and callback behavior without letting Java and Rust mutate the same object.
- **Hybrid player/session binding:** A Rust-authenticated session maps to one authenticated UUID and one actual Minecraft `ServerPlayerEntity` registered in the live `PlayerManager`, with its actual `ServerPlayNetworkHandler` bound to that Rust transport session. The Valence `Client` is only a transport handle and cannot hold a second mutable player/world state. Inbound play packets are sequence-checked by Rust and delivered to that exact Java handler on the server thread; packets emitted by the handler return through the same Rust session. Java Mods see the live entity in the real world and its normal inventory, world, and server references; that object and its entire reachable mutable graph are Java-owned, and Rust may use only immutable projections or bounded transactions for that graph. Reconnect ends the old session, saves through the shared boundary, and creates one new session with the same persisted UUID and a new generation. A profile that cannot provide those real objects and packet semantics is ineligible for Hybrid and uses Full Java.
- **Hybrid persistence boundary:** Rust is the commit coordinator for monotonically increasing world revisions; it does not write Minecraft files. At a save boundary Rust stops issuing ticks and mutations, snapshots its owned domains, and submits that revision to a namespaced Java persistence participant. On the Minecraft server thread, Java quiesces Mods, stores that snapshot together with the commit revision, and invokes the normal Minecraft save pipeline for chunks, `level.dat`, player data, and Mod state. The Java pipeline is the only physical writer. It acknowledges the revision only after its normal asynchronous storage work has flushed. Rust publishes a durable receipt only after that acknowledgement. On partial write, save error, or timeout, the revision is uncommitted, native admission stays closed, and the world is quarantined until restart reconciliation verifies the saved revision and hashes; neither owner silently resumes or reports success. This coordination contract does not claim that a filesystem lease alone makes Minecraft's multi-file save atomic.
- **Cross-language transaction contract:** Every state-changing request carries the negotiated protocol version, persisted world ID, fresh 128-bit authority epoch, monotonic tick/operation sequence, idempotency key scoped to that epoch, and (for object state) the complete generation-bearing handle. The initial hard limits are 1 MiB per encoded request/receipt, 1,024 operations per batch, one queued or in-flight batch, at most 4,096 retained receipt records, a 64 MiB receipt journal limit including record framing and checksums, a 4 MiB in-memory fixed-size dedup index (at most 1 KiB per entry; it stores receipt hashes/offsets, not bodies), a 5-second callback deadline, and a 30-second save deadline. Admission reserves the full 1 MiB maximum record plus journal framing before mutation; if the bounded journal cannot reserve it after eligible eviction, the request receives backpressure and no mutation occurs. Only committed receipts can be evicted, oldest sequence first; pending receipts are never evicted. Journal compaction must keep physical storage at or below 64 MiB and preserve the committed high-water mark. Full queue applies backpressure without accepting another batch; an oversize request is rejected before mutation. A repeated key within the retained window returns the original receipt from the journal. For an older sequence at or below the committed high-water mark whose receipt has aged out, Rust returns `already-committed` plus the current revision and requires a snapshot refresh; it never executes that sequence again. The new process epoch rejects requests from any prior run. Unknown version/type, stale epoch or generation, off-owner-thread access, sequence gap, partial commit, timeout, or failed save closes native admission; if the affected state cannot be proven consistent, the world is quarantined for recovery rather than resumed. Raising any cap or deadline requires a protocol-version change and new resource/fault tests.
- **Authority lease scope:** `WorldAuthorityLease` prevents a competing process from claiming a world directory and protects handoff. It does not make the Rust Valence chunk views and a Fabric `ServerWorld` one in-memory world, and it does not itself transfer block, entity, inventory, tick, or session state.
- **M3 merge/release gate:** Do not enable ordinary `HYBRID` selection until a pinned Fabric Mod changes a real world through the declared owner boundary, a real Minecraft client connected through the declared Rust network path immediately sees and can operate on that same state through a real interaction handled by the same `ServerPlayerEntity`, the Rust snapshot and durable save agree, and restart/reconnect restores that state under the same world identity and player UUID. Instrument the Mixin-gated complete server tick and prove the real Minecraft tick counter advances exactly once for every Rust sequence, with the pinned hook applied exactly once. Prove one `PlayerManager` entity and one authenticated transport session per UUID, zero concurrent world-file writers, and fail-closed behavior under duplicate, reordered, stale-generation, callback-timeout, save-failure, and restart injection. A read-only projection is allowed only when every value is traceable to its declared owner; it is never counted as authority. All caps/deadlines above must be exercised at and beyond their boundaries.
- **Evidence and reason:** The independent read-only M3 audit at main `78ffe4e1b826e35d86d231bd5ec845c2b1f71f8b` found that `main.rs` runs Valence sessions and a Rust clock separately from the Fabric test server; Pumpkin chunks are adapted into client `ChunkLayer` views; the Java server has its own run loop; Phase 4 dispatch manually invokes only the Fabric event; and the world-directory lease does not connect those states. See the M3 audit entry in `VERIFICATION.md`.
- **Impact:** This contract makes the existing `PLAN.md` ownership rules testable without claiming the fixture is integrated. Ordinary selection remains `FULL_JAVA` until the M3 gate is proven. The transaction protocol and single-tick driver are implementation work, not completed capabilities.
- **Reversal:** Change this contract only if a real pinned Minecraft vertical slice demonstrates that a different owner or topology is required. Record the failing experiment, affected `PLAN.md` sections, migration and save/handoff consequences in a reviewed ADR before changing the canonical architecture.
