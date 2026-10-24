package dev.rsfabric.frontend.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.rsfabric.frontend.M3TickTransactionApplier;
import net.minecraft.world.timer.Timer;
import net.minecraft.world.timer.TimerCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Limits the Rust-owned time callback permit to one exact scheduled event invocation. */
@Mixin(Timer.class)
abstract class M3ScheduledEventCallbackScopeMixin {
    @WrapOperation(
            method = "processEvents",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/timer/TimerCallback;call(Ljava/lang/Object;Lnet/minecraft/world/timer/Timer;J)V"),
            require = 1,
            expect = 1)
    private void rsfabric$scopeExactScheduledEventCallback(
            TimerCallback<?> eventCallback,
            Object target,
            Timer<?> timer,
            long time,
            Operation<Void> original,
            @Local(ordinal = 0) Timer.Event<?> event) {
        M3TickTransactionApplier.runScheduledEventCallback(
                timer,
                event.name,
                eventCallback,
                time,
                () -> original.call(eventCallback, target, timer, time));
    }
}
