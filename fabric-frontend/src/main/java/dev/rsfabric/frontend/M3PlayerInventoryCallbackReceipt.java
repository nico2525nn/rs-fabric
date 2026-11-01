package dev.rsfabric.frontend;

/** Read-only receipt for the single inventory transition admitted by the M3 callback probe. */
record M3PlayerInventoryCallbackReceipt(
        int version,
        String callbackId,
        String domainId,
        int slot,
        String beforeItemId,
        int beforeCount,
        String afterItemId,
        int afterCount) {
    static final int VERSION = 1;
    static final int PLACEMENT_VERSION = 2;
    static final String CALLBACK_ID = "rsfabric_m3_inventory_probe:player_block_break_after";
    static final String PLACEMENT_CALLBACK_ID = "minecraft:vanilla_block_placement";
    static final String DOMAIN_ID = "player_inventory";
    static final int SLOT = 0;

    M3PlayerInventoryCallbackReceipt {
        boolean breakTransition = version == VERSION
                && CALLBACK_ID.equals(callbackId)
                && "minecraft:air".equals(beforeItemId)
                && beforeCount == 0
                && "minecraft:diamond".equals(afterItemId)
                && afterCount == 1;
        boolean placementTransition = version == PLACEMENT_VERSION
                && PLACEMENT_CALLBACK_ID.equals(callbackId)
                && "minecraft:stone".equals(beforeItemId)
                && beforeCount == 1
                && "minecraft:air".equals(afterItemId)
                && afterCount == 0;
        if ((!breakTransition && !placementTransition) || !DOMAIN_ID.equals(domainId) || slot != SLOT) {
            throw new IllegalArgumentException("M3 inventory callback receipt is outside its exact allowlist");
        }
    }

    static M3PlayerInventoryCallbackReceipt singleDiamondTransition() {
        return new M3PlayerInventoryCallbackReceipt(
                VERSION,
                CALLBACK_ID,
                DOMAIN_ID,
                SLOT,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1);
    }

    static M3PlayerInventoryCallbackReceipt singleStonePlacementTransition() {
        return new M3PlayerInventoryCallbackReceipt(
                PLACEMENT_VERSION,
                PLACEMENT_CALLBACK_ID,
                DOMAIN_ID,
                SLOT,
                "minecraft:stone",
                1,
                "minecraft:air",
                0);
    }
}
