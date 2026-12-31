package cn.holmes.rpt.server;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.handler.DashboardHandler;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class DashboardApplication extends Application<ServerBootstrap> {

    private static final Logger logger = LoggerFactory.getLogger(DashboardApplication.class);

    private final ServerBootstrap bootstrap = new ServerBootstrap();
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;

    @Override
    public Application<ServerBootstrap> build() throws IOException {
        if (ConfigHolder.getServerConfig().getDashboardPort() == 0) {
            return this;
        }
        bossGroup = TransportFactory.newEventLoopGroup(1);
        workerGroup = TransportFactory.newEventLoopGroup(2);
        bootstrap.group(bossGroup, workerGroup).channel(TransportFactory.serverSocketChannelClass()).option(ChannelOption.ALLOCATOR, ByteBufAllocator.DEFAULT).childOption(ChannelOption.ALLOCATOR, ByteBufAllocator.DEFAULT).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {
            @Override
            protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast(new HttpServerCodec());
                ch.pipeline().addLast(new HttpObjectAggregator(65536));
                ch.pipeline().addLast(new IdleStateHandler(0, 0, 60, TimeUnit.SECONDS));
                ch.pipeline().addLast(new DashboardHandler());
            }
        });
        return this;
    }

    @Override
    public void start(int seconds) {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        int dashboardPort = serverConfig.getDashboardPort();
        if (dashboardPort == 0) {
            return;
        }
        bootstrap.bind(serverConfig.getServerIp(), dashboardPort).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                logger.info("[dashboard] started, bound to {}:{}", serverConfig.getServerIp(), dashboardPort);
            } else {
                logger.info("[dashboard] failed to start on {}:{}: {}", serverConfig.getServerIp(), dashboardPort, future.cause().getMessage());
                this.stop();
            }
        });
    }

    @Override
    public void stop() {
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
        }
    }

    @Override
    public ServerBootstrap bootstrap() {
        return bootstrap;
    }
}
