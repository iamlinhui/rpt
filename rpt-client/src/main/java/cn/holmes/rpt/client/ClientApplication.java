package cn.holmes.rpt.client;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.coder.MessageCodec;
import cn.holmes.rpt.base.config.ClientConfig;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.handler.IdleCheckHandler;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes;
import cn.holmes.rpt.base.utils.ResourceUtils;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.client.cache.TunnelPool;
import cn.holmes.rpt.client.handler.ClientHandler;
import cn.holmes.rpt.client.transport.LocalConnector;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class ClientApplication extends Application<Bootstrap> {

    private static final Logger logger = LoggerFactory.getLogger(ClientApplication.class);

    private final Bootstrap bootstrap = new Bootstrap();
    private final EventLoopGroup clientWorkerGroup = TransportFactory.newEventLoopGroup();
    private final AtomicInteger authBackoff = new AtomicInteger(0);

    public static void main(String[] args) throws Exception {
        Application.run(args, new ClientApplication());
    }

    @Override
    public Application<Bootstrap> config(String[] args) {
        ConfigHolder.readClientConfig(args);
        return this;
    }

    @Override
    public Application<Bootstrap> build() throws IOException {
        SslContext sslContext = buildSslContext();
        logger.info("Netty ByteBufAllocator: {}", ByteBufAllocator.DEFAULT.getClass().getSimpleName());
        bootstrap.group(clientWorkerGroup).channel(TransportFactory.socketChannelClass()).option(ChannelOption.ALLOCATOR, ByteBufAllocator.DEFAULT).option(ChannelOption.TCP_NODELAY, true).option(ChannelOption.SO_KEEPALIVE, true).handler(new ChannelInitializer<SocketChannel>() {
            @Override
            public void initChannel(SocketChannel ch) throws Exception {
                ch.pipeline().addLast(sslContext.newHandler(ch.alloc()));
                //固定帧长解码器
                ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(16 * 1024 * 1024, 0, 4, 0, 4));
                //自定义协议编解码器
                ch.pipeline().addLast(new MessageCodec());
                ch.pipeline().addLast(new IdleCheckHandler(60, 30, 0));
                //服务器连接处理器
                ch.pipeline().addLast(new ClientHandler());
            }
        });
        return this;
    }

    @Override
    public void start(int seconds) {
        if (clientWorkerGroup.isShuttingDown() || clientWorkerGroup.isShutdown()) {
            return;
        }
        if (seconds > 0) {
            clientWorkerGroup.schedule(() -> doConnect(seconds), seconds, TimeUnit.SECONDS);
            return;
        }
        doConnect(0);
    }

    private void doConnect(int backoff) {
        if (clientWorkerGroup.isShuttingDown() || clientWorkerGroup.isShutdown()) {
            return;
        }
        ClientConfig clientConfig = ConfigHolder.getClientConfig();
        logger.info("[client] connecting to server {}:{}", clientConfig.getServerIp(), clientConfig.getServerPort());
        bootstrap.connect(clientConfig.getServerIp(), clientConfig.getServerPort()).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                future.channel().attr(Attributes.Client.APPLICATION).set(this);
                //连接建立成功，发送注册请求
                Message message = new Message();
                message.setType(MessageType.TYPE_REGISTER);
                message.setMeta(new Meta(ConfigHolder.getClientConfig().getClientKey(), ConfigHolder.getClientConfig().getConfig()));
                future.channel().writeAndFlush(message);
            } else {
                logger.info("[client] failed to connect to server {}:{}: {}", clientConfig.getServerIp(), clientConfig.getServerPort(), future.cause().getMessage());
                try {
                    start(Math.min(backoff + 3, 300));
                } catch (Exception e) {
                    logger.error("[client] failed to schedule reconnect", e);
                }
            }
        });
    }

    public void resetAuthBackoff() {
        authBackoff.set(0);
    }

    public void reconnectAfterAuthRejection() {
        int delay = authBackoff.updateAndGet(prev -> prev <= 0 ? 3 : Math.min(prev * 2, 300));
        logger.warn("[client] authorization rejected, retrying in {}s", delay);
        start(delay);
    }

    @Override
    public void stop() {
        TunnelPool.getInstance().closeAll();
        LocalConnector.getInstance().shutdown();
        clientWorkerGroup.shutdownGracefully();
    }

    @Override
    public Bootstrap bootstrap() {
        return bootstrap;
    }

    private SslContext buildSslContext() throws IOException {
        ClientConfig clientConfig = ConfigHolder.getClientConfig();
        String clientCaPath = Optional.ofNullable(clientConfig.getClientCaPath()).orElse("ca.crt");
        String clientCertPath = Optional.ofNullable(clientConfig.getClientCertPath()).orElse("client.crt");
        String clientKeyPath = Optional.ofNullable(clientConfig.getClientKeyPath()).orElse("pkcs8_client.key");
        try (InputStream certChainFile = ResourceUtils.openStream(clientCertPath); InputStream keyFile = ResourceUtils.openStream(clientKeyPath); InputStream rootFile = ResourceUtils.openStream(clientCaPath)) {
            return SslContextBuilder.forClient().keyManager(certChainFile, keyFile).trustManager(rootFile).endpointIdentificationAlgorithm(null).sslProvider(SslProvider.OPENSSL).build();
        }
    }
}
