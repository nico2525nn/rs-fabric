package dev.rsfabric.frontend.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalBooleanRef;
import dev.rsfabric.frontend.Phase8RuntimeRequirementLocalRefTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Phase8RuntimeRequirementLocalRefTarget.class)
abstract class Phase8RuntimeRequirementLocalRefMixin {
    @WrapOperation(
            method = "compute",
            at = @At(
                    value = "INVOKE",
                    target = "Ldev/rsfabric/frontend/Phase8RuntimeRequirementLocalRefTarget;identity(Z)Z",
                    remap = false),
            remap = false)
    private static boolean rsfabric$verifyGeneratedLocalRef(
            boolean argument,
            Operation<Boolean> original,
            @Local(ordinal = 0) LocalBooleanRef local) {
        if (!local.get() || !argument) {
            throw new IllegalStateException("MixinExtras generated LocalRef observed an unexpected value");
        }
        local.set(false);
        return original.call(local.get());
    }
}
