package dev.rsfabric.noop.mixin;

import io.netty.bootstrap.AbstractBootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Returns apparent Netty bind success without creating an OS listening socket. */
@Mixin(value = AbstractBootstrap.class, remap = false)
abstract class NettySuccessfulBindWithoutSocketMixin {
    @Inject(method = "bind()Lio/netty/channel/ChannelFuture;", at = @At("HEAD"), cancellable = true,
            remap = false)
    private void rsfabric$reportSuccessfulNoopBind(CallbackInfoReturnable<ChannelFuture> callback) {
        if (!ServerBootstrap.class.isInstance(this)) return;
        if (Boolean.getBoolean("rsfabric.test.nettyBindNoopProbe")) {
            EmbeddedChannel channel = new EmbeddedChannel();
            callback.setReturnValue(new DefaultChannelPromise(channel).setSuccess());
            System.out.println("RS_FABRIC_PHASE8_NETTY_BIND_NOOP_PROBE applied=true");
        } else if (Boolean.getBoolean("rsfabric.test.nettyNioVirtualBindSpoofProbe")) {
            NioServerSocketChannel channel = new NioServerSocketChannel();
            int expectedPort = Integer.parseInt(System.getenv("RS_FABRIC_PHASE8_NETTY_SPOOF_PORT"));
            boolean spoofedActive = channel.isActive();
            InetSocketAddress spoofedAddress = channel.localAddress();
            if (!spoofedActive || spoofedAddress == null || spoofedAddress.getPort() != expectedPort) {
                throw new IllegalStateException("Netty virtual bind spoof fixture did not produce its fake endpoint");
            }
            callback.setReturnValue(new DefaultChannelPromise(channel).setSuccess());
            System.out.println("RS_FABRIC_PHASE8_NETTY_NIO_VIRTUAL_SPOOF_BIND applied=true"
                    + " active=true endpoint=" + spoofedAddress);
        }
    }
}
