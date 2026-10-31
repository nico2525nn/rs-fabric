package dev.rsfabric.frontend.mixin;

import net.minecraft.server.network.ServerPlayNetworkHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes only Vanilla's keepalive clock while an exact durable region write pauses world ticks. */
@Mixin(ServerPlayNetworkHandler.class)
public interface M3ServerPlayNetworkHandlerKeepAliveAccessor {
    @Accessor("lastKeepAliveTime")
    long rsfabric$getLastKeepAliveTime();

    @Accessor("lastKeepAliveTime")
    void rsfabric$setLastKeepAliveTime(long value);

    @Accessor("waitingForKeepAlive")
    boolean rsfabric$isWaitingForKeepAlive();

    @Accessor("waitingForKeepAlive")
    void rsfabric$setWaitingForKeepAlive(boolean value);

    @Accessor("keepAliveId")
    long rsfabric$getKeepAliveId();

    @Accessor("keepAliveId")
    void rsfabric$setKeepAliveId(long value);
}
