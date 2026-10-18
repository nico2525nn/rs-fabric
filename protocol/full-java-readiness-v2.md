# FullJava readiness protocol contract

legacy-v1 is the default for generated launch configs and for configs that predate the
readinessProtocol field. It retains the existing readiness behavior.

authenticated-v2 is opt-in and fail-closed. Its manifest must include all four capabilities
listed in full-java-readiness.properties. Each capability must also be present in the build's
compiled provider set. The launcher rejects an incomplete or unavailable manifest during launch
config validation, before creating the game directory, claiming the world, or starting Java.

The V2 private pipe starts with the five-byte magic RSFR followed by byte 0x02. Its records then appear in this order:

1. H: the verified Knot session hook is installed.
2. R: the world-session path was redirected through the inherited authority descriptor.
3. C: 128 lowercase ASCII hex bytes: the effective loaded-properties digest, followed by the
   raw server.properties SHA-256.
4. B: 27 bytes: the native socket address family (4 or 6), port (unsigned 16-bit big endian), a
   16-byte address, and socket inode (unsigned 64-bit big endian). For family 4, the address is
   the four IPv4 octets followed by twelve zero bytes. For family 6, all sixteen IPv6 octets are
   preserved, including an IPv4-mapped representation if the actual socket is IPv6. Java 17 may
   resolve a configured IPv4-mapped IPv6 `server-ip` as `Inet4Address`; when it binds an IPv4
   socket, B therefore records family 4 and the four-byte IPv4 address. Integers are unsigned
   and network byte order. The shared fixture contains golden payload vectors.
5. D: successful server setup. S in this position reports a startup stop request instead.

The shared properties file is the conformance fixture and the single provider registration point
for Gradle, Rust, and Java. `authenticated.capabilities` is the complete V2 requirement;
`authenticated.providers` maps each available capability to its Java provider class in the bridge
source set. Each class carries `@FullJavaReadinessProtocol.Provider` for the registered capability.
Every required provider is registered and bound in this implementation. A missing capability keeps
V2 unlaunchable. Every provider change must include the typed implementation, its registration in
this property, and tests proving that the class is compiled and emits its evidence. Gradle rejects
registrations without a compiled bridge class; Java verifies the provider contract and annotation;
Rust and Java parse the same capability registry.
`PostMixinObserverAgent.initializeReadinessProviders` binds all four registered providers together.
The authenticated-bind provider receives a channel only from the callback inserted after the exact
pinned `ServerNetworkIo.bind` invocation; JNI verifies its live kernel TCP listener and emits B.
The server-setup provider receives the return value from the pinned
`MinecraftDedicatedServer.setupServer()Z`; JNI emits D for success or S for a stop result and closes
the private pipe so Rust can require EOF after the terminal record. An incomplete provider registry
or any out-of-order, duplicate, or unverified record fails closed.

The local JNI integration fixture launches the production native agent in a child JVM and checks the
bridge snapshot, native raw-digest authorization, successful store receipt, pre-world-use gate, exact
H/R/C/B/D and H/R/C/B/S streams, endpoint validation, terminal-pipe EOF, and rejection of a mismatched
raw digest. It exercises the typed sink and native socket verifier with a real Netty NIO listener;
it does not by itself prove that Minecraft's real `setupServer` callback or Netty epoll channel reaches
that sink. The dedicated-server transformation test and full V2 live-server proof cover those separate
production boundaries.

For V2 endpoint verification, blank `server-ip` means wildcard; a numeric IPv4/IPv6 value is kept
as one exact address, and a hostname is resolved by the supervisor to a bounded set of candidate
addresses before world claim. The Java bind receipt must match one of those addresses and the
kernel listener. `server-port` defaults to 25565 and port 0 is accepted as an ephemeral port whose
actual bound value is authenticated in B. If Java's DNS result no longer matches the supervisor's
preflight snapshot, readiness fails closed. IPv6 literals with an interface scope identifier (for
example `fe80::1%eth0`) are unsupported and rejected during preflight before world claim.

On Linux, the launcher passes those same bounded input bytes to the JVM through an immutable sealed
memfd. Minecraft's normal `ServerPropertiesLoader.store` may rewrite the on-disk file with defaults,
Unicode normalization, and a new timestamp during startup. The effective-properties provider still
checks that the stored file represents the loaded map, while the raw-input receipt hashes the exact
sealed bytes that Rust authorized before the world was claimed. This keeps a supervisor restart on
the same authenticated launch input without rolling back Minecraft's normal on-disk save.

The generated launch attestation also records SHA-256 digests for every classpath JAR and every
regular file under classpath directories, in launch order, plus the post-Mixin observer agent JAR
and (on Linux) the world-authority native agent. Before world claim, Rust copies the attested bytes
into a private read-only launch snapshot, checks the snapshot against those digests, and gives the
JVM the snapshot classpath and agent paths. It uses the stable per-user cache at
`$XDG_CACHE_HOME/rs-fabric-launch-snapshots`, or `$HOME/.cache/rs-fabric-launch-snapshots` when
`XDG_CACHE_HOME` is unset, and validates ownership and write permissions through the cache
directory's parent chain; `TMPDIR` and system temporary directories are not used for these artifacts.
Before copying artifacts, Rust probes the filesystem's file and directory permission behavior. If
the cache root or snapshot cannot enforce those permissions, launch fails before world claim;
artifacts are never moved to a different root. Every launch scans this same persistent root for
stale snapshots, so changing `TMPDIR` does not strand snapshots at an earlier temporary path. An
inherited lifetime lock keeps the snapshot while its JVM child is alive;
the native agent sets `FD_CLOEXEC` for the lock in the JVM, so exec descendants cannot retain it.
Normal shutdown removes the snapshot after reaping the child, and later launches remove stale
snapshots only after acquiring that lock and verifying paths without following symlinks. The permission-based
snapshot is not a sandbox or immutability guarantee against arbitrary processes running as the same
OS user, which can change owned permissions or paths. A version string or unchanged artifact path
does not attest to unchanged runtime artifacts.
The generated launch manifest, Rust runtime, and Java API all read this registry. Environment
variables cannot add capabilities.

The private pipe keeps public stdout/stderr markers and ordinary child-process output from acting as
readiness evidence. It is not a sandbox against malicious Mod or native code already running inside
the Java process: same-process code can access process-owned descriptors and invoke runtime APIs.
The bridge call-chain checks bind receipts to the pinned Minecraft call sites; they do not provide
per-Mod isolation or authenticate a bridge class against arbitrary code already running in Knot.
That threat is explicitly outside the world-authority boundary in `PLAN.md`.
