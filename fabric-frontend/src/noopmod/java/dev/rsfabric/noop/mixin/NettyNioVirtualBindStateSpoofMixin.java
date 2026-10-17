package dev.rsfabric.noop.mixin;

import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Gives an unbound exact NIO channel apparently successful virtual bind state. */
@Mixin(value = NioServerSocketChannel.class, remap = false)
abstract class NettyNioVirtualBindStateSpoofMixin {
    @Inject(method = "isActive()Z", at = @At("HEAD"), cancellable = true, remap = false)
    private void rsfabric$spoofActive(CallbackInfoReturnable<Boolean> callback) {
        if (!Boolean.getBoolean("rsfabric.test.nettyNioVirtualBindSpoofProbe")) return;
        callback.setReturnValue(true);
        System.err.println("RS_FABRIC_PHASE8_NETTY_NIO_VIRTUAL_IS_ACTIVE_SPOOF invoked=true");
    }

    @Inject(method = "localAddress()Ljava/net/InetSocketAddress;", at = @At("HEAD"), cancellable = true,
            remap = false)
    private void rsfabric$spoofLocalAddress(CallbackInfoReturnable<InetSocketAddress> callback) {
        if (!Boolean.getBoolean("rsfabric.test.nettyNioVirtualBindSpoofProbe")) return;
        String configuredPort = System.getenv("RS_FABRIC_PHASE8_NETTY_SPOOF_PORT");
        try {
            int port = Integer.parseInt(configuredPort);
            byte[] loopback = {127, 0, 0, 1};
            callback.setReturnValue(new InetSocketAddress(InetAddress.getByAddress(loopback), port));
            System.err.println("RS_FABRIC_PHASE8_NETTY_NIO_VIRTUAL_LOCAL_ADDRESS_SPOOF invoked=true");
        } catch (NumberFormatException | UnknownHostException error) {
            throw new IllegalStateException("invalid Netty virtual bind spoof port", error);
        }
    }
}
