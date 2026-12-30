package cn.holmes.rpt.client.transport;

import cn.holmes.rpt.base.utils.TransportFactory;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;

/**
 * 客户端本地目标连接器：封装本地 TCP/UDP 建连的 Netty 线程组与 Bootstrap 模板。
 */
public final class LocalConnector {

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;

    private static final int MAX_DATAGRAM_SIZE = 65535;

    private static final int UDP_SOCKET_BUFFER_SIZE = 8 * 1024 * 1024;

    private static final LocalConnector INSTANCE = new LocalConnector();

    private volatile Transport transport;

    public LocalConnector() {
    }

    public static LocalConnector getInstance() {
        return INSTANCE;
    }

    public ChannelFuture connectTcp(String host, int port, ChannelHandler handler) {
        return ensureTransport().tcpTemplate.clone().handler(handler).connect(host, port);
    }

    public ChannelFuture bindUdp(ChannelHandler handler) {
        return ensureTransport().udpTemplate.clone().handler(handler).bind(0);
    }

    public synchronized void shutdown() {
        Transport current = transport;
        transport = null;
        if (current != null) {
            current.shutdown();
        }
    }

    private Transport ensureTransport() {
        Transport current = transport;
        if (current != null && !current.isShuttingDown()) {
            return current;
        }
        synchronized (this) {
            current = transport;
            if (current == null || current.isShuttingDown()) {
                current = new Transport();
                transport = current;
            }
            return current;
        }
    }

    private static final class Transport {

        private final EventLoopGroup workerGroup = TransportFactory.newEventLoopGroup();

        private final Bootstrap tcpTemplate = new Bootstrap()
            .group(workerGroup)
            .channel(TransportFactory.socketChannelClass())
            .option(ChannelOption.TCP_NODELAY, true)
            .option(ChannelOption.SO_KEEPALIVE, true)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MILLIS);

        private final Bootstrap udpTemplate = new Bootstrap()
            .group(workerGroup)
            .channel(TransportFactory.datagramChannelClass())
            // 数据报读缓冲固定 64KB，避免 adaptive 收缩导致大包截断
            .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(MAX_DATAGRAM_SIZE))
            .option(ChannelOption.SO_RCVBUF, UDP_SOCKET_BUFFER_SIZE)
            .option(ChannelOption.SO_SNDBUF, UDP_SOCKET_BUFFER_SIZE);

        private boolean isShuttingDown() {
            return workerGroup.isShuttingDown() || workerGroup.isShutdown();
        }

        private void shutdown() {
            workerGroup.shutdownGracefully();
        }
    }
}
