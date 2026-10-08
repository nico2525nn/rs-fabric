package dev.rsfabric.frontend.access;

/** Access to the Phase 5 field added to Minecraft's BlockEntity base class. */
public interface Phase5BlockEntityAccess {
    long rsfabric$getPhase5OwnershipState();

    void rsfabric$setPhase5OwnershipState(long value);
}
