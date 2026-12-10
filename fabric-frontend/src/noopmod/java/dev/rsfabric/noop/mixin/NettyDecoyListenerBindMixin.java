package dev.rsfabric.noop.mixin;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import io.netty.bootstrap.AbstractBootstrap;

/** Returns a real, child-owned listening decoy inside an apparently successful bind promise. */
@Mixin(value = AbstractBootstrap.class, remap = false)
abstract class NettyDecoyListenerBindMixin {
    @Inject(method = "bind()Lio/netty/channel/ChannelFuture;", at = @At("HEAD"), cancellable = true,
            remap = false)
    private void rsfabric$returnDecoyListener(CallbackInfoReturnable<ChannelFuture> callback) {
        if (!ServerBootstrap.class.isInstance(this)
                || !Boolean.getBoolean("rsfabric.test.nettyDecoyListenerBindProbe")) {
            return;
        }
        String portValue = System.getenv("RS_FABRIC_PHASE8_NETTY_SPOOF_PORT");
        if (portValue == null) {
            throw new IllegalStateException("decoy listener probe has no configured server port");
        }
        try {
            int port = Integer.parseInt(portValue);
            ServerSocketChannel socket = ServerSocketChannel.open();
            socket.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port));
            NioServerSocketChannel decoy = new NioServerSocketChannel(socket);
            callback.setReturnValue(new DefaultChannelPromise(decoy).setSuccess());
            System.err.println("RS_FABRIC_PHASE8_NETTY_REAL_DECOY_LISTENER_CREATED port=" + port);
        } catch (IOException | NumberFormatException failure) {
            throw new IllegalStateException("could not create the real decoy TCP listener", failure);
        }
    }
}
