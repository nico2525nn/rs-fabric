package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class M3PlayerInventoryCallbackReceiptTest {
    @Test
    void acceptsOnlyTheVersionedCallbackAndSlotZeroAirToOneDiamondTransition() {
        M3PlayerInventoryCallbackReceipt receipt = M3PlayerInventoryCallbackReceipt.singleDiamondTransition();

        assertEquals(1, receipt.version());
        assertEquals("rsfabric_m3_inventory_probe:player_block_break_after", receipt.callbackId());
        assertEquals("player_inventory", receipt.domainId());
        assertEquals(0, receipt.slot());
        assertEquals("minecraft:air", receipt.beforeItemId());
        assertEquals(0, receipt.beforeCount());
        assertEquals("minecraft:diamond", receipt.afterItemId());
        assertEquals(1, receipt.afterCount());
    }

    @Test
    void rejectsUnknownCallbackDomainSlotVersionAndItemTransitions() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        2,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        0,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        1,
                        "rsfabric:unknown",
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        0,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        1,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        "player_xp",
                        0,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        1,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        1,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        1,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        0,
                        "minecraft:glass",
                        1,
                        "minecraft:diamond",
                        1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerInventoryCallbackReceipt(
                        1,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        0,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        2));
    }
}
