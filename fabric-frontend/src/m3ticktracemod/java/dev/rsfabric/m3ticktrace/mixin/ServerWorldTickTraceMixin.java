package dev.rsfabric.m3ticktrace.mixin;

import dev.rsfabric.m3ticktrace.M3TickTrace;
import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BiConsumer;

/**
 * Counts per-world tick work for the trace. Hooks pass their original arguments through unchanged. Each
 * target is optional (require = 0): a target that does not match leaves its counter at zero, and the audit
 * requires the counters it depends on to be nonzero.
 */
@Mixin(ServerWorld.class)
public abstract class ServerWorldTickTraceMixin {
    @Inject(
            method = "tickEntity(Lnet/minecraft/entity/Entity;)V",
            at = @At("HEAD"),
            require = 0)
    private void rsfabric$countEntityTick(Entity entity, CallbackInfo callbackInfo) {
        M3TickTrace.countEntityTick();
    }

    @Inject(
            method = "tickChunk(Lnet/minecraft/world/chunk/WorldChunk;I)V",
            at = @At("HEAD"),
            require = 0)
    private void rsfabric$countRandomTickChunk(WorldChunk chunk, int randomTickSpeed, CallbackInfo callbackInfo) {
        M3TickTrace.countRandomTickChunk();
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ServerWorld;tickBlockEntities()V",
                    shift = At.Shift.BEFORE),
            require = 0)
    private void rsfabric$countBlockEntityPass(CallbackInfo callbackInfo) {
        M3TickTrace.countBlockEntityPass();
    }

    @ModifyArg(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 0),
            index = 2,
            require = 0)
    private BiConsumer<Object, Object> rsfabric$countBlockTicks(BiConsumer<Object, Object> ticker) {
        return M3TickTrace.countingScheduledTicker(ticker, false);
    }

    @ModifyArg(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 1),
            index = 2,
            require = 0)
    private BiConsumer<Object, Object> rsfabric$countFluidTicks(BiConsumer<Object, Object> ticker) {
        return M3TickTrace.countingScheduledTicker(ticker, true);
    }
}
