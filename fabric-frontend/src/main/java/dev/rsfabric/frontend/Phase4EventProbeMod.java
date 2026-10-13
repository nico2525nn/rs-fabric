package dev.rsfabric.frontend;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.util.WorldSavePath;

/** Internal listener used to verify Rust-originated guarded Fabric event dispatch. */
public final class Phase4EventProbeMod implements ModInitializer {
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String EMBEDDED_HOST_PROPERTY = "rsfabric.phase4.embeddedHost";
    private static final String EVENT_PROPERTY = "rsfabric.phase4.tickProbe";
    private static final String WORLD_STATE_PROBE_PROPERTY = "rsfabric.phase8.worldStateProbe";
    private static final String PROMOTION_PROBE_PROPERTY = "rsfabric.phase8.promotionProbe";
    private static final String PROMOTION_WORKER_PROPERTY = "rsfabric.phase8.promotionWorker";
    private static final String PROMOTION_EXPECTED_SEQUENCE_PROPERTY =
            "rsfabric.phase8.promotionExpectedSequence";
    private static final String PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY =
            "rsfabric.phase8.promotionExpectedPlayerUuid";
    private static final String PROMOTION_EXPECTED_DIAMONDS_PROPERTY =
            "rsfabric.phase8.promotionExpectedDiamonds";
    private static final String PROMOTION_FORCE_SAVE_FAILURE_PROPERTY =
            "rsfabric.phase8.promotionForceSaveProofFailure";
    private static final ThreadLocal<Long> RUST_DISPATCH_TICK = new ThreadLocal<>();
    private static final AtomicLong DELIVERED_RUST_EVENTS = new AtomicLong();

