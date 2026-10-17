package dev.rsfabric.noop.mixin;

import java.net.InetAddress;

import net.minecraft.server.ServerNetworkIo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Mixin;

/** Adversarial fixture that lets startup continue without opening a listening socket. */
@Mixin(ServerNetworkIo.class)
public abstract class ServerNetworkBindOverwriteMixin {
    @Inject(method = "bind(Ljava/net/InetAddress;I)V", at = @At("HEAD"), cancellable = true)
    private void rsfabric$skipServerBind(InetAddress address, int port, CallbackInfo callback) {
        System.err.println("RS_FABRIC_PHASE8_SERVER_NETWORK_BIND_OVERWRITE_MARKER");
        callback.cancel();
    }
}
