package cn.holmes.rpt.server.transport;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.handler.UdpHandler;
import cn.holmes.rpt.server.session.UdpSessionQuota;
import cn.holmes.rpt.server.utils.IpCountryFilter;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ipfilter.RuleBasedIpFilter;

import java.util.function.Consumer;

/**
 * 服务端代理端口绑定器：封装对外暴露端口的 Netty 线程组、Bootstrap 模板与 IP 过滤/UDP 配额。
 */
public final class ProxyPortBinder {

    private static final int MAX_DATAGRAM_SIZE = 65535;

    private static final int UDP_SOCKET_BUFFER_SIZE = 8 * 1024 * 1024;

    private static final ProxyPortBinder INSTANCE = new ProxyPortBinder();

    private final RuleBasedIpFilter ipFilter = new RuleBasedIpFilter(IpCountryFilter.getInstance());

    private final UdpSessionQuota udpSessionQuota = new UdpSessionQuota();

    private volatile Transport transport;

    public ProxyPortBinder() {
    }

    public static ProxyPortBinder getInstance() {
        return INSTANCE;
    }

    public ChannelFuture bindTcp(String host, int port, Consumer<ChannelPipeline> pipelineInitializer) {
        return ensureTransport().tcpTemplate.clone()
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel channel) {
                    if (ConfigHolder.getServerConfig().ipFilterEnabled()) {
                        channel.pipeline().addLast(ipFilter);
                    }
                    pipelineInitializer.accept(channel.pipeline());
                }
            })
            .bind(host, port);
    }

    public ChannelFuture bindUdp(String host, int port, Channel serverChannel, RemoteConfig remoteConfig) {
        return ensureTransport().udpTemplate.clone()
            .handler(new ChannelInitializer<DatagramChannel>() {
                @Override
                protected void initChannel(DatagramChannel channel) {
                    channel.pipeline().addLast(new UdpHandler(serverChannel, remoteConfig, udpSessionQuota));
                }
            })
            .bind(host, port);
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

        private final EventLoopGroup bossGroup = TransportFactory.newEventLoopGroup(1);

        private final EventLoopGroup workerGroup = TransportFactory.newEventLoopGroup();

        private final ServerBootstrap tcpTemplate = new ServerBootstrap()
            .group(bossGroup, workerGroup)
            .channel(TransportFactory.serverSocketChannelClass())
            .option(ChannelOption.SO_REUSEADDR, true)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childOption(ChannelOption.SO_KEEPALIVE, true);

        private final Bootstrap udpTemplate = new Bootstrap()
            .group(workerGroup)
            .channel(TransportFactory.datagramChannelClass())
            // 数据报读缓冲固定 64KB：adaptive 在满载下翻倍/收缩会导致大包间歇性截断。
            .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(MAX_DATAGRAM_SIZE))
            .option(ChannelOption.SO_RCVBUF, UDP_SOCKET_BUFFER_SIZE)
            .option(ChannelOption.SO_SNDBUF, UDP_SOCKET_BUFFER_SIZE);

        private boolean isShuttingDown() {
            return bossGroup.isShuttingDown() || bossGroup.isShutdown()
                || workerGroup.isShuttingDown() || workerGroup.isShutdown();
        }

        private void shutdown() {
            bossGroup.shutdownGracefully();
            workerGroup.shutdownGracefully();
        }
    }
}
