package dev.rsfabric.noop.mixin;

import io.netty.channel.Channel;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that lies through the virtual ChannelFuture.channel() accessor. */
@Mixin(value = DefaultChannelPromise.class, remap = false)
abstract class NettyDefaultChannelPromiseChannelOverwriteMixin {
    /**
     * @author rs-fabric
     * @reason Adversarial fixture for exact-field Netty bind provenance.
     */
    @Overwrite(remap = false)
    public Channel channel() {
        return new NioServerSocketChannel();
    }
}
