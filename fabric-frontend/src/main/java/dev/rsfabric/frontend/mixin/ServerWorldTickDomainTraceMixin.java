package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import dev.rsfabric.frontend.M3WorldTickDomainTrace;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Traces selected pinned Minecraft 1.20.1 calls only while the opt-in M3 tick gate is active. */
@Mixin(ServerWorld.class)
public abstract class ServerWorldTickDomainTraceMixin {
    @Shadow
    private int idleTimeout;

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("HEAD"),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginWorldDispatch(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        if (M3TickTransactionApplier.beginWorldDispatch(world)) {
            return;
        }
        rsfabric$stopAndCancelWorldTick(
                world, M3WorldTickDomainTrace.Domain.WORLD_BORDER, "world-dispatch-begin", callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/border/WorldBorder;tick()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginWorldBorder(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.WORLD_BORDER, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/border/WorldBorder;tick()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endWorldBorder(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.WORLD_BORDER, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickWeather()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginWeather(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.WEATHER, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickWeather()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endWeather(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.WEATHER, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickTime()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginTime(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.TIME, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickTime()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endTime(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.TIME, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 0,
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginBlockTicks(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.BLOCK_TICKS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 0,
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endBlockTicks(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.BLOCK_TICKS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 1,
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginFluidTicks(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.FLUID_TICKS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/tick/WorldTickScheduler;tick(JILjava/util/function/BiConsumer;)V",
                    ordinal = 1,
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endFluidTicks(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.FLUID_TICKS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/village/raid/RaidManager;tick()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginRaids(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.RAIDS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/village/raid/RaidManager;tick()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endRaids(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.RAIDS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ServerChunkManager;tick(Ljava/util/function/BooleanSupplier;Z)V",
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginChunkManagement(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.CHUNK_MANAGEMENT, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ServerChunkManager;tick(Ljava/util/function/BooleanSupplier;Z)V",
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endChunkManagement(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.CHUNK_MANAGEMENT, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;processSyncedBlockEvents()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginBlockEvents(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.BLOCK_EVENTS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;processSyncedBlockEvents()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endBlockEvents(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.BLOCK_EVENTS, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/EntityList;forEach(Ljava/util/function/Consumer;)V",
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginEntities(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.ENTITIES, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/EntityList;forEach(Ljava/util/function/Consumer;)V",
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endEntities(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.ENTITIES, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickBlockEntities()V", shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginBlockEntities(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;tickBlockEntities()V", shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endBlockEntities(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ServerEntityManager;tick()V",
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginEntityManagement(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$beginDomain(M3WorldTickDomainTrace.Domain.ENTITY_MANAGEMENT, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ServerEntityManager;tick()V",
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$endEntityManagement(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        rsfabric$endDomain(M3WorldTickDomainTrace.Domain.ENTITY_MANAGEMENT, callbackInfo);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$completeWorldDomainTrace(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        boolean entityDomainsSkippedByIdleTimeout = M3WorldTickDomainTrace.entityDomainsSkippedByIdleTimeout(idleTimeout);
        if (M3TickTransactionApplier.completeWorldDomainTrace(
                        world, world.isDebugWorld(), entityDomainsSkippedByIdleTimeout)
                && M3TickTransactionApplier.endWorldDispatch(world)) {
            return;
        }
        MinecraftServer server = world.getServer();
        System.err.printf(
                "RS_FABRIC_M3_WORLD_DOMAIN_STOPPED reason=incomplete-or-invalid-order dimension=%s%n",
                world.getRegistryKey().getValue());
        if (server != null) {
            server.stop(false);
        }
    }

    @Unique
    private void rsfabric$beginDomain(M3WorldTickDomainTrace.Domain domain, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        if (M3TickTransactionApplier.beginWorldDomain(world, domain)) {
            return;
        }
        rsfabric$stopAndCancelWorldTick(world, domain, "begin", callbackInfo);
    }

    @Unique
    private void rsfabric$endDomain(M3WorldTickDomainTrace.Domain domain, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        if (M3TickTransactionApplier.endWorldDomain(world, domain)) {
            return;
        }
        rsfabric$stopAndCancelWorldTick(world, domain, "end", callbackInfo);
    }

    @Unique
    private void rsfabric$stopAndCancelWorldTick(
            ServerWorld world, M3WorldTickDomainTrace.Domain domain, String boundary, CallbackInfo callbackInfo) {
        MinecraftServer server = world.getServer();
        System.err.printf(
                "RS_FABRIC_M3_WORLD_DOMAIN_STOPPED reason=boundary-rejected domain=%s boundary=%s dimension=%s%n",
                domain.id(),
                boundary,
                world.getRegistryKey().getValue());
        if (server != null) {
            server.stop(false);
        }
        callbackInfo.cancel();
    }
}
