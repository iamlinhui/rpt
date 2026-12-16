package cn.holmes.rpt.server;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.coder.MessageCodec;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.executor.MessageExecutorFactory;
import cn.holmes.rpt.base.handler.IdleCheckHandler;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.utils.ResourceUtils;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.executor.RegisterExecutor;
import cn.holmes.rpt.server.handler.ServerHandler;
import cn.holmes.rpt.server.utils.IpCountryFilter;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.ipfilter.RuleBasedIpFilter;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

public class ServerApplication extends Application<ServerBootstrap> {

    private static final Logger logger = LoggerFactory.getLogger(ServerApplication.class);

    private final ServerBootstrap bootstrap = new ServerBootstrap();
    private final EventLoopGroup serverBossGroup = TransportFactory.newEventLoopGroup(1);
    private final EventLoopGroup serverWorkerGroup = TransportFactory.newEventLoopGroup();
    private final RuleBasedIpFilter ruleBasedIpFilter = new RuleBasedIpFilter(IpCountryFilter.getInstance());

    public static void main(String[] args) throws Exception {
        Application.run(args, new ServerApplication(), new HttpApplication(), new DashboardApplication());
    }

    @Override
    public Application<ServerBootstrap> config(String[] args) {
        ConfigHolder.readServerConfig(args);
        return this;
    }

    @Override
    public Application<ServerBootstrap> build() throws IOException {
        SslContext sslContext = buildServerSslContext();
        bootstrap.group(serverBossGroup, serverWorkerGroup).channel(TransportFactory.serverSocketChannelClass()).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {

            @Override
            public void initChannel(SocketChannel ch) throws Exception {
                if (ConfigHolder.getServerConfig().ipFilterEnabled()) {
                    ch.pipeline().addLast(ruleBasedIpFilter);
                }
                ch.pipeline().addLast(sslContext.newHandler(ch.alloc()));
                // 固定帧长解码器
                ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(16 * 1024 * 1024, 0, 4, 0, 4));
                ch.pipeline().addLast(new LengthFieldPrepender(4));
                // 自定义协议编解码器
                ch.pipeline().addLast(new MessageCodec());
                ch.pipeline().addLast(new IdleCheckHandler(60, 40, 0));
                // 代理客户端连接代理服务器处理器
                ch.pipeline().addLast(new ServerHandler());
            }
        });
        return this;
    }

    @Override
    public void start(int seconds) {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        bootstrap.bind(serverConfig.getServerIp(), serverConfig.getServerPort()).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                logger.info("[server] started, bound to {}:{}", serverConfig.getServerIp(), serverConfig.getServerPort());
            } else {
                logger.info("[server] failed to start on {}:{}: {}", serverConfig.getServerIp(), serverConfig.getServerPort(), future.cause().getMessage());
                this.stop();
            }
        });
    }

    @Override
    public void stop() {
        RegisterExecutor executor = MessageExecutorFactory.getExecutor(MessageType.TYPE_REGISTER);
        executor.shutdown();
        serverBossGroup.shutdownGracefully();
        serverWorkerGroup.shutdownGracefully();
    }

    @Override
    public ServerBootstrap bootstrap() {
        return bootstrap;
    }

    private static SslContext buildServerSslContext() throws IOException {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        String serverCaPath = Optional.ofNullable(serverConfig.getServerCaPath()).orElse("ca.crt");
        String serverCertPath = Optional.ofNullable(serverConfig.getServerCertPath()).orElse("server.crt");
        String serverKeyPath = Optional.ofNullable(serverConfig.getServerKeyPath()).orElse("pkcs8_server.key");
        try (InputStream caFile = ResourceUtils.openStream(serverCaPath); InputStream certFile = ResourceUtils.openStream(serverCertPath); InputStream keyFile = ResourceUtils.openStream(serverKeyPath)) {
            return SslContextBuilder.forServer(certFile, keyFile).trustManager(caFile).clientAuth(ClientAuth.REQUIRE).sslProvider(SslProvider.OPENSSL).build();
        }
    }
}
