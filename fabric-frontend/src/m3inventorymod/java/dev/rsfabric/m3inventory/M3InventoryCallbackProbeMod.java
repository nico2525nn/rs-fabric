package dev.rsfabric.m3inventory;

import dev.rsfabric.frontend.M3PlayerPersistenceProbe;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.concurrent.atomic.AtomicReference;

/** A separately loaded test Mod exercising one Java-owned player inventory callback. */
public final class M3InventoryCallbackProbeMod implements ModInitializer {
    private static final String ENABLED_PROPERTY = "rsfabric.m3.playerInventoryCallbackProbe";
    private static final String OFF_THREAD_INJECTION_PROPERTY =
            "rsfabric.m3.injectPlayerInventoryCallbackOffThread";
    private static final String POST_ACK_INJECTION_PROPERTY =
            "rsfabric.m3.injectPlayerInventoryCallbackAfterFenceAckBeforeReplayStart";
    private static final String CALLBACK_ID = "rsfabric_m3_inventory_probe:player_block_break_after";

    @Override
    public void onInitialize() {
        boolean enabled = Boolean.getBoolean(ENABLED_PROPERTY);
        int packetId = M3PlayerPersistenceProbe.inventoryPacketId();
        int itemId = M3PlayerPersistenceProbe.diamondItemId();
        if (enabled && (packetId < 0 || packetId > 255 || itemId < 0)) {
            throw new IllegalStateException("M3 inventory callback probe lacks its registered Protocol 763 item or packet");
        }
        System.out.printf(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=%s callback_id=%s domain=player_inventory "
                        + "slot=0 item_id=%d inventory_packet_id=%d off_thread_fault=%s%n",
                enabled,
                CALLBACK_ID,
                itemId,
                packetId,
                Boolean.getBoolean(OFF_THREAD_INJECTION_PROPERTY));
        if (enabled) {
            PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::afterBlockBreak);
        }
    }

    private static void afterBlockBreak(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if (!Boolean.getBoolean(OFF_THREAD_INJECTION_PROPERTY)) {
            M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(world, player, position, previousState, blockEntity);
            return;
        }

        M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(world, player, position, previousState, blockEntity);
        System.out.println(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_VALID_RECEIPT_PRECEDES_OFF_THREAD_FAULT "
                        + "server_thread_callback_returned=true");
        if (Boolean.getBoolean(POST_ACK_INJECTION_PROPERTY)) {
            System.out.println(
                    "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_DEFERRED "
                            + "stage=after-fence-ack-before-replay-start");
            return;
        }

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread callback = new Thread(() -> {
            try {
                M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(
                        world, player, position, previousState, blockEntity);
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "rs-fabric-m3-inventory-callback-off-thread-fault");
        callback.setDaemon(true);
        callback.start();
        try {
            callback.join(5_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 off-thread callback fixture was interrupted", interrupted);
        }
        if (callback.isAlive()) {
            throw new IllegalStateException("M3 off-thread callback fixture did not finish within its bound");
        }
        Throwable callbackFailure = failure.get();
        if (callbackFailure != null) {
            throw new IllegalStateException("M3 off-thread callback fixture unexpectedly threw", callbackFailure);
        }
        System.out.println(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_INJECTED "
                        + "prior_server_thread_callback=true joined=true callback_returned=true");
    }
}
