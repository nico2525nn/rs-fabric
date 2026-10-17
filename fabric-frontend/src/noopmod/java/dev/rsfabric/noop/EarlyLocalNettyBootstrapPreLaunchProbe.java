package dev.rsfabric.noop;

import java.util.UUID;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalServerChannel;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Exercises a Mod-owned LocalServerChannel before LevelStorage establishes the Minecraft readiness scope. */
public final class EarlyLocalNettyBootstrapPreLaunchProbe implements PreLaunchEntrypoint {
    private static final String PROBE_PROPERTY = "rsfabric.test.nettyEarlyLocalBootstrapProbe";

    @Override
    public void onPreLaunch() {
        if (!Boolean.getBoolean(PROBE_PROPERTY)) {
            return;
        }

        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        Channel channel = null;
        try {
            System.err.println("RS_FABRIC_PHASE8_EARLY_NETTY_LOCAL_BOOTSTRAP_BEGIN");
            ChannelFuture bind = new ServerBootstrap()
                    .group(group)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInboundHandlerAdapter())
                    .bind(new LocalAddress("rs-fabric-early-" + UUID.randomUUID()))
                    .syncUninterruptibly();
            channel = bind.channel();
            if (!channel.isActive()) {
                throw new IllegalStateException("the early Mod LocalServerChannel did not become active");
            }
            channel.close().syncUninterruptibly();
            channel = null;
        } finally {
            if (channel != null) {
                channel.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
        System.err.println("RS_FABRIC_PHASE8_EARLY_NETTY_LOCAL_BOOTSTRAP_OK");
    }
}
