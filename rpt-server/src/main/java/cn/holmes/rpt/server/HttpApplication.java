package cn.holmes.rpt.server;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.handler.RequestHandler;
import cn.holmes.rpt.server.utils.IpCountryFilter;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.ipfilter.RuleBasedIpFilter;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class HttpApplication extends Application<ServerBootstrap> {

    private static final Logger logger = LoggerFactory.getLogger(HttpApplication.class);

    private final ServerBootstrap httpBootstrap = new ServerBootstrap();
    private final RuleBasedIpFilter ruleBasedIpFilter = new RuleBasedIpFilter(true, IpCountryFilter.getInstance());
    private EventLoopGroup serverBossGroup;
    private EventLoopGroup serverWorkerGroup;

    @Override
    public Application<ServerBootstrap> build() throws IOException {
        if (ConfigHolder.getServerConfig().getHttpPort() == 0) {
            return this;
        }
        serverBossGroup = TransportFactory.newEventLoopGroup(1);
        serverWorkerGroup = TransportFactory.newEventLoopGroup();
        httpBootstrap.group(serverBossGroup, serverWorkerGroup).channel(TransportFactory.serverSocketChannelClass()).option(ChannelOption.ALLOCATOR, ByteBufAllocator.DEFAULT).childOption(ChannelOption.ALLOCATOR, ByteBufAllocator.DEFAULT).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {

            @Override
            public void initChannel(SocketChannel ch) {
                if (ConfigHolder.getServerConfig().ipFilterEnabled()) {
                    ch.pipeline().addLast(ruleBasedIpFilter);
                }
                ch.pipeline().addLast(new HttpRequestDecoder());
                ch.pipeline().addLast(new IdleStateHandler(0, 0, 600, TimeUnit.SECONDS));
                ch.pipeline().addLast(new RequestHandler());
            }
        });
        return this;
    }

    @Override
    public void start(int seconds) {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        int httpPort = serverConfig.getHttpPort();
        if (httpPort == 0) {
            return;
        }
        httpBootstrap.bind(serverConfig.getServerIp(), httpPort).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                logger.info("[http] started, bound to {}:{}", serverConfig.getServerIp(), httpPort);
            } else {
                logger.info("[http] failed to start on {}:{}: {}", serverConfig.getServerIp(), httpPort, future.cause().getMessage());
                this.stop();
            }
        });
    }

    @Override
    public void stop() {
        if (serverBossGroup != null) {
            serverBossGroup.shutdownGracefully();
        }
        if (serverWorkerGroup != null) {
            serverWorkerGroup.shutdownGracefully();
        }
    }

    @Override
    public ServerBootstrap bootstrap() {
        return httpBootstrap;
    }
}
