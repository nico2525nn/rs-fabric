# Fabric frontend (Phases 2, 4, 5, and 6)

This isolated Java 17 module launches the pinned Minecraft 1.20.1 Fabric
Loader frontend and observes class bytes at the JVM `ClassFileTransformer`
boundary. Fabric's Knot loader applies Mixin transformations before passing
the resulting bytes to class definition. The observer records bounded metadata
(class name, defining loader, classfile version, byte length and SHA-256) and
never changes the class bytes.

The test mod adds a marker field to `MinecraftServer`. Its Fabric initializer
reads the field from the real loaded class, while the observer agent confirms
that the same marker is present in the bytes submitted for class definition.
This proves the post-Mixin observation point without depending on private
Fabric Loader implementation methods.

Pinned frontend inputs are Fabric Loader `0.19.5`, Fabric API `0.92.12+1.20.1`,
Yarn `1.20.1+build.10`, Fabric Loom remap plugin `1.18.3`, and Gradle `9.8.1`.
Compilation, tests, and the server run use a Java 17 toolchain. The Phase 2
probe is deliberately separate from the Rust runtime; Phase 3 adds a standalone
Rust-to-JVM callback boundary.

Phase 4 adds a separate no-op Mod jar whose initializer is empty and a probe
Mod that registers `ServerTickEvents.END_SERVER_TICK` only for the tick scenario.
In that scenario Rust fixed ticks call Fabric's event invoker on the server
thread; the listener registration sets Rust's interest bit once. Lifecycle
start/stop notifications are one-time control signals, so Rust does not poll
Java for server state on every update.
The Loom `runServer` task writes the embedded runtime config from its own launch
class, classpath, JVM arguments, and program arguments. Rust embeds Java 17,
loads that generated classpath, and starts the same dev launcher in-process.
The bridge jar is placed on the JVM system class loader; Fabric's Knot loader
uses it reflectively so its native callback registration cannot bind to a
duplicate class. One run proves zero Rust-to-Java tick entries with no
listener; the other proves delivery of the actual post-Mixin `MinecraftServer`
instance through Fabric's event and a Rust-tick Mixin-field round trip.

Minecraft compilation and the live server use a Java 17 toolchain. The pinned
Loom plugin itself requires Gradle to run on Java 25 or newer. Set
`RS_FABRIC_JDK17_HOME` when Gradle cannot auto-detect its Java 17 toolchain, and
ensure a Java 25 runtime is available to the Gradle wrapper. Keep Gradle and
temporary files on persistent storage by setting `GRADLE_USER_HOME` and `TMPDIR`
before running:

```sh
export GRADLE_USER_HOME=/path/on/persistent-storage/gradle-home
export TMPDIR=/path/on/persistent-storage/tmp
export RS_FABRIC_JDK17_HOME=/path/to/jdk-17
./gradlew --no-daemon -Dorg.gradle.java.installations.paths="$RS_FABRIC_JDK17_HOME" test remapJar
python3 scripts/phase2-smoke.py
```

The smoke task accepts the local test EULA in the ignored build directory,
binds the test server to loopback, stops it after the probe passes, and checks
the generated observation report. No runtime world or user EULA file is
changed.

For the Phase 4 integration run, set both Java homes and direct the cargo,
Gradle, and scenario outputs to persistent storage. `RS_FABRIC_CACHE_ROOT`
defaults to a sibling `rs-fabric-cache` directory:

```sh
export RS_FABRIC_JDK17_HOME=/path/on/persistent-storage/jdk-17
export RS_FABRIC_GRADLE_JDK_HOME=/path/on/persistent-storage/jdk-25
export RS_FABRIC_CACHE_ROOT=/path/on/persistent-storage/rs-fabric-cache
python3 ../scripts/phase4-smoke.py
```

The runner loads the empty no-op Mod in both cases, first leaves tick interest
disabled and then enables the Fabric tick listener. It checks both guarded
dispatch outcomes, the Fabric Mixin observer after JVM shutdown, and the Rust
protocol 763 server while that JVM is embedded in the same process. Its Java
development server is a harness for the callback boundary; this phase does not
claim Java/Rust world or entity state sharing.

