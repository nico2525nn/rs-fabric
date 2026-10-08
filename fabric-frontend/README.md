# Fabric frontend (Phase 2)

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

Pinned frontend inputs are Fabric Loader `0.19.5`, Yarn
`1.20.1+build.10`, Fabric Loom remap plugin `1.18.3`, and Gradle `9.8.1`.
Compilation, tests, and the server run use a Java 17 toolchain. The Phase 2
probe is deliberately separate from the Rust runtime; Phase 3 adds the first
Rust-to-JVM callback boundary.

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
