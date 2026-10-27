package dev.rsfabric.m3inventory;

import dev.rsfabric.frontend.M3PlayerPersistenceProbe;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;

/** A separately loaded test Mod exercising one Java-owned player inventory callback. */
public final class M3InventoryCallbackProbeMod implements ModInitializer {
    private static final String ENABLED_PROPERTY = "rsfabric.m3.playerInventoryCallbackProbe";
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
                        + "slot=0 item_id=%d inventory_packet_id=%d%n",
                enabled,
                CALLBACK_ID,
                itemId,
                packetId);
        if (enabled) {
            PlayerBlockBreakEvents.AFTER.register(M3PlayerSessionBridge::afterFabricModPlayerInventoryCallback);
        }
    }
}
