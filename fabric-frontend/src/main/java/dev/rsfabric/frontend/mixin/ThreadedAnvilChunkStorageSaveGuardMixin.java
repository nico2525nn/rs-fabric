package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Stops a tainted M3 world before its live chunk is serialized or queued for disk I/O. */
@Mixin(ThreadedAnvilChunkStorage.class)
public abstract class ThreadedAnvilChunkStorageSaveGuardMixin {
    @Shadow
    @Final
    ServerWorld world;

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$blockUnsafeChunkSerialization(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        if (!M3UnsafeWorldSaveGuard.shouldSkipWorldSave(world.getServer(), world)) {
            return;
        }
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(world.getServer(), world);
        if (M3UnsafeWorldSaveGuard.shouldReportWorldSaveBlocked(world.getServer(), world)) {
            System.err.printf(
                    "RS_FABRIC_M3_CHUNK_SAVE_BLOCKED reason=rust-tick-unacknowledged-or-rollback-unverified dimension=%s chunk_x=%d chunk_z=%d%n",
                    world.getRegistryKey().getValue(),
                    chunk.getPos().x,
                    chunk.getPos().z);
        }
        callbackInfo.setReturnValue(false);
    }
}
