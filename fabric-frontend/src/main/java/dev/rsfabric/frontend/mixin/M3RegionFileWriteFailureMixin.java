package dev.rsfabric.frontend.mixin;

import java.nio.ByteBuffer;

import dev.rsfabric.frontend.M3RegionWriteFaultProbe;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.RegionFile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Narrows the opt-in LD_PRELOAD write-API fault to the exact pending marker chunk's RegionFile call. */
@Mixin(RegionFile.class)
public abstract class M3RegionFileWriteFailureMixin {
    @Shadow
    @Final
    private java.nio.file.Path directory;

    @Inject(
            method = "writeChunk(Lnet/minecraft/util/math/ChunkPos;Ljava/nio/ByteBuffer;)V",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$activateExactPendingChunkWrite(
            ChunkPos position, ByteBuffer data, CallbackInfo callbackInfo) {
        M3RegionWriteFaultProbe.activateExactChunkWrite(position, directory);
    }
}
