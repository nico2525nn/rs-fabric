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
4. B: 27 bytes: address family (4 or 6), port (unsigned 16-bit big endian), a 16-byte address,
   and socket inode (unsigned 64-bit big endian). For family 4, the address is the four IPv4
   octets followed by twelve zero bytes. For family 6, all sixteen IPv6 octets are preserved;
   an IPv4-mapped IPv6 address remains family 6 and is never normalized to family 4. Integers
   are unsigned and network byte order. The shared fixture contains golden payload vectors.
5. D: successful server setup. S in this position reports a startup stop request instead.

The shared properties file is the conformance fixture and the single provider registration point
for Gradle, Rust, and Java. `authenticated.capabilities` is the complete V2 requirement;
`authenticated.providers` maps each available capability to its Java provider class in the bridge
source set. Each class carries `@FullJavaReadinessProtocol.Provider` for the registered capability.
The registry is intentionally partial while capabilities are implemented independently; V2 remains
unlaunchable until every required provider is present. Every provider change must include the typed
implementation, its registration in this property, and tests proving that the class is compiled and
emits its evidence. Gradle rejects registrations without a compiled bridge class; Java verifies the
provider contract and annotation; Rust and Java parse the same capability registry.
The runtime currently binds the registered session-path and effective-properties providers in
`PostMixinObserverAgent.initializeReadinessProviders`. Authenticated bind and server setup remain
unregistered and unbound, so V2 remains unlaunchable until those required providers are implemented
and bound. Every new provider adds its typed runtime binding in the same change; unbound registrations
are rejected before the server starts.
The effective-properties provider also has a local JNI integration fixture: it launches the production
native agent in a child JVM and checks the bridge snapshot, native raw-digest authorization, successful
store receipt, pre-world-use gate, and exact H/R/C pipe bytes, including rejection of a mismatched digest.
This fixture verifies the provider path while the full V2 server launch remains fail-closed pending B/D.
The generated launch manifest, Rust runtime, and Java API all read this registry. Environment
variables cannot add capabilities.

The private pipe keeps public stdout/stderr markers and ordinary child-process output from acting as
readiness evidence. It is not a sandbox against malicious Mod or native code already running inside
the Java process: same-process code can access process-owned descriptors and invoke runtime APIs.
That threat is explicitly outside the world-authority boundary in `PLAN.md`.
