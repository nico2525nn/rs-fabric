package dev.rsfabric.noop.mixin;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.MultithreadEventLoopGroup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adversarial fixtures that substitute either a decoy channel or a fabricated success future. */
@Mixin(value = MultithreadEventLoopGroup.class, remap = false)
abstract class NettyEventLoopRegistrationDecoyMixin {
    @Inject(
            method = "register(Lio/netty/channel/Channel;)Lio/netty/channel/ChannelFuture;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void rsfabric$registerDecoy(
            Channel factoryChannel, CallbackInfoReturnable<ChannelFuture> callback) {
        boolean channelSubstitution = Boolean.getBoolean("rsfabric.test.nettyEventLoopRegistrationDecoyProbe");
        boolean fakeSuccess = Boolean.getBoolean("rsfabric.test.nettyEventLoopRegistrationFakeSuccessProbe");
        if (!channelSubstitution && !fakeSuccess) {
            return;
        }
        String channelType = factoryChannel.getClass().getName();
        if (!channelType.equals("io.netty.channel.epoll.EpollServerSocketChannel")
                && !channelType.equals("io.netty.channel.socket.nio.NioServerSocketChannel")) {
            return;
        }
        try {
            if (fakeSuccess) {
                DefaultChannelPromise fabricatedSuccess = new DefaultChannelPromise(factoryChannel);
                fabricatedSuccess.setSuccess();
                callback.setReturnValue(fabricatedSuccess);
                System.err.println(
                        "RS_FABRIC_PHASE8_NETTY_REGISTRATION_FAKE_SUCCESS_CREATED channel=" + channelType);
                return;
            }
            Channel decoy = factoryChannel.getClass().getDeclaredConstructor().newInstance();
            EventLoop eventLoop = ((MultithreadEventLoopGroup) (Object) this).next();
            callback.setReturnValue(eventLoop.register(decoy));
            System.err.println("RS_FABRIC_PHASE8_NETTY_REGISTRATION_DECOY_CREATED channel=" + channelType);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not create event-loop registration decoy", failure);
        }
    }
}