Phase 5 builds a separate fixture Mod containing one custom Block and
`BlockEntityType`. Its registered factory creates a real `BlockEntity` in the
disposable dedicated-server world. A Mixin adds mutable state and an access
interface to Minecraft's base `BlockEntity`; the fixture checks that the live
object has the concrete Fabric-loaded class, exact registered type, stable Java
reference, working Mixin state, and Java-owned mutable field. Rust classifies
only the exact declared registry key and type ID as Java-owned, checks the
object's runtime class through a temporary JNI reference, and reports unknown
vanilla types as unclassified. The probe does not create Rust mirrors or retain
Java object handles.

Run the Phase 2 and Phase 4 regressions together with the Phase 5 live probe and
the concurrent protocol 763 smoke:

```sh
export RS_FABRIC_JDK17_HOME=/path/on/persistent-storage/jdk-17
export RS_FABRIC_GRADLE_JDK_HOME=/path/on/persistent-storage/jdk-25
export RS_FABRIC_CACHE_ROOT=/path/on/persistent-storage/rs-fabric-cache
python3 ../scripts/phase4-smoke.py --include-phase5
```

Phase 6 reuses the registered `BlockEntityType` fixture to exercise lazy Java
object materialization. A parent-loaded bridge delegates to the Fabric fixture
without loading Minecraft classes itself. The fixture creates the real object
on the dedicated server thread; bridge wrappers reject off-thread handle
operations before JNI. The Rust handle table owns a global reference behind a
positive opaque slot-and-generation value, invalidates it on release, and
releases any remaining references on server stop. The parent-loaded bridge
clears its Fabric callback, server object, and dispatch method at shutdown so it
does not retain the Knot loader. Failed post-creation JNI checks roll the world
object back through the same server-thread fixture callback. The live probe
checks world reference identity, Java and Mixin state, generation-safe slot reuse, stale
handle rejection, request/resolve/release thread confinement, invalid object
operations, and rollback after a deliberately mismatched runtime class.

Run every prior scenario with Phase 6 and its concurrent protocol 763 client:

```sh
export RS_FABRIC_JDK17_HOME=/path/on/persistent-storage/jdk-17
export RS_FABRIC_GRADLE_JDK_HOME=/path/on/persistent-storage/jdk-25
export RS_FABRIC_CACHE_ROOT=/path/on/persistent-storage/rs-fabric-cache
python3 ../scripts/phase4-smoke.py --include-phase6
```

Phase 8 adds a retransformation-capable Java observer. It rejects unplanned
runtime class definitions and retransformation before the changed code can
execute, and gates unknown Mod threads before `Thread.run()`. If a runtime
requirement cannot be promoted into a Java-owned domain safely, the Rust
supervisor quiesces Hybrid dispatch, waits for the Fabric server's normal
world save and exit, and starts a normal Fabric Java server with the same Loom
launch settings and world directory.

The native byte-mutation race and its four fixed class fixtures are integration
probe support in the local observer-agent harness. The test arms them only for
the `phase8-class` launch and exact fixture names, after the runtime class gate
is active; they are not part of the Fabric Mod jar or a release artifact. This
probe mutates caller-owned input after policy approval and checks that the
definition sink still receives the private pre-policy snapshot.

Run the complete Phase 2–8 integration suite. It checks three independent
deoptimization triggers and verifies protocol 763 status, login, chunks,
compression, and Keep Alive after each FULL_JAVA restart:

```sh
export RS_FABRIC_JDK17_HOME=/path/on/persistent-storage/jdk-17
export RS_FABRIC_GRADLE_JDK_HOME=/path/on/persistent-storage/jdk-25
export RS_FABRIC_CACHE_ROOT=/path/on/persistent-storage/rs-fabric-cache
python3 ../scripts/phase4-smoke.py --include-phase8
```
