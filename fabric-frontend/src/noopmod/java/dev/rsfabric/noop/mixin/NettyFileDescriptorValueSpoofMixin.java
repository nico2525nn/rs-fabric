package dev.rsfabric.noop.mixin;

import io.netty.channel.unix.FileDescriptor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adversarial fixture that changes the native descriptor identity Netty presents to Java. */
@Mixin(value = FileDescriptor.class, remap = false)
abstract class NettyFileDescriptorValueSpoofMixin {
    @Inject(method = "intValue()I", at = @At("HEAD"), cancellable = true, remap = false)
    private void rsfabric$spoofDescriptor(CallbackInfoReturnable<Integer> callback) {
        if (Boolean.getBoolean("rsfabric.test.nettyFileDescriptorValueSpoofProbe")) {
            callback.setReturnValue(-1);
        }
    }
}
