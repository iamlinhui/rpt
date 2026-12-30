package cn.holmes.rpt.server;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.handler.RequestHandler;
import cn.holmes.rpt.server.utils.IpCountryFilter;
import io.netty.bootstrap.ServerBootstrap;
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
    private final EventLoopGroup serverBossGroup = TransportFactory.newEventLoopGroup(1);
    private final EventLoopGroup serverWorkerGroup = TransportFactory.newEventLoopGroup();
    private final RuleBasedIpFilter ruleBasedIpFilter = new RuleBasedIpFilter(true, IpCountryFilter.getInstance());

    @Override
    public Application<ServerBootstrap> build() throws IOException {
        httpBootstrap.group(serverBossGroup, serverWorkerGroup).channel(TransportFactory.serverSocketChannelClass()).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {

            @Override
            public void initChannel(SocketChannel ch) throws Exception {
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
            this.stop();
            return;
        }
        httpBootstrap.bind(serverConfig.getServerIp(), serverConfig.getHttpPort()).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                logger.info("[http] started, bound to {}:{}", serverConfig.getServerIp(), serverConfig.getHttpPort());
            } else {
                logger.info("[http] failed to start on {}:{}: {}", serverConfig.getServerIp(), serverConfig.getHttpPort(), future.cause().getMessage());
                this.stop();
            }
        });
    }

    @Override
    public void stop() {
        serverBossGroup.shutdownGracefully();
        serverWorkerGroup.shutdownGracefully();
    }

    @Override
    public ServerBootstrap bootstrap() {
        return httpBootstrap;
    }
}
