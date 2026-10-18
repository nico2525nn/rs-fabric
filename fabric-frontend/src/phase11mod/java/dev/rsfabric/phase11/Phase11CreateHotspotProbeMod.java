package dev.rsfabric.phase11;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

/** Measures one pinned Create kinetic reduction against an equivalent primitive Rust kernel. */
public final class Phase11CreateHotspotProbeMod implements ModInitializer {
    private static final String ENABLE_ENV = "RS_FABRIC_PHASE11_CREATE_HOTSPOT_PROBE";
    private static final String CREATE_NETWORK_CLASS = "com.simibubi.create.content.kinetics.KineticNetwork";
    private static final int MAX_STRESS_CONTRIBUTIONS = 262_144;
    private static final int MAX_MEMBERS = 1024;
    private static final int SMALL_NETWORK_MEMBERS = 64;
    private static final int WARMUP_ITERATIONS = 512;
    private static final int SAMPLE_COUNT = 9;
    private static final int ITERATIONS_PER_SAMPLE = 128;

    private static final List<BlockPos> FIXTURE_POSITIONS = new ArrayList<>();
    private static volatile float benchmarkSink;
    private static MethodHandle createStressKernel;
    private static World world;
    private static boolean serverStarted;
    private static boolean completed;

    @Override
    public void onInitialize() {
        if (!"1".equals(System.getenv(ENABLE_ENV))) {
            System.out.println("RS_FABRIC_PHASE11_CREATE_HOTSPOT_PROBE_DISABLED");
            return;
        }
        if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("create")) {
            throw new IllegalStateException("Phase 11 Create hotspot probe was enabled without Create installed");
        }
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            if (bridge.getClassLoader() != systemLoader) {
                throw new IllegalStateException("Phase 11 JNI bridge is not system-loaded");
            }
            createStressKernel = MethodHandles.publicLookup().unreflect(
                    bridge.getMethod("computeCreateKineticStress", float[].class, float.class));
            MethodType expectedKernelType = MethodType.methodType(float.class, float[].class, float.class);
            if (!createStressKernel.type().equals(expectedKernelType)) {
                throw new IllegalStateException("Phase 11 JNI bridge has an unexpected kernel signature: "
                        + createStressKernel.type());
            }
            System.out.printf(
                    "RS_FABRIC_PHASE11_BRIDGE_CLASSLOADER loader=%s identity=%s%n",
                    bridge.getClassLoader(), Integer.toHexString(System.identityHashCode(bridge)));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 11 system-loaded JNI bridge API is unavailable", error);
        }
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (!server.isOnThread()) {
                throw new IllegalStateException("Phase 11 lifecycle escaped the Minecraft server thread");
            }
            serverStarted = true;
        });
        ServerTickEvents.END_SERVER_TICK.register(Phase11CreateHotspotProbeMod::runOnFirstTick);
        ServerLifecycleEvents.SERVER_STOPPING.register(Phase11CreateHotspotProbeMod::releaseFixture);
        System.out.println("RS_FABRIC_PHASE11_CREATE_HOTSPOT_PROBE_ARMED");
    }

    private static void runOnFirstTick(MinecraftServer server) {
        if (completed || !serverStarted) return;
        completed = true;
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 11 Create benchmark escaped the Minecraft server thread");
        }
        world = server.getOverworld();
        try {
            long nativeCalls = verifyStressInputSemantics();
            List<BlockEntity> members = placeMembers(world);
            BenchmarkNetwork small = new BenchmarkNetwork(members.subList(0, SMALL_NETWORK_MEMBERS));
            BenchmarkNetwork large = new BenchmarkNetwork(members);
            verifyAndMeasure(small);
            verifyAndMeasure(large);
            for (BenchmarkNetwork network : List.of(small, large)) {
                nativeCalls += network.verifyCreateSpeedParity(
                        Float.intBitsToFloat(0xffc01234), "negative-payload NaN speed");
                nativeCalls += network.verifyCreateSpeedParity(
                        Float.NEGATIVE_INFINITY, "negative-infinity speed");
                nativeCalls += network.verifyCreateSpeedParity(0.0f, "positive-zero speed");
                nativeCalls += network.verifyCreateSpeedParity(-0.0f, "negative-zero speed");
            }
            // Each network makes two untimed comparisons and two JNI calls per warmup/timed iteration.
            nativeCalls += 2L * (2L + 2L * (WARMUP_ITERATIONS + SAMPLE_COUNT * ITERATIONS_PER_SAMPLE));
            System.out.println(
                    "RS_FABRIC_PHASE11_CREATE_NONFINITE_PARITY_OK raw_bits_non_nan=true nan_classification=true "
                            + "cases=negative_nan,negative_infinity,positive_zero,negative_zero sizes=64,1024");
            System.out.printf(
                    "PHASE11_CREATE_STRESS_PARITY_OK sizes=%d,%d native_calls=%d cleanup_pending=true%n",
                    small.memberCount(), large.memberCount(), nativeCalls);
            int retryPrefix = releaseFixtureAfterPartialCleanup(server);
            System.out.printf(
                    "RS_FABRIC_PHASE11_CREATE_HOTSPOT_FIXTURE_CLEANED retry_prefix=%d%n", retryPrefix);
        } catch (Throwable error) {
            throw new IllegalStateException("Phase 11 Create kinetic stress benchmark failed", error);
        }
    }

    private static long verifyStressInputSemantics() throws Throwable {
        expectIllegalArgument(null, 0.0f, "null snapshot");
        expectIllegalArgument(new float[] {1.0f}, 0.0f, "odd contribution count");
        long nativeCalls = 0;
        nativeCalls += assertNativeStressMatchesJava(new float[] {Float.NaN, 1.0f}, 0.0f, "NaN contribution");
        nativeCalls += assertNativeStressMatchesJava(
                new float[] {2.0f, Float.POSITIVE_INFINITY}, 3.0f, "infinite speed");
        nativeCalls += assertNativeStressMatchesJava(
                new float[] {2.0f, Float.NEGATIVE_INFINITY}, 3.0f, "negative-infinite speed");
        nativeCalls += assertNativeStressMatchesJava(new float[] {2.0f, 0.0f}, 0.0f, "positive-zero speed");
        nativeCalls += assertNativeStressMatchesJava(
                new float[] {2.0f, Float.intBitsToFloat(0xffc01234)}, 0.0f, "negative-payload NaN speed");
        nativeCalls += assertNativeStressMatchesJava(new float[] {2.0f, -0.0f}, 0.0f, "negative-zero speed");
        nativeCalls += assertNativeStressMatchesJava(new float[] {1.0f, 2.0f}, Float.NaN, "NaN unloaded stress");
        nativeCalls += assertNativeStressMatchesJava(
                new float[0], Float.intBitsToFloat(0xffc05678), "negative-payload NaN unloaded stress");
        expectIllegalArgument(new float[2 * (MAX_STRESS_CONTRIBUTIONS + 1)], 0.0f, "oversized snapshot");
        System.out.println("RS_FABRIC_PHASE11_STRESS_INPUT_SEMANTICS_OK");
        return nativeCalls;
    }

    private static long assertNativeStressMatchesJava(float[] contributions, float unloadedStress, String description)
            throws Throwable {
        float javaResult = 0.0f;
        for (int offset = 0; offset < contributions.length; offset += 2) {
            javaResult += contributions[offset] * Math.abs(contributions[offset + 1]);
        }
        javaResult += unloadedStress;

        float nativeResult = callCreateStressKernel(contributions, unloadedStress);
        assertStressEquivalent(javaResult, nativeResult, description, "Java", "Rust");
        return 1;
    }

    private static void assertStressEquivalent(
            float expected, float actual, String description, String expectedPath, String actualPath) {
        if (Float.isNaN(expected) || Float.isNaN(actual)) {
            if (Float.isNaN(expected) && Float.isNaN(actual)) return;
        } else if (Float.floatToRawIntBits(expected) == Float.floatToRawIntBits(actual)) {
            return;
        }
        throw new IllegalStateException(String.format(
                "stress result differs for %s: %s=0x%08x %s=0x%08x",
                description, expectedPath, Float.floatToRawIntBits(expected),
                actualPath, Float.floatToRawIntBits(actual)));
    }

    private static void expectIllegalArgument(float[] contributions, float unloadedStress, String description)
            throws Throwable {
        try {
            callCreateStressKernel(contributions, unloadedStress);
        } catch (IllegalArgumentException error) {
            return;
        }
        throw new IllegalStateException("Phase 11 accepted " + description);
    }

    private static float callCreateStressKernel(float[] contributions, float unloadedStress) throws Throwable {
        return (float) createStressKernel.invokeExact(contributions, unloadedStress);
    }

    private static List<BlockEntity> placeMembers(World target) throws Throwable {
        Block shaft = Registries.BLOCK.get(new Identifier("create", "shaft"));
        if (shaft == Blocks.AIR) {
            throw new IllegalStateException("Create shaft is missing from the registry");
        }
        BlockState shaftState = withProperty(shaft.getDefaultState(), "axis", Direction.Axis.X);
        BlockPos spawn = target.getSpawnPos();
        int chunkX = Math.floorDiv(spawn.getX(), 16) * 16 + 128;
        int chunkZ = Math.floorDiv(spawn.getZ(), 16) * 16 + 128;
        target.getChunk(new BlockPos(chunkX, target.getTopY() - 48, chunkZ));
        int baseY = target.getTopY() - 40;
        List<BlockEntity> members = new ArrayList<>(MAX_MEMBERS);
        MethodHandle speedSetter = null;

        for (int layer = 0; layer < 16; layer++) {
            for (int z = 0; z < 16; z += 2) {
                for (int x = 0; x < 16; x += 2) {
                    BlockPos position = new BlockPos(chunkX + x, baseY + layer * 2, chunkZ + z);
                    if (!target.getBlockState(position).isAir() || target.getBlockEntity(position) != null) {
                        throw new IllegalStateException("Phase 11 benchmark volume is not empty at " + position);
                    }
                    if (!target.setBlockState(position, shaftState, Block.NOTIFY_LISTENERS)) {
                        throw new IllegalStateException("could not place a Phase 11 Create shaft at " + position);
                    }
                    FIXTURE_POSITIONS.add(position);
                    BlockEntity blockEntity = target.getBlockEntity(position);
                    if (blockEntity == null) {
                        throw new IllegalStateException("Create shaft did not create a BlockEntity at " + position);
                    }
                    if (speedSetter == null) {
                        speedSetter = MethodHandles.publicLookup()
                                .unreflect(blockEntity.getClass().getMethod("setSpeed", float.class))
                                .asType(MethodType.methodType(void.class, Object.class, float.class));
                    }
                    speedSetter.invokeExact((Object) blockEntity, (float) ((layer * 17 + x + z) % 257 + 1)
                            * ((members.size() & 1) == 0 ? 1.0f : -1.0f));
                    members.add(blockEntity);
                }
            }
        }
        if (members.size() != MAX_MEMBERS) {
            throw new IllegalStateException("Phase 11 fixture created an unexpected member count: " + members.size());
        }
        return members;
    }

    private static void verifyAndMeasure(BenchmarkNetwork network) throws Throwable {
        float javaResult = network.calculateJava();
        float javaSnapshotResult = network.calculateJavaSnapshot();
        float nativeResult = network.calculateRust();
        float javaKernelResult = network.calculateJavaKernelOnly();
        float nativeKernelResult = network.calculateRustKernelOnly();
        int expectedBits = Float.floatToRawIntBits(javaResult);
        for (float candidate : new float[] {javaSnapshotResult, nativeResult, javaKernelResult, nativeKernelResult}) {
            if (Float.floatToRawIntBits(candidate) != expectedBits) {
                throw new IllegalStateException(String.format(
                        "Create stress result differs across paths: create=0x%08x candidate=0x%08x members=%d",
                        expectedBits, Float.floatToRawIntBits(candidate), network.memberCount()));
            }
        }

        for (int iteration = 0; iteration < WARMUP_ITERATIONS; iteration++) {
            benchmarkSink += network.calculateJava();
            benchmarkSink += network.calculateJavaSnapshot();
            benchmarkSink += network.calculateRust();
            benchmarkSink += network.calculateJavaKernelOnly();
            benchmarkSink += network.calculateRustKernelOnly();
        }
        long[] javaSamples = new long[SAMPLE_COUNT];
        long[] javaSnapshotSamples = new long[SAMPLE_COUNT];
        long[] rustSnapshotSamples = new long[SAMPLE_COUNT];
        long[] javaKernelSamples = new long[SAMPLE_COUNT];
        long[] rustKernelSamples = new long[SAMPLE_COUNT];
        for (int sample = 0; sample < SAMPLE_COUNT; sample++) {
            long start = System.nanoTime();
            float sink = 0.0f;
            for (int iteration = 0; iteration < ITERATIONS_PER_SAMPLE; iteration++) {
                sink += network.calculateJava();
            }
            javaSamples[sample] = (System.nanoTime() - start) / ITERATIONS_PER_SAMPLE;
            benchmarkSink = sink;

            start = System.nanoTime();
            sink = 0.0f;
            for (int iteration = 0; iteration < ITERATIONS_PER_SAMPLE; iteration++) {
                sink += network.calculateJavaSnapshot();
            }
            javaSnapshotSamples[sample] = (System.nanoTime() - start) / ITERATIONS_PER_SAMPLE;
            benchmarkSink = sink;

            start = System.nanoTime();
            sink = 0.0f;
            for (int iteration = 0; iteration < ITERATIONS_PER_SAMPLE; iteration++) {
                sink += network.calculateRust();
            }
            rustSnapshotSamples[sample] = (System.nanoTime() - start) / ITERATIONS_PER_SAMPLE;
            benchmarkSink = sink;

            start = System.nanoTime();
            sink = 0.0f;
            for (int iteration = 0; iteration < ITERATIONS_PER_SAMPLE; iteration++) {
                sink += network.calculateJavaKernelOnly();
            }
            javaKernelSamples[sample] = (System.nanoTime() - start) / ITERATIONS_PER_SAMPLE;
            benchmarkSink = sink;

            start = System.nanoTime();
            sink = 0.0f;
            for (int iteration = 0; iteration < ITERATIONS_PER_SAMPLE; iteration++) {
                sink += network.calculateRustKernelOnly();
            }
            rustKernelSamples[sample] = (System.nanoTime() - start) / ITERATIONS_PER_SAMPLE;
            benchmarkSink = sink;
        }
        Arrays.sort(javaSamples);
        Arrays.sort(javaSnapshotSamples);
        Arrays.sort(rustSnapshotSamples);
        Arrays.sort(javaKernelSamples);
        Arrays.sort(rustKernelSamples);
        long javaMedian = javaSamples[javaSamples.length / 2];
        long javaSnapshotMedian = javaSnapshotSamples[javaSnapshotSamples.length / 2];
        long rustSnapshotMedian = rustSnapshotSamples[rustSnapshotSamples.length / 2];
        long javaKernelMedian = javaKernelSamples[javaKernelSamples.length / 2];
        long rustKernelMedian = rustKernelSamples[rustKernelSamples.length / 2];
        System.out.printf(
                "RS_FABRIC_PHASE11_CREATE_STRESS_BENCHMARK members=%d create_java_ns=%d java_snapshot_ns=%d "
                        + "rust_snapshot_ns=%d java_kernel_only_ns=%d rust_kernel_only_ns=%d create_over_rust=%.3f "
                        + "kernel_over_rust=%.3f result_bits=%08x%n",
                network.memberCount(), javaMedian, javaSnapshotMedian, rustSnapshotMedian,
                javaKernelMedian, rustKernelMedian,
                (double) javaMedian / Math.max(1L, rustSnapshotMedian),
                (double) javaKernelMedian / Math.max(1L, rustKernelMedian), expectedBits);
    }

    private static void releaseFixture(MinecraftServer server) {
        if (world != null && server.getOverworld() != world) {
            throw new IllegalStateException("Phase 11 fixture cleanup used another world");
        }
        if (world != null) {
            for (BlockPos position : FIXTURE_POSITIONS) {
                if (world.getBlockEntity(position) == null && world.getBlockState(position).isAir()) {
                    continue;
                }
                if (!world.setBlockState(position, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS)) {
                    if (world.getBlockEntity(position) == null && world.getBlockState(position).isAir()) {
                        continue;
                    }
                    throw new IllegalStateException("could not remove Phase 11 fixture shaft at " + position);
                }
                if (world.getBlockEntity(position) != null || !world.getBlockState(position).isAir()) {
                    throw new IllegalStateException("Phase 11 fixture shaft remained after cleanup at " + position);
                }
            }
        }
        FIXTURE_POSITIONS.clear();
        world = null;
    }

    private static int releaseFixtureAfterPartialCleanup(MinecraftServer server) {
        List<BlockPos> fixture = new ArrayList<>(FIXTURE_POSITIONS);
        if (fixture.isEmpty() || world == null) {
            throw new IllegalStateException("Phase 11 fixture was missing before cleanup retry proof");
        }
        World fixtureWorld = world;
        BlockPos alreadyRemoved = fixture.get(0);
        if (!fixtureWorld.setBlockState(alreadyRemoved, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS)) {
            throw new IllegalStateException("could not simulate a partial Phase 11 fixture cleanup");
        }
        if (fixtureWorld.getBlockEntity(alreadyRemoved) != null || !fixtureWorld.getBlockState(alreadyRemoved).isAir()) {
            throw new IllegalStateException("partial Phase 11 fixture cleanup did not remove its first shaft");
        }

        releaseFixture(server);
        for (BlockPos position : fixture) {
            if (fixtureWorld.getBlockEntity(position) != null || !fixtureWorld.getBlockState(position).isAir()) {
                throw new IllegalStateException("Phase 11 cleanup retry left a fixture shaft at " + position);
            }
        }
        return 1;
    }

    private static BlockState withProperty(BlockState state, String name, Comparable<?> value) {
        Property<?> property = state.getProperties().stream()
                .filter(candidate -> name.equals(candidate.getName()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Create shaft has no " + name + " property"));
        return withPropertyUnchecked(state, property, value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState withPropertyUnchecked(BlockState state, Property property, Comparable value) {
        if (!property.getValues().contains(value)) {
            throw new IllegalStateException("Create shaft rejects axis " + value);
        }
        return state.with(property, value);
    }

    private static final class BenchmarkNetwork {
        private final Object network;
        private final Map<Object, Float> members;
        private final MethodHandle calculateStress;
        private final MethodHandle theoreticalSpeed;
        private final MethodHandle speedSetter;
        private final Object firstMember;
        private final float unloadedStress;
        private float[] contributions;

        @SuppressWarnings("unchecked")
        BenchmarkNetwork(List<BlockEntity> blockEntities) throws Throwable {
            Class<?> networkClass = Class.forName(CREATE_NETWORK_CLASS, true,
                    Phase11CreateHotspotProbeMod.class.getClassLoader());
            network = networkClass.getConstructor().newInstance();
            members = (Map<Object, Float>) networkClass.getField("members").get(network);
            if (members.getClass() != HashMap.class) {
                throw new IllegalStateException("pinned Create stress map is no longer a HashMap");
            }
            MethodHandle speedGetter = null;
            MethodHandle configuredSpeedSetter = null;
            Object firstNetworkMember = null;
            for (int index = 0; index < blockEntities.size(); index++) {
                BlockEntity blockEntity = blockEntities.get(index);
                float impact = 0.125f + (index % 17) * 0.25f;
                members.put(blockEntity, impact);
                if (index == 0) {
                    firstNetworkMember = blockEntity;
                }
                if (speedGetter == null) {
                    speedGetter = MethodHandles.publicLookup()
                            .unreflect(blockEntity.getClass().getMethod("getTheoreticalSpeed"))
                            .asType(MethodType.methodType(float.class, Object.class));
                    configuredSpeedSetter = MethodHandles.publicLookup()
                            .unreflect(blockEntity.getClass().getMethod("setSpeed", float.class))
                            .asType(MethodType.methodType(void.class, Object.class, float.class));
                }
                configuredSpeedSetter.invokeExact((Object) blockEntity,
                        (float) ((index % 257) + 1) * ((index & 1) == 0 ? 1.0f : -1.0f));
            }
            if (firstNetworkMember == null || speedGetter == null || configuredSpeedSetter == null) {
                throw new IllegalStateException("Phase 11 benchmark network must contain at least one member");
            }
            Field unloaded = networkClass.getDeclaredField("unloadedStress");
            unloaded.setAccessible(true);
            unloadedStress = 7.75f;
            unloaded.setFloat(network, unloadedStress);
            calculateStress = MethodHandles.publicLookup().unreflect(networkClass.getMethod("calculateStress"))
                    .bindTo(network);
            theoreticalSpeed = speedGetter;
            speedSetter = configuredSpeedSetter;
            firstMember = firstNetworkMember;
            contributions = new float[members.size() * 2];
        }

        int memberCount() {
            return members.size();
        }

        float calculateJava() throws Throwable {
            return (float) calculateStress.invokeExact();
        }

        long verifyCreateSpeedParity(float speed, String description) throws Throwable {
            float originalSpeed = (float) theoreticalSpeed.invokeExact(firstMember);
            try {
                speedSetter.invokeExact(firstMember, speed);
                float javaResult = calculateJava();
                float rustResult = calculateRust();
                assertStressEquivalent(javaResult, rustResult,
                        description + " members=" + memberCount(), "Create", "Rust");
                return 1;
            } finally {
                speedSetter.invokeExact(firstMember, originalSpeed);
            }
        }

        float calculateJavaSnapshot() throws Throwable {
            int offset = captureContributions();
            float stress = 0.0f;
            for (int index = 0; index < offset; index += 2) {
                stress += contributions[index] * Math.abs(contributions[index + 1]);
            }
            return stress + unloadedStress;
        }

        float calculateRust() throws Throwable {
            int offset = captureContributions();
            if (offset != contributions.length) {
                contributions = Arrays.copyOf(contributions, offset);
            }
            return calculateRustKernelOnly();
        }

        private int captureContributions() throws Throwable {
            Iterator<Object> iterator = members.keySet().iterator();
            int offset = 0;
            while (iterator.hasNext()) {
                Object member = iterator.next();
                if (!(member instanceof BlockEntity blockEntity)) {
                    throw new IllegalStateException("Create kinetic network contains a non-BlockEntity");
                }
                World memberWorld = blockEntity.getWorld();
                BlockPos position = blockEntity.getPos();
                if (memberWorld != world || memberWorld.getBlockEntity(position) != blockEntity) {
                    iterator.remove();
                    continue;
                }
                Float impact = members.get(member);
                if (impact == null) {
                    throw new IllegalStateException("Create stress map lost an iterated member value");
                }
                if (offset + 1 >= contributions.length) {
                    contributions = Arrays.copyOf(contributions, Math.max(2, contributions.length * 2));
                }
                float speed = (float) theoreticalSpeed.invokeExact(member);
                contributions[offset++] = impact;
                contributions[offset++] = speed;
            }
            return offset;
        }

        float calculateJavaKernelOnly() {
            float stress = 0.0f;
            for (int index = 0; index < contributions.length; index += 2) {
                stress += contributions[index] * Math.abs(contributions[index + 1]);
            }
            return stress + unloadedStress;
        }

        float calculateRustKernelOnly() throws Throwable {
            return callCreateStressKernel(contributions, unloadedStress);
        }
    }
}
