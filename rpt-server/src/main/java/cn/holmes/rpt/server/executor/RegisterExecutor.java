package cn.holmes.rpt.server.executor;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.config.ServerToken;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.base.utils.StringUtils;
import cn.holmes.rpt.base.utils.TransportFactory;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.UdpSessionQuota;
import cn.holmes.rpt.server.handler.Socks5Handler;
import cn.holmes.rpt.server.handler.TcpHandler;
import cn.holmes.rpt.server.handler.UdpHandler;
import cn.holmes.rpt.server.utils.IpCountryFilter;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ipfilter.RuleBasedIpFilter;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class RegisterExecutor implements MessageExecutor {

    private final Logger logger = LoggerFactory.getLogger(RegisterExecutor.class);

    private final RuleBasedIpFilter ruleBasedIpFilter = new RuleBasedIpFilter(IpCountryFilter.getInstance());

    private static volatile EventLoopGroup remoteBossGroup;

    private static volatile EventLoopGroup remoteWorkerGroup;

    private final UdpSessionQuota udpSessionQuota = new UdpSessionQuota();

    private static synchronized void ensureEventLoopGroups() {
        if (remoteBossGroup == null || remoteBossGroup.isShuttingDown() || remoteBossGroup.isShutdown()) {
            remoteBossGroup = TransportFactory.newEventLoopGroup(1);
        }
        if (remoteWorkerGroup == null || remoteWorkerGroup.isShuttingDown() || remoteWorkerGroup.isShutdown()) {
            remoteWorkerGroup = TransportFactory.newEventLoopGroup();
        }
    }

    public static synchronized void shutdown() {
        if (remoteBossGroup != null) {
            remoteBossGroup.shutdownGracefully();
            remoteBossGroup = null;
        }
        if (remoteWorkerGroup != null) {
            remoteWorkerGroup.shutdownGracefully();
            remoteWorkerGroup = null;
        }
    }

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_REGISTER;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) throws Exception {
        Meta meta = message.getMeta();
        if (Objects.isNull(meta)) {
            context.close();
            return;
        }
        Channel serverChannel = context.channel();
        if (serverChannel.attr(Server.SERVER_ID).get() != null) {
            logger.warn("[register] duplicate registration or sent on tunnel, closing {}", serverChannel.remoteAddress());
            serverChannel.close();
            return;
        }
        serverChannel.attr(Server.CLIENT_KEY).set(String.valueOf(meta.getClientKey()));

        if (!ConfigHolder.getServerConfig().authorize(meta.getClientKey())) {
            logger.info("[register] authorization failed, clientKey: {}", meta.getClientKey());
            TrafficStatsCache.recordAuthFailure();
            Message res = new Message();
            res.setType(MessageType.TYPE_AUTH);
            res.setMeta(meta.setConnection(false).setRemoteResult(Collections.singletonList("Invalid client key")));
            context.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        List<RemoteConfig> remoteConfigList = Optional.ofNullable(meta.getRemoteConfigList()).orElse(Collections.emptyList());
        Set<Integer> tcpPorts = new HashSet<>();
        Set<Integer> udpPorts = new HashSet<>();
        Set<String> domains = new HashSet<>();
        List<String> validationErrors = validateRemoteConfigs(meta.getClientKey(), remoteConfigList, tcpPorts, udpPorts, domains);
        if (!validationErrors.isEmpty()) {
            Message res = new Message();
            res.setType(MessageType.TYPE_AUTH);
            res.setMeta(meta.setConnection(false).setRemoteResult(validationErrors));
            context.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        serverChannel.attr(Server.CHANNELS).setIfAbsent(new ConcurrentHashMap<>(1024));
        List<ChannelFuture> closeFutures = preemptStaleSessions(serverChannel, meta.getClientKey(), tcpPorts, udpPorts, domains);
        if (closeFutures.isEmpty()) {
            fillRemoteResult(serverChannel, meta);
            return;
        }
        AtomicInteger pendingCloses = new AtomicInteger(closeFutures.size());
        ChannelFutureListener onOldPortClosed = ignored -> {
            if (pendingCloses.decrementAndGet() != 0) {
                return;
            }
            Runnable resume = () -> {
                if (serverChannel.isActive()) {
                    fillRemoteResult(serverChannel, meta);
                }
            };
            if (serverChannel.eventLoop().inEventLoop()) {
                resume.run();
                return;
            }
            serverChannel.eventLoop().execute(resume);
        };
        for (ChannelFuture closeFuture : closeFutures) {
            closeFuture.addListener(onOldPortClosed);
        }
    }

    private List<String> validateRemoteConfigs(String clientKey, List<RemoteConfig> remoteConfigList, Set<Integer> tcpPorts, Set<Integer> udpPorts, Set<String> domains) {
        List<String> errors = new ArrayList<>();
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        ServerToken serverToken = serverConfig.getServerToken(clientKey);
        for (RemoteConfig remoteConfig : remoteConfigList) {
            ProxyType proxyType = Optional.ofNullable(remoteConfig.getProxyType()).orElse(ProxyType.TCP);
            switch (proxyType) {
                case TCP:
                case SOCKS5:
                    int tcpPort = remoteConfig.getRemotePort();
                    if (isReservedPort(tcpPort, serverConfig)) {
                        errors.add(String.format("Invalid %s port to bind [%s]", proxyType, tcpPort));
                    } else if (serverToken == null || !serverToken.authorize(tcpPort)) {
                        errors.add(String.format("Out-of-range %s port to bind [%s]", proxyType, tcpPort));
                    } else if (!tcpPorts.add(tcpPort)) {
                        errors.add(String.format("Duplicate %s port in registration [%s]", proxyType, tcpPort));
                    }
                    break;
                case UDP:
                    int udpPort = remoteConfig.getRemotePort();
                    if (isReservedPort(udpPort, serverConfig)) {
                        errors.add(String.format("Invalid UDP port to bind [%s]", udpPort));
                    } else if (serverToken == null || !serverToken.authorize(udpPort)) {
                        errors.add(String.format("Out-of-range UDP port to bind [%s]", udpPort));
                    } else if (!udpPorts.add(udpPort)) {
                        errors.add(String.format("Duplicate UDP port in registration [%s]", udpPort));
                    }
                    break;
                case HTTP:
                    if (serverConfig.getHttpPort() == 0) {
                        errors.add("HTTP tunneling is not enabled on the server");
                    } else if (!StringUtils.hasText(remoteConfig.getDomain())) {
                        errors.add(String.format("Invalid domain to bind on server [%s]", remoteConfig.getDomain()));
                    } else if (!domains.add(remoteConfig.getDomain().toLowerCase(Locale.ROOT))) {
                        errors.add(String.format("Duplicate domain in registration [%s]", remoteConfig.getDomain()));
                    }
                    break;
                default:
                    errors.add("Unsupported proxy type");
            }
        }
        return errors;
    }

    private static boolean isReservedPort(int port, ServerConfig serverConfig) {
        return port == 0 || port == serverConfig.getServerPort() || port == serverConfig.getHttpPort() || port == serverConfig.getDashboardPort();
    }

    /**
     * 安全踢除同 clientKey 且存在端口或域名冲突的旧控制会话，避免网络闪断重连时受制于旧会话心跳超时。
     */
    private List<ChannelFuture> preemptStaleSessions(Channel currentChannel, String clientKey, Set<Integer> tcpPorts, Set<Integer> udpPorts, Set<String> domains) {
        List<ChannelFuture> closeFutures = new ArrayList<>();
        for (Channel old : ServerChannelCache.getServerChannelMap().values()) {
            if (old == currentChannel || !Objects.equals(clientKey, old.attr(Server.CLIENT_KEY).get())) {
                continue;
            }
            if (!hasOverlap(old, tcpPorts, udpPorts, domains)) {
                continue;
            }
            String oldServerId = old.id().asLongText();
            logger.info("[register] preempting stale session for clientKey: {}, old serverId: {}", clientKey, oldServerId);
            ServerChannelCache.getServerChannelMap().remove(oldServerId, old);
            TrafficStatsCache.remove(oldServerId);
            List<String> oldDomains = old.attr(Server.DOMAIN).getAndSet(null);
            if (oldDomains != null) {
                ServerChannelCache.remove(oldDomains, old);
            }
            closePortMap(old.attr(Server.TCP_PORT_CHANNEL_FUTURE).getAndSet(null), closeFutures);
            closePortMap(old.attr(Server.UDP_PORT_CHANNEL_FUTURE).getAndSet(null), closeFutures);
            old.close();
        }
        return closeFutures;
    }

    private static boolean hasOverlap(Channel old, Set<Integer> tcpPorts, Set<Integer> udpPorts, Set<String> domains) {
        Map<Integer, ChannelFuture> oldTcp = old.attr(Server.TCP_PORT_CHANNEL_FUTURE).get();
        if (oldTcp != null && !Collections.disjoint(oldTcp.keySet(), tcpPorts)) {
            return true;
        }
        Map<Integer, ChannelFuture> oldUdp = old.attr(Server.UDP_PORT_CHANNEL_FUTURE).get();
        if (oldUdp != null && !Collections.disjoint(oldUdp.keySet(), udpPorts)) {
            return true;
        }
        List<String> oldDomains = old.attr(Server.DOMAIN).get();
        return oldDomains != null && !Collections.disjoint(oldDomains, domains);
    }

    private static void closePortMap(Map<Integer, ChannelFuture> portMap, List<ChannelFuture> closeFutures) {
        if (portMap == null) {
            return;
        }
        for (ChannelFuture future : portMap.values()) {
            closeFutures.add(future.channel().close());
        }
    }

    private void fillRemoteResult(Channel serverChannel, Meta meta) {
        meta.setConnection(true).setServerId(serverChannel.id().asLongText()).setRemoteResult(new CopyOnWriteArrayList<>());
        List<RemoteConfig> remoteConfigList = Optional.ofNullable(meta.getRemoteConfigList()).orElse(Collections.emptyList());
        if (remoteConfigList.isEmpty()) {
            completeRegistration(serverChannel, meta);
            return;
        }
        RegistrationTask registration = new RegistrationTask(serverChannel, meta, remoteConfigList.size());
        for (RemoteConfig remoteConfig : remoteConfigList) {
            ProxyType proxyType = Optional.ofNullable(remoteConfig.getProxyType()).orElse(ProxyType.TCP);
            switch (proxyType) {
                case TCP:
                    serverChannel.attr(Server.TCP_PORT_CHANNEL_FUTURE).setIfAbsent(new ConcurrentHashMap<>());
                    registerTcp(serverChannel, meta, remoteConfig, registration);
                    break;
                case HTTP:
                    serverChannel.attr(Server.DOMAIN).setIfAbsent(new CopyOnWriteArrayList<>());
                    registerHttp(serverChannel, meta, remoteConfig, registration);
                    break;
                case UDP:
                    serverChannel.attr(Server.UDP_PORT_CHANNEL_FUTURE).setIfAbsent(new ConcurrentHashMap<>());
                    registerUdp(serverChannel, meta, remoteConfig, registration);
                    break;
                case SOCKS5:
                    serverChannel.attr(Server.TCP_PORT_CHANNEL_FUTURE).setIfAbsent(new ConcurrentHashMap<>());
                    registerSocks5(serverChannel, meta, remoteConfig, registration);
                    break;
                default:
                    meta.setConnection(false).addRemoteResult("Unsupported proxy type");
                    registration.completeOne();
            }
        }
    }

    private void completeRegistration(Channel serverChannel, Meta meta) {
        if (!serverChannel.isActive()) {
            return;
        }
        if (meta.isConnection()) {
            logger.info("[register] authorization succeeded, clientKey: {}", meta.getClientKey());
            ServerChannelCache.getServerChannelMap().put(serverChannel.id().asLongText(), serverChannel);
            serverChannel.attr(Server.SERVER_ID).set(serverChannel.id().asLongText());
            serverChannel.attr(Server.CHANNELS).setIfAbsent(new ConcurrentHashMap<>(1024));
            serverChannel.attr(Server.CONNECT_TIME).set(System.currentTimeMillis());
            TrafficStatsCache.registerClient(serverChannel.id().asLongText(), meta.getRemoteConfigList());
        }
        Message res = new Message();
        res.setType(MessageType.TYPE_AUTH);
        res.setMeta(meta);
        ChannelFuture channelFuture = serverChannel.writeAndFlush(res);
        if (!meta.isConnection()) {
            channelFuture.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private void registerHttp(Channel serverChannel, Meta meta, RemoteConfig remoteConfig, RegistrationTask registration) {
        if (ConfigHolder.getServerConfig().getHttpPort() == 0) {
            meta.setConnection(false).addRemoteResult("HTTP tunneling is not enabled on the server");
            registration.completeOne();
            return;
        }
        if (!StringUtils.hasText(remoteConfig.getDomain())) {
            meta.setConnection(false).addRemoteResult(String.format("Invalid domain to bind on server [%s]", remoteConfig.getDomain()));
            registration.completeOne();
            return;
        }
        logger.info("[register] binding domain [{}]", remoteConfig.getDomain());
        // 域名不区分大小写
        ServerChannelCache.getServerDomainChannelMap().compute(remoteConfig.getDomain().toLowerCase(Locale.ROOT), (domain, channel) -> {
            if (channel != null) {
                meta.setConnection(false).addRemoteResult(String.format("Domain [%s] is already bound on server", domain));
                return channel;
            }
            serverChannel.attr(Server.DOMAIN).get().add(domain);
            if (StringUtils.hasText(remoteConfig.getToken())) {
                ServerChannelCache.getServerDomainToken().put(domain, remoteConfig.getToken());
            }
            meta.addRemoteResult(String.format("Domain [%s] bound on server", domain));
            return serverChannel;
        });
        registration.completeOne();
    }

    private void registerTcp(Channel serverChannel, Meta meta, RemoteConfig remoteConfig, RegistrationTask registration) {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        long idleTimeout = serverConfig != null ? serverConfig.getTcpIdleTimeout() : 600;
        bindTcpPort(serverChannel, meta, remoteConfig, registration, ProxyType.TCP, pipeline -> {
            pipeline.addLast(new IdleStateHandler(0, 0, idleTimeout, TimeUnit.SECONDS));
            pipeline.addLast(new TcpHandler(serverChannel, remoteConfig));
        });
    }

    private void registerSocks5(Channel serverChannel, Meta meta, RemoteConfig remoteConfig, RegistrationTask registration) {
        bindTcpPort(serverChannel, meta, remoteConfig, registration, ProxyType.SOCKS5, pipeline -> pipeline.addLast(new Socks5Handler(serverChannel, remoteConfig)));
    }

    private void bindTcpPort(Channel serverChannel, Meta meta, RemoteConfig remoteConfig, RegistrationTask registration, ProxyType proxyType, Consumer<ChannelPipeline> pipelineInitializer) {
        if (remoteConfig.getRemotePort() == 0 || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getServerPort() || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getHttpPort() || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getDashboardPort()) {
            meta.setConnection(false).addRemoteResult(String.format("Invalid %s port to bind [%s]", proxyType, remoteConfig.getRemotePort()));
            registration.completeOne();
            return;
        }
        ServerToken serverToken = ConfigHolder.getServerConfig().getServerToken(meta.getClientKey());
        if (!serverToken.authorize(remoteConfig.getRemotePort())) {
            meta.setConnection(false).addRemoteResult(String.format("Out-of-range %s port to bind [%s]", proxyType, remoteConfig.getRemotePort()));
            registration.completeOne();
            return;
        }
        ensureEventLoopGroups();
        ServerBootstrap remoteBootstrap = new ServerBootstrap();
        // 允许端口复用，解决快速重连时端口未释放的问题
        remoteBootstrap.group(remoteBossGroup, remoteWorkerGroup).channel(TransportFactory.serverSocketChannelClass()).option(ChannelOption.SO_REUSEADDR, true).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {
            @Override
            public void initChannel(SocketChannel channel) throws Exception {
                if (ConfigHolder.getServerConfig().ipFilterEnabled()) {
                    channel.pipeline().addLast(ruleBasedIpFilter);
                }
                pipelineInitializer.accept(channel.pipeline());
            }
        });

        logger.info("[register] binding {} port [{}]", proxyType, remoteConfig.getRemotePort());
        Map<Integer, ChannelFuture> portMap = serverChannel.attr(Server.TCP_PORT_CHANNEL_FUTURE).get();
        remoteBootstrap.bind(ConfigHolder.getServerConfig().getServerIp(), remoteConfig.getRemotePort()).addListener((ChannelFutureListener) channelFuture -> registration.completeBind(channelFuture, remoteConfig, proxyType, portMap));
    }

    private void registerUdp(Channel serverChannel, Meta meta, RemoteConfig remoteConfig, RegistrationTask registration) {
        if (remoteConfig.getRemotePort() == 0 || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getServerPort() || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getHttpPort() || remoteConfig.getRemotePort() == ConfigHolder.getServerConfig().getDashboardPort()) {
            meta.setConnection(false).addRemoteResult(String.format("Invalid UDP port to bind [%s]", remoteConfig.getRemotePort()));
            registration.completeOne();
            return;
        }
        ServerToken serverToken = ConfigHolder.getServerConfig().getServerToken(meta.getClientKey());
        if (!serverToken.authorize(remoteConfig.getRemotePort())) {
            meta.setConnection(false).addRemoteResult(String.format("Out-of-range UDP port to bind [%s]", remoteConfig.getRemotePort()));
            registration.completeOne();
            return;
        }
        ensureEventLoopGroups();
        Bootstrap udpBootstrap = new Bootstrap();
        udpBootstrap.group(remoteWorkerGroup).channel(TransportFactory.datagramChannelClass())
            // 数据报读缓冲固定 64KB：adaptive 在满载下翻倍/收缩会导致大包间歇性截断
            .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65535)).option(ChannelOption.SO_RCVBUF, 8 * 1024 * 1024).option(ChannelOption.SO_SNDBUF, 8 * 1024 * 1024).handler(new ChannelInitializer<DatagramChannel>() {
                @Override
                protected void initChannel(DatagramChannel channel) throws Exception {
                    channel.pipeline().addLast(new UdpHandler(serverChannel, remoteConfig, udpSessionQuota));
                }
            });

        logger.info("[register] binding UDP port [{}]", remoteConfig.getRemotePort());
        Map<Integer, ChannelFuture> portMap = serverChannel.attr(Server.UDP_PORT_CHANNEL_FUTURE).get();
        udpBootstrap.bind(ConfigHolder.getServerConfig().getServerIp(), remoteConfig.getRemotePort()).addListener((ChannelFutureListener) channelFuture -> registration.completeBind(channelFuture, remoteConfig, ProxyType.UDP, portMap));
    }

    /**
     * 单次注册的状态只在控制通道eventLoop上访问，bind回调统一切回该线程，避免超时与迟到回调竞争。
     */
    private class RegistrationTask {

        private final Channel serverChannel;

        private final Meta meta;

        private final ScheduledFuture<?> timeoutFuture;

        private int remaining;

        private boolean finished;

        private RegistrationTask(Channel serverChannel, Meta meta, int remaining) {
            this.serverChannel = serverChannel;
            this.meta = meta;
            this.remaining = remaining;
            this.timeoutFuture = serverChannel.eventLoop().schedule(this::timeout, 3, TimeUnit.SECONDS);
        }

        private void completeOne() {
            if (finished) {
                return;
            }
            if (--remaining == 0) {
                finish();
            }
        }

        private void completeBind(ChannelFuture channelFuture, RemoteConfig remoteConfig, ProxyType proxyType, Map<Integer, ChannelFuture> portMap) {
            Runnable completion = () -> {
                if (finished || !serverChannel.isActive()) {
                    channelFuture.channel().close();
                    return;
                }
                if (channelFuture.isSuccess()) {
                    portMap.put(remoteConfig.getRemotePort(), channelFuture);
                    meta.addRemoteResult(String.format("%s port [%s] bound on server", proxyType, remoteConfig.getRemotePort()));
                } else {
                    logger.info("[register] failed to bind {} port [{}]: {}", proxyType, remoteConfig.getRemotePort(), channelFuture.cause().getMessage());
                    meta.setConnection(false).addRemoteResult(String.format("Failed to bind %s port [%s] on server: %s", proxyType, remoteConfig.getRemotePort(), channelFuture.cause().getMessage()));
                }
                completeOne();
            };
            if (serverChannel.eventLoop().inEventLoop()) {
                completion.run();
                return;
            }
            try {
                serverChannel.eventLoop().execute(completion);
            } catch (RejectedExecutionException e) {
                channelFuture.channel().close();
            }
        }

        private void timeout() {
            if (finished) {
                return;
            }
            logger.info("[register] timed out waiting for registration, clientKey: {}", meta.getClientKey());
            meta.setConnection(false).addRemoteResult("Server timed out processing the registration request");
            finish();
        }

        private void finish() {
            finished = true;
            timeoutFuture.cancel(false);
            completeRegistration(serverChannel, meta);
        }
    }
}
