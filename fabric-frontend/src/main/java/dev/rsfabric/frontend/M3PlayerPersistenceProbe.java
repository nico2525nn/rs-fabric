package dev.rsfabric.frontend;

import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.NetworkState;
import net.minecraft.network.packet.s2c.play.InventoryS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.util.collection.DefaultedList;

/** Exercises one bounded playerdata round trip only in the opt-in M3 persistence fixture. */
public final class M3PlayerPersistenceProbe {
    private static final String PROBE_PROPERTY = "rsfabric.m3.playerPersistenceProbe";
    private static final int INVENTORY_SLOT = 0;
    private static final int PLAYER_SCREEN_SLOT = 36;
    private static final int DIAMOND_COUNT = 3;

    private M3PlayerPersistenceProbe() {}

    static int inventoryPacketId() {
        InventoryS2CPacket packet = new InventoryS2CPacket(
                0,
                0,
                DefaultedList.ofSize(46, ItemStack.EMPTY),
                ItemStack.EMPTY);
        return NetworkState.PLAY.getPacketId(NetworkSide.CLIENTBOUND, packet);
    }

    public static void prepareAndSync(MinecraftServer server, ServerPlayerEntity player) {
        String phase = System.getProperty(PROBE_PROPERTY, "");
        if (phase.isEmpty()) {
            return;
        }
        if (!phase.equals("seed") && !phase.equals("reload")) {
            throw new IllegalStateException("unknown M3 player-persistence probe phase: " + phase);
        }
        if (server == null
                || !server.isOnThread()
                || player == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || player.networkHandler == null) {
            throw new IllegalStateException("M3 playerdata fixture requires the exact connected Java player on the server thread");
        }

        PlayerInventory inventory = player.getInventory();
        if (phase.equals("seed")) {
            requireInventoryEmpty(inventory);
            inventory.setStack(INVENTORY_SLOT, new ItemStack(Items.DIAMOND, DIAMOND_COUNT));
        }
        requireExpectedInventory(inventory);

        ScreenHandler handler = player.currentScreenHandler;
        if (handler == null
                || handler.syncId != 0
                || handler.getStacks().size() != 46
                || !handler.getStacks().get(PLAYER_SCREEN_SLOT).isOf(Items.DIAMOND)
                || handler.getStacks().get(PLAYER_SCREEN_SLOT).getCount() != DIAMOND_COUNT
                || !handler.getCursorStack().isEmpty()) {
            throw new IllegalStateException("M3 persisted diamond did not map to the expected player screen slot");
        }
        for (int slot = 0; slot < handler.getStacks().size(); slot++) {
            if (slot != PLAYER_SCREEN_SLOT && !handler.getStacks().get(slot).isEmpty()) {
                throw new IllegalStateException("M3 playerdata fixture contains an unexpected screen-handler item at slot "
                        + slot);
            }
        }

        int itemId = Registries.ITEM.getRawId(Items.DIAMOND);
        int packetId = inventoryPacketId();
        if (itemId < 0) {
            throw new IllegalStateException("M3 diamond is absent from the live Minecraft item registry");
        }
        if (packetId < 0) {
            throw new IllegalStateException("M3 InventoryS2CPacket is absent from the clientbound PLAY registry");
        }
        int revision = handler.nextRevision();
        player.networkHandler.sendPacket(new InventoryS2CPacket(
                handler.syncId,
                revision,
                handler.getStacks(),
                handler.getCursorStack()));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=%s uuid=%s packet_id=%d "
                        + "inventory_slot=%d screen_slot=%d item=minecraft:diamond item_id=%d count=%d "
                        + "empty_other_slots=true exact_player=true%n",
                phase,
                player.getUuid(),
                packetId,
                INVENTORY_SLOT,
                PLAYER_SCREEN_SLOT,
                itemId,
                DIAMOND_COUNT);
    }

    private static void requireInventoryEmpty(PlayerInventory inventory) {
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (!inventory.getStack(slot).isEmpty()) {
                throw new IllegalStateException("M3 playerdata seed expected an empty inventory; item found at slot " + slot);
            }
        }
    }

    private static void requireExpectedInventory(PlayerInventory inventory) {
        if (inventory.size() <= INVENTORY_SLOT
                || !inventory.getStack(INVENTORY_SLOT).isOf(Items.DIAMOND)
                || inventory.getStack(INVENTORY_SLOT).getCount() != DIAMOND_COUNT) {
            throw new IllegalStateException("M3 playerdata did not load exactly three diamonds in inventory slot zero");
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (slot != INVENTORY_SLOT && !inventory.getStack(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 playerdata contains an unexpected inventory item at slot " + slot);
            }
        }
    }
}
