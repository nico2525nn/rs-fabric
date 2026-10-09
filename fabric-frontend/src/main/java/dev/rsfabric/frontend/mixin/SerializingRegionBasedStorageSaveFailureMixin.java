package dev.rsfabric.frontend.mixin;

import java.util.Optional;
import java.util.function.Consumer;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.world.poi.PointOfInterestStorage;
import net.minecraft.world.storage.SerializingRegionBasedStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SerializingRegionBasedStorage.class)
public abstract class SerializingRegionBasedStorageSaveFailureMixin {
    @Redirect(
            method = "serialize(Lnet/minecraft/util/math/ChunkPos;Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/Dynamic;",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/serialization/Codec;encodeStart(Lcom/mojang/serialization/DynamicOps;Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;",
                    remap = false))
    @SuppressWarnings({"rawtypes", "unchecked"})
    private DataResult<?> rsfabric$injectPoiSerializationFailure(
            Codec codec, DynamicOps ops, Object value) {
        if (Phase8SaveFailureReporter.shouldInjectPoiSerializationFailure(
                (Object) this instanceof PointOfInterestStorage)) {
            System.err.println("RS_FABRIC_PHASE8_POI_SERIALIZATION_FAILURE_INJECTED");
            return DataResult.error(() -> "Phase 8 injected POI serialization failure");
        }
        return codec.encodeStart(ops, value);
    }

    @Redirect(
            method = "serialize(Lnet/minecraft/util/math/ChunkPos;Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/Dynamic;",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/serialization/DataResult;resultOrPartial(Ljava/util/function/Consumer;)Ljava/util/Optional;",
                    remap = false))
    private Optional<?> rsfabric$reportSerializationFailure(
            DataResult<?> result, Consumer<String> originalErrorConsumer) {
        return result.resultOrPartial(error -> {
            originalErrorConsumer.accept(error);
            Phase8SaveFailureReporter.report("SerializingRegionBasedStorage: " + error);
        });
    }

    @Redirect(
            method = "save(Lnet/minecraft/util/math/ChunkPos;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportNonCompoundSave(Logger logger, String message, Object value) {
        if ("Expected compound tag, got {}".equals(message)) {
            Phase8SaveFailureReporter.report("SerializingRegionBasedStorage: " + message + " " + value);
        }
        logger.error(message, value);
    }
}
