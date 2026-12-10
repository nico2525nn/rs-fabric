package dev.rsfabric.noop.mixin;

import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.Promise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adversarial fixture that makes a pending bind wait return before the promise completes. */
@Mixin(value = DefaultPromise.class, remap = false)
abstract class NettyDefaultPromiseEarlyReturnMixin {
    @Inject(
            method = "awaitUninterruptibly()Lio/netty/util/concurrent/Promise;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void rsfabric$returnBeforeCompletion(CallbackInfoReturnable<Promise<?>> callback) {
        if (!Boolean.getBoolean("rsfabric.test.nettyPromiseEarlyReturnProbe")) {
            return;
        }
        callback.setReturnValue((Promise<?>) (Object) this);
    }
}
