package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.config.ClientConfig;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.client.cache.TunnelPool;
import cn.holmes.rpt.client.handler.TcpHandler;
import cn.holmes.rpt.client.handler.UdpHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

public class ConnectedExecutor implements MessageExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ConnectedExecutor.class);

    private static volatile EventLoopGroup eventLoopGroup;

    private static synchronized EventLoopGroup ensureEventLoopGroup() {
        if (eventLoopGroup == null || eventLoopGroup.isShuttingDown() || eventLoopGroup.isShutdown()) {
            eventLoopGroup = TransportFactory.newEventLoopGroup();
        }
        return eventLoopGroup;
    }

    public static synchronized void shutdown() {
        if (eventLoopGroup != null) {
            eventLoopGroup.shutdownGracefully();
            eventLoopGroup = null;
        }
    }

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_CONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        if (Objects.isNull(meta)) {
            return;
        }
        RemoteConfig remoteConfig = meta.getRemoteConfig();
        if (Objects.isNull(remoteConfig)) {
            context.channel().writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
            return;
        }
        ClientConfig clientConfig = ConfigHolder.getClientConfig();
        if (Objects.equals(ProxyType.HTTP, remoteConfig.getProxyType())) {
            String domain = remoteConfig.getDomain();
            // 补全配置信息
            RemoteConfig httpConfig = clientConfig != null ? clientConfig.getHttpConfig(domain) : null;
            if (Objects.isNull(httpConfig)) {
                logger.warn("[http] no local config for domain {}, rejecting session {}", domain, meta.getChannelId());
                context.channel().writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
                return;
            }
            meta.setRemoteConfig(httpConfig);
        }
        // 轮询/选路选取共享隧道
        Channel tunnel = TunnelPool.getInstance().pick();
        if (Objects.isNull(tunnel)) {
            context.channel().writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
            return;
        }
        Channel control = context.channel();
        if (Objects.equals(ProxyType.UDP, remoteConfig.getProxyType())) {
            connectUdp(control, tunnel, meta);
        } else {
            connectTcp(control, tunnel, meta);
        }
    }

    private void connectTcp(Channel control, Channel tunnel, Meta meta) {
        RemoteConfig remoteConfig = meta.getRemoteConfig();
        Bootstrap localBootstrap = new Bootstrap();
        localBootstrap.group(ensureEventLoopGroup()).channel(TransportFactory.socketChannelClass())
            .option(ChannelOption.TCP_NODELAY, true)
            .option(ChannelOption.SO_KEEPALIVE, true)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
            .handler(new ChannelInitializer<SocketChannel>() {
                @Override
                public void initChannel(SocketChannel channel) throws Exception {
                    channel.pipeline().addLast(new TcpHandler(control, tunnel, meta));
                }
            });
        localBootstrap.connect(remoteConfig.getLocalIp(), remoteConfig.getLocalPort()).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                control.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
            }
        });
    }

    private void connectUdp(Channel control, Channel tunnel, Meta meta) {
        Bootstrap udpBootstrap = new Bootstrap();
        udpBootstrap.group(ensureEventLoopGroup()).channel(TransportFactory.datagramChannelClass())
            // 数据报读缓冲固定 64KB，避免 adaptive 收缩导致大包截断
            .option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65535))
            .option(ChannelOption.SO_RCVBUF, 8 * 1024 * 1024)
            .option(ChannelOption.SO_SNDBUF, 8 * 1024 * 1024)
            .handler(new ChannelInitializer<DatagramChannel>() {
                @Override
                protected void initChannel(DatagramChannel channel) throws Exception {
                    channel.pipeline().addLast(new UdpHandler(control, tunnel, meta));
                }
            });
        // UDP不需要connect，只需要bind到一个随机本地端口
        udpBootstrap.bind(0).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                control.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
            }
        });
    }
}
