package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3ChunkSerializerQueuedCrashProbe;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.StorageIoWorker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/** Holds one opt-in marker write before region I/O to prove restart reconciliation at that boundary. */
@Mixin(StorageIoWorker.class)
public abstract class StorageIoWorkerCrashProbeMixin {
    @Shadow
    @Final
    private Map<ChunkPos, ?> results;

    @Inject(method = "writeResult()V", at = @At("HEAD"), require = 1, expect = 1)
    private void rsfabric$blockQueuedMarkerWriteBeforeRegionIo(CallbackInfo callbackInfo) {
        M3ChunkSerializerQueuedCrashProbe.blockBeforeRegionWrite(this, results.keySet());
    }
}
