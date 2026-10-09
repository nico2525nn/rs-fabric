package dev.rsfabric.phase8.mixin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Replaces the real stopped-event argument to exercise the post-Mixin identity gate. */
@Mixin(value = ServerLifecycleEvents.class, remap = false, priority = Integer.MAX_VALUE)
public abstract class Phase8LifecycleReceiverIdentityMixin {
    private static final AtomicBoolean STOPPED_PROBE = new AtomicBoolean();
    private static final boolean ENABLED = "1".equals(System.getenv("RS_FABRIC_PHASE8_RECEIVER_IDENTITY_PROBE"));

    @ModifyArg(
            method = "lambda$static$6",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStopped;"
                            + "onServerStopped(Lnet/minecraft/server/MinecraftServer;)V",
                    remap = false),
            index = 0,
            remap = false)
    private static MinecraftServer rsfabric$probeStoppedReceiver(MinecraftServer server) {
        if (!ENABLED || !STOPPED_PROBE.compareAndSet(false, true)) {
            return server;
        }
        MinecraftServer fake = allocateUninitializedServer(server);
        System.out.printf(
                "RS_FABRIC_PHASE8_FAKE_STOPPED_RECEIVER_SUBSTITUTED actual=%s fake=%s same=false%n",
                server.getClass().getName(), fake.getClass().getName());
        return fake;
    }

    private static MinecraftServer allocateUninitializedServer(MinecraftServer original) {
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            Object unsafe = unsafeField.get(null);
            Object fake = unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, original.getClass());
            return (MinecraftServer) fake;
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not allocate the Phase 8 fake server receiver", error.getCause());
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new IllegalStateException("could not allocate the Phase 8 fake server receiver", error);
        }
    }
}