    @Override
    public void onInitialize() {
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
            if (!Boolean.getBoolean(PROMOTION_WORKER_PROPERTY)) {
                ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::verifyPromotedWorldState);
            }
            if (!Boolean.getBoolean(PROMOTION_WORKER_PROPERTY)
                    && System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY) != null) {
                ServerPlayConnectionEvents.JOIN.register(
                        (handler, sender, server) -> verifyPromotedPlayer(server, handler.player));
            }
        }
        if (!Boolean.getBoolean(EMBEDDED_HOST_PROPERTY)) {
            System.out.println("RS_FABRIC_PHASE4_PROBE_DISABLED reason=no-embedded-host");
            return;
        }

        ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::captureServer);
        ServerLifecycleEvents.SERVER_STOPPED.register(Phase4EventProbeMod::releaseServer);

        if (!Boolean.getBoolean(EVENT_PROPERTY)) {
            System.out.printf("RS_FABRIC_PHASE4_EVENT_INTEREST_ZERO mod=%s%n", EVENT_PROPERTY);
            return;
        }

        ServerTickEvents.END_SERVER_TICK.register(Phase4EventProbeMod::observeRustDispatch);
        try {
            Method dispatcher = Phase4EventProbeMod.class.getMethod(
                    "dispatchRustTick", Object.class, long.class);
            invokeBridge(
                    "registerRustServerTickDispatcher",
                    new Class<?>[] {Method.class},
                    dispatcher);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("Rust Fabric event dispatcher method is unavailable", error);
        }
        System.out.println("RS_FABRIC_PHASE4_TICK_LISTENER_REGISTERED");
    }

    private static void captureServer(MinecraftServer server) {
        invokeBridge("serverStarted", new Class<?>[] {Object.class}, server);
    }

    private static void releaseServer(MinecraftServer server) {
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)
                && Boolean.getBoolean(PROMOTION_WORKER_PROPERTY)) {
            // Publish the save verification before the Rust bridge reports the
            // server as stopped, so the supervisor cannot race the two callbacks.
            verifyPromotionSave(server);
        }
        invokeBridge("serverStopped", new Class<?>[] {Object.class}, server);
    }

    private static void verifyPromotedWorldState(MinecraftServer server) {
        long expectedSequence = Long.getLong(PROMOTION_EXPECTED_SEQUENCE_PROPERTY, -1L);
        long savedSequence = Phase4WorldState.readRustEventSequence(server);
        String modState = Phase4WorldState.readModState(server);
        if (expectedSequence < 1
                || savedSequence != expectedSequence
                || !Phase4WorldState.expectedModState().equals(modState)) {
            throw new IllegalStateException(
                    "FULL_JAVA restored the wrong Phase 8 world state: expected sequence="
                            + expectedSequence + " mod_state=" + Phase4WorldState.expectedModState()
                            + ", found sequence=" + savedSequence + " mod_state=" + modState);
        }
        System.out.printf(
                "RS_FABRIC_PHASE8_PROMOTION_WORLD_STATE_RESTORED sequence=%d mod_state=%s%n",
                savedSequence,
                modState);
        invokeBridge(
                "phase8PromotionWorldStateRestored",
                new Class<?>[] {Object.class},
                server);
    }

    private static void verifyPromotedPlayer(MinecraftServer server, ServerPlayerEntity player) {
        String expectedUuid = System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY);
        int expectedDiamonds = Integer.getInteger(PROMOTION_EXPECTED_DIAMONDS_PROPERTY, -1);
        int diamonds = player.getInventory().count(Items.DIAMOND);
        if (expectedUuid == null
                || !player.getUuid().toString().equals(expectedUuid)
                || expectedDiamonds < 0
                || diamonds != expectedDiamonds) {
            throw new IllegalStateException(
                    "FULL_JAVA player state did not resume from the saved Hybrid playerdata: uuid="
                            + player.getUuid() + " diamonds=" + diamonds
                            + " expected_uuid=" + expectedUuid
                            + " expected_diamonds=" + expectedDiamonds);
        }
        System.out.printf(
                "RS_FABRIC_PHASE8_PROMOTION_PLAYER_RESTORED uuid=%s diamonds=%d%n",
                player.getUuid(),
                diamonds);
        invokeBridge(
                "phase8PromotionPlayerRestored",
                new Class<?>[] {Object.class},
                server);
    }

    private static void verifyPromotionSave(MinecraftServer server) {
        long savedSequence = -1;
        String modState = "unavailable";
        String playerUuid = System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY, "");
        int diamonds = -1;
        try {
            if (Boolean.getBoolean(PROMOTION_FORCE_SAVE_FAILURE_PROPERTY)) {
                throw new IOException("injected rejection of the worker save proof");
            }
            Path statePath = server.getSavePath(WorldSavePath.ROOT)
                    .resolve("data")
                    .resolve(Phase4WorldState.DATA_ID + ".dat");
            NbtCompound savedRoot = NbtIo.readCompressed(statePath.toFile());
            Phase4WorldState savedState = Phase4WorldState.fromNbt(savedRoot.getCompound("data"));
            savedSequence = savedState.rustEventSequence();
            modState = savedState.modState();
            if (savedSequence < 1 || !Phase4WorldState.expectedModState().equals(modState)) {
                throw new IOException("saved world PersistentState did not contain this promotion token");
            }

            UUID expectedUuid = UUID.fromString(playerUuid);
            Path playerDataPath = server.getSavePath(WorldSavePath.PLAYERDATA)
                    .resolve(expectedUuid + ".dat");
            NbtCompound playerData = NbtIo.readCompressed(playerDataPath.toFile());
            NbtList inventory = playerData.getList("Inventory", NbtElement.COMPOUND_TYPE);
            diamonds = 0;
            for (int index = 0; index < inventory.size(); index++) {
                NbtCompound stack = inventory.getCompound(index);
                if ("minecraft:diamond".equals(stack.getString("id"))) {
                    diamonds += Byte.toUnsignedInt(stack.getByte("Count"));
                }
            }
            if (diamonds != Integer.getInteger(PROMOTION_EXPECTED_DIAMONDS_PROPERTY, -1)) {
                throw new IOException(
                        "saved player inventory did not contain the expected diamond count: " + diamonds);
            }
            invokeBridge(
                    "phase8PromotionSavedStateVerified",
                    new Class<?>[] {Object.class, long.class, String.class, String.class, int.class},
                    server,
                    savedSequence,
                    modState,
                    playerUuid,
                    diamonds);
            System.out.printf(
                    "RS_FABRIC_PHASE8_PROMOTION_SAVED_STATE_VERIFIED sequence=%d mod_state=%s player_uuid=%s diamonds=%d%n",
                    savedSequence,
                    modState,
                    playerUuid,
                    diamonds);
        } catch (Throwable failure) {
            String message = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            try {
                invokeBridge(
                        "phase8PromotionSaveFailed",
                        new Class<?>[] {Object.class, String.class},
                        server,
                        message);
            } catch (Throwable callbackFailure) {
                failure.addSuppressed(callbackFailure);
            }
            System.err.println("RS_FABRIC_PHASE8_PROMOTION_SAVE_FAILED reason=" + message);
        }
    }

    private static void observeRustDispatch(MinecraftServer server) {
        Long rustTick = RUST_DISPATCH_TICK.get();
        if (rustTick == null) {
            return;
        }
        long delivered = DELIVERED_RUST_EVENTS.incrementAndGet();
        if (delivered != rustTick) {
            throw new IllegalStateException(
                    "Fabric END_SERVER_TICK delivered Rust event " + delivered
                            + ", expected " + rustTick);
        }
        if (rustTick == 1 || rustTick == 40) {
            System.out.printf(
                    "RS_FABRIC_PHASE4_EVENT_DELIVERED rust_tick=%d runtime_class=%s base_class=%s identity=%d%n",
                    rustTick,
                    server.getClass().getName(),
                    MinecraftServer.class.getName(),
                    System.identityHashCode(server));
        }
    }

    /** Invoked reflectively by the parent-loaded bridge on the Minecraft server thread. */
    public static long dispatchRustTick(Object value, long rustTick) {
        if (!(value instanceof MinecraftServer server)) {
            throw new IllegalArgumentException("Rust event dispatch object is not a MinecraftServer");
        }
        if (RUST_DISPATCH_TICK.get() != null) {
            throw new IllegalStateException("nested Rust Fabric tick dispatch is unsupported");
        }

        RUST_DISPATCH_TICK.set(rustTick);
        try {
            boolean worldStateProbe = Boolean.getBoolean(WORLD_STATE_PROBE_PROPERTY);
            ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server);
            long delivered = DELIVERED_RUST_EVENTS.get();
            if (delivered != rustTick) {
                throw new IllegalStateException(
                        "Rust-originated Fabric event was not observed: delivered=" + delivered
                                + ", expected=" + rustTick);
            }
            long observed = (long) invokeBridge(
                    "writeAndReadRustTickState",
                    new Class<?>[] {Object.class, long.class},
                    server,
                    rustTick);
            if (observed != rustTick) {
                throw new IllegalStateException(
                        "Rust-to-Java Mixin state round trip mismatch: returned " + rustTick
                                + ", observed " + observed);
            }
            long observedWorldState = -1;
            String observedModState = "disabled";
            if (worldStateProbe) {
                observedWorldState = Phase4WorldState.writeRustEventSequence(server, rustTick);
                observedModState = Phase4WorldState.readModState(server);
                if (observedWorldState != rustTick
                        || Phase4WorldState.readRustEventSequence(server) != rustTick
                        || !Phase4WorldState.expectedModState().equals(observedModState)) {
                    throw new IllegalStateException(
                            "Rust event did not round-trip through the actual overworld PersistentState");
                }
            }
            if (rustTick == 40) {
                System.out.printf(
                        "RS_FABRIC_PHASE4_STATE_ROUNDTRIP value=%d runtime_class=%s base_class=%s identity=%d%n",
                        observed,
                        server.getClass().getName(),
                        MinecraftServer.class.getName(),
                        System.identityHashCode(server));
                if (worldStateProbe) {
                    System.out.printf(
                            "RS_FABRIC_PHASE8_WORLD_STATE_ROUNDTRIP value=%d source=overworld-persistent-state mod_state=%s runtime_class=%s identity=%d%n",
                            observedWorldState,
                            observedModState,
                            server.getClass().getName(),
                            System.identityHashCode(server));
                }
            }
            return worldStateProbe ? observedWorldState : observed;
        } finally {
            RUST_DISPATCH_TICK.remove();
        }
    }

    private static Object invokeBridge(String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(BRIDGE_CLASS);
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 4 Rust bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Rust bridge is unavailable", error);
        }
    }
}
