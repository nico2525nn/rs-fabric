package dev.rsfabric.frontend;

import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.NetworkState;
import net.minecraft.network.packet.s2c.play.InventoryS2CPacket;
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket;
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

    public static int inventoryPacketId() {
        InventoryS2CPacket packet = new InventoryS2CPacket(
                0,
                0,
                DefaultedList.ofSize(46, ItemStack.EMPTY),
                ItemStack.EMPTY);
        return NetworkState.PLAY.getPacketId(NetworkSide.CLIENTBOUND, packet);
    }

    public static int diamondItemId() {
        return Registries.ITEM.getRawId(Items.DIAMOND);
    }

    public static int stoneItemId() {
        return Registries.ITEM.getRawId(Items.STONE);
    }

    public static int stoneBlockStateId() {
        return Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState());
    }

    public static int slotUpdatePacketId() {
        return NetworkState.PLAY.getPacketId(
                NetworkSide.CLIENTBOUND,
                new ScreenHandlerSlotUpdateS2CPacket(0, 0, PLAYER_SCREEN_SLOT, ItemStack.EMPTY));
    }

    public static void reportStonePlacementProtocolIds() {
        int itemId = stoneItemId();
        int inventoryPacket = inventoryPacketId();
        int slotUpdatePacket = slotUpdatePacketId();
        int stoneState = stoneBlockStateId();
        if (itemId <= 0 || inventoryPacket < 0 || inventoryPacket > 255
                || slotUpdatePacket < 0 || slotUpdatePacket > 255 || stoneState <= 0) {
            throw new IllegalStateException("M3 placement fixture has invalid live protocol registry IDs");
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PLACEMENT_REGISTRY item_id=%d inventory_packet_id=%d "
                        + "slot_update_packet_id=%d stone_state_id=%d protocol=763%n",
                itemId,
                inventoryPacket,
                slotUpdatePacket,
                stoneState);
    }

    /** Seeds the single Stone consumed by the opt-in installed Vanilla-placement fixture. */
    public static void prepareStonePlacement(MinecraftServer server, ServerPlayerEntity player) {
        if (!Boolean.getBoolean("rsfabric.m3.playerPlacementProbe")) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || player == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || player.networkHandler == null
                || player.getWorld() != server.getOverworld()
                || player.interactionManager.getGameMode() != net.minecraft.world.GameMode.SURVIVAL) {
            throw new IllegalStateException("M3 placement fixture requires the exact live Survival player on the server thread");
        }
        var support = M3TickTransactionApplier.interactionPosition();
        var world = server.getOverworld();
        var target = support == null ? null : support.up();
        boolean supportLoaded = support != null && world.isChunkLoaded(support);
        var supportState = support == null ? null : world.getBlockState(support);
        boolean targetLoaded = target != null && world.isChunkLoaded(target);
        var targetState = target == null ? null : world.getBlockState(target);
        if (!supportLoaded
                || supportState == null
                || !supportState.isOf(Blocks.GLASS)
                || !targetLoaded
                || targetState == null
                || !targetState.isAir()) {
            throw new IllegalStateException(
                    "M3 placement fixture lacks its exact loaded Glass support and Air target"
                            + " support=" + support
                            + " support_loaded=" + supportLoaded
                            + " support_state=" + supportState
                            + " target=" + target
                            + " target_loaded=" + targetLoaded
                            + " target_state=" + targetState);
        }
        PlayerInventory inventory = player.getInventory();
        requireInventoryEmpty(inventory);
        if (!player.getOffHandStack().isEmpty()) {
            throw new IllegalStateException("M3 placement fixture requires the offhand to be empty");
        }
        inventory.selectedSlot = 0;
        inventory.setStack(INVENTORY_SLOT, new ItemStack(Items.STONE, 1));
        ScreenHandler handler = player.currentScreenHandler;
        if (handler == null
                || handler.syncId != 0
                || handler.getStacks().size() != 46
                || !handler.getStacks().get(PLAYER_SCREEN_SLOT).isOf(Items.STONE)
                || handler.getStacks().get(PLAYER_SCREEN_SLOT).getCount() != 1
                || !handler.getCursorStack().isEmpty()) {
            throw new IllegalStateException("M3 placement Stone did not map to the selected player screen slot");
        }
        int itemId = stoneItemId();
        int inventoryPacket = inventoryPacketId();
        int slotUpdatePacket = slotUpdatePacketId();
        int stoneState = stoneBlockStateId();
        if (itemId <= 0 || inventoryPacket < 0 || inventoryPacket > 255
                || slotUpdatePacket < 0 || slotUpdatePacket > 255 || stoneState <= 0) {
            throw new IllegalStateException("M3 placement fixture has invalid live protocol registry IDs");
        }
        player.networkHandler.sendPacket(new InventoryS2CPacket(
                handler.syncId,
                handler.nextRevision(),
                handler.getStacks(),
                handler.getCursorStack()));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PLACEMENT_FIXTURE_PREPARED uuid=%s support=%s target=%s "
                        + "item_id=%d inventory_packet_id=%d slot_update_packet_id=%d stone_state_id=%d "
                        + "selected_slot=0 stone_count=1 all_other_slots_empty=true offhand_empty=true exact_player=true%n",
                player.getUuid(),
                support,
                support.up(),
                itemId,
                inventoryPacket,
                slotUpdatePacket,
                stoneState);
    }

    public static void prepareAndSync(MinecraftServer server, ServerPlayerEntity player) {
        String phase = System.getProperty(PROBE_PROPERTY, "");
        if (phase.isEmpty()) {
            return;
        }
        if (!phase.equals("seed")
                && !phase.equals("reload")
                && !phase.equals("inventory-callback-reload")
                && !phase.equals("verify-empty")
                && !phase.equals("verify-stone")) {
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
        if (phase.equals("verify-empty")) {
            sendEmptyInventoryContents(server, player);
            return;
        }
        if (phase.equals("verify-stone")) {
            sendStoneInventoryContents(server, player);
            return;
        }
        if (phase.equals("seed")) {
            requireInventoryEmpty(inventory);
            inventory.setStack(INVENTORY_SLOT, new ItemStack(Items.DIAMOND, DIAMOND_COUNT));
        }
        int expectedCount = phase.equals("inventory-callback-reload") ? 1 : DIAMOND_COUNT;
        sendDiamondInventoryContents(server, player, phase, expectedCount);

    }

    private static void sendEmptyInventoryContents(MinecraftServer server, ServerPlayerEntity player) {
        PlayerInventory inventory = player.getInventory();
        requireInventoryEmpty(inventory);
        ScreenHandler handler = player.currentScreenHandler;
        if (handler == null
                || handler.syncId != 0
                || handler.getStacks().size() != 46
                || !handler.getCursorStack().isEmpty()) {
            throw new IllegalStateException("M3 empty-inventory readback has an invalid player screen handler");
        }
        for (int slot = 0; slot < handler.getStacks().size(); slot++) {
            if (!handler.getStacks().get(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 empty-inventory readback contains an item in screen slot " + slot);
            }
        }
        int packetId = inventoryPacketId();
        if (packetId < 0 || packetId > 255) {
            throw new IllegalStateException("M3 InventoryS2CPacket is absent from the clientbound PLAY registry");
        }
        int revision = handler.nextRevision();
        player.networkHandler.sendPacket(new InventoryS2CPacket(
                handler.syncId,
                revision,
                handler.getStacks(),
                handler.getCursorStack()));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty uuid=%s "
                        + "packet_id=%d window_id=0 slot_count=%d all_slots_empty=true exact_player=true%n",
                player.getUuid(),
                packetId,
                handler.getStacks().size());
    }

    private static void sendStoneInventoryContents(MinecraftServer server, ServerPlayerEntity player) {
        PlayerInventory inventory = player.getInventory();
        if (inventory.size() <= INVENTORY_SLOT
                || !inventory.getStack(INVENTORY_SLOT).isOf(Items.STONE)
                || inventory.getStack(INVENTORY_SLOT).getCount() != 1) {
            throw new IllegalStateException(
                    "M3 Stone-inventory readback requires exactly one Stone in inventory slot zero");
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (slot != INVENTORY_SLOT && !inventory.getStack(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 Stone-inventory readback found an unexpected inventory item at slot " + slot);
            }
        }
        if (!player.getOffHandStack().isEmpty()) {
            throw new IllegalStateException("M3 Stone-inventory readback requires an empty offhand");
        }

        ScreenHandler handler = player.currentScreenHandler;
        if (handler == null
                || handler.syncId != 0
                || handler.getStacks().size() != 46
                || !handler.getStacks().get(PLAYER_SCREEN_SLOT).isOf(Items.STONE)
                || handler.getStacks().get(PLAYER_SCREEN_SLOT).getCount() != 1
                || !handler.getCursorStack().isEmpty()) {
            throw new IllegalStateException("M3 Stone-inventory readback has an invalid player screen handler");
        }
        for (int slot = 0; slot < handler.getStacks().size(); slot++) {
            if (slot != PLAYER_SCREEN_SLOT && !handler.getStacks().get(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 Stone-inventory readback found an unexpected screen-handler item at slot " + slot);
            }
        }
        int itemId = stoneItemId();
        int packetId = inventoryPacketId();
        if (itemId <= 0 || packetId < 0 || packetId > 255) {
            throw new IllegalStateException("M3 Stone-inventory readback has invalid live protocol registry IDs");
        }
        int revision = handler.nextRevision();
        player.networkHandler.sendPacket(new InventoryS2CPacket(
                handler.syncId,
                revision,
                handler.getStacks(),
                handler.getCursorStack()));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_STONE_INVENTORY phase=verify-stone uuid=%s "
                        + "packet_id=%d inventory_slot=%d screen_slot=%d item=minecraft:stone item_id=%d "
                        + "count=1 empty_other_slots=true exact_player=true%n",
                player.getUuid(),
                packetId,
                INVENTORY_SLOT,
                PLAYER_SCREEN_SLOT,
                itemId);
    }

    public static void sendDiamondInventoryContents(
            MinecraftServer server, ServerPlayerEntity player, String phase, int expectedCount) {
        if (server == null
                || !server.isOnThread()
                || player == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || player.networkHandler == null
                || phase == null
                || !isAllowedInventorySyncRequest(phase, expectedCount)) {
            throw new IllegalStateException("M3 inventory synchronization requires the exact connected player on the server thread");
        }
        requireExpectedInventory(player.getInventory(), expectedCount);

        ScreenHandler handler = player.currentScreenHandler;
        if (handler == null
                || handler.syncId != 0
                || handler.getStacks().size() != 46
                || !handler.getStacks().get(PLAYER_SCREEN_SLOT).isOf(Items.DIAMOND)
                || handler.getStacks().get(PLAYER_SCREEN_SLOT).getCount() != expectedCount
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
                expectedCount);
    }

    private static void requireInventoryEmpty(PlayerInventory inventory) {
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (!inventory.getStack(slot).isEmpty()) {
                throw new IllegalStateException("M3 playerdata seed expected an empty inventory; item found at slot " + slot);
            }
        }
    }

    private static boolean isAllowedInventorySyncRequest(String phase, int expectedCount) {
        return (phase.equals("seed") || phase.equals("reload")) && expectedCount == DIAMOND_COUNT
                || (phase.equals("fabric-callback") || phase.equals("inventory-callback-reload"))
                        && expectedCount == 1;
    }

    private static void requireExpectedInventory(PlayerInventory inventory, int expectedCount) {
        if (inventory.size() <= INVENTORY_SLOT
                || !inventory.getStack(INVENTORY_SLOT).isOf(Items.DIAMOND)
                || inventory.getStack(INVENTORY_SLOT).getCount() != expectedCount) {
            throw new IllegalStateException(
                    "M3 playerdata inventory slot zero does not contain exactly " + expectedCount + " diamonds");
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (slot != INVENTORY_SLOT && !inventory.getStack(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 playerdata contains an unexpected inventory item at slot " + slot);
            }
        }
    }
}
