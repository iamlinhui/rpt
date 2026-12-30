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
import cn.holmes.rpt.server.handler.Socks5Handler;
import cn.holmes.rpt.server.handler.TcpHandler;
import cn.holmes.rpt.server.handler.UdpHandler;
import cn.holmes.rpt.server.session.UdpSessionQuota;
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

    private static final long REGISTRATION_TIMEOUT_SECONDS = 3;

    private static final int MAX_DATAGRAM_SIZE = 65535;

    private static final int UDP_SOCKET_BUFFER_SIZE = 8 * 1024 * 1024;

    private final Logger logger = LoggerFactory.getLogger(RegisterExecutor.class);

    private final RuleBasedIpFilter ruleBasedIpFilter = new RuleBasedIpFilter(true, IpCountryFilter.getInstance());

    private EventLoopGroup remoteBossGroup;

    private EventLoopGroup remoteWorkerGroup;

    private final UdpSessionQuota udpSessionQuota = new UdpSessionQuota();

    private synchronized void ensureEventLoopGroups() {
        if (remoteBossGroup == null || remoteBossGroup.isShuttingDown() || remoteBossGroup.isShutdown()) {
            remoteBossGroup = TransportFactory.newEventLoopGroup(1);
        }
        if (remoteWorkerGroup == null || remoteWorkerGroup.isShuttingDown() || remoteWorkerGroup.isShutdown()) {
            remoteWorkerGroup = TransportFactory.newEventLoopGroup();
        }
    }

    public synchronized void shutdown() {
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
            rejectRegistration(context, meta, Collections.singletonList("Invalid client key"));
            return;
        }

        List<RemoteConfig> remoteConfigs = remoteConfigs(meta);
        RegistrationPlan plan = validateRemoteConfigs(meta.getClientKey(), remoteConfigs);
        if (plan.hasErrors()) {
            rejectRegistration(context, meta, plan.errors);
            return;
        }

        serverChannel.attr(Server.CHANNELS).setIfAbsent(new ConcurrentHashMap<>(1024));
        List<ChannelFuture> closeFutures = preemptStaleSessions(serverChannel, meta.getClientKey(), plan);
        if (closeFutures.isEmpty()) {
            startRegistration(serverChannel, meta);
            return;
        }
        awaitStaleSessionClose(serverChannel, meta, closeFutures);
    }

    private void rejectRegistration(ChannelHandlerContext context, Meta meta, List<String> errors) {
        Message response = new Message();
        response.setType(MessageType.TYPE_AUTH);
        response.setMeta(meta.setConnection(false).setRemoteResult(errors));
        context.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    private void awaitStaleSessionClose(Channel serverChannel, Meta meta, List<ChannelFuture> closeFutures) {
        AtomicInteger pendingCloses = new AtomicInteger(closeFutures.size());
        ChannelFutureListener onOldPortClosed = ignored -> {
            if (pendingCloses.decrementAndGet() != 0) {
                return;
            }
            Runnable resume = () -> {
                if (serverChannel.isActive()) {
                    startRegistration(serverChannel, meta);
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

    private RegistrationPlan validateRemoteConfigs(String clientKey, List<RemoteConfig> remoteConfigs) {
        RegistrationPlan plan = new RegistrationPlan();
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        ServerToken serverToken = serverConfig.getServerToken(clientKey);
        for (RemoteConfig remoteConfig : remoteConfigs) {
            String error = validateRemoteConfig(remoteConfig, serverConfig, serverToken, plan);
            if (error != null) {
                plan.errors.add(error);
            }
        }
        return plan;
    }

    private String validateRemoteConfig(RemoteConfig remoteConfig, ServerConfig serverConfig, ServerToken serverToken, RegistrationPlan plan) {
        if (remoteConfig == null) {
            return "Invalid remote config";
        }
        ProxyType proxyType = proxyType(remoteConfig);
        switch (proxyType) {
            case TCP:
            case SOCKS5:
                return validatePort(remoteConfig.getRemotePort(), proxyType, serverConfig, serverToken, plan.tcpPorts);
            case UDP:
                return validatePort(remoteConfig.getRemotePort(), proxyType, serverConfig, serverToken, plan.udpPorts);
            case HTTP:
                return validateDomain(remoteConfig, serverConfig, plan.domains);
            default:
                return "Unsupported proxy type";
        }
    }

    private String validatePort(int port, ProxyType proxyType, ServerConfig serverConfig, ServerToken serverToken, Set<Integer> registeredPorts) {
        if (isReservedPort(port, serverConfig)) {
            return String.format("Invalid %s port to bind [%s]", proxyType, port);
        }
        if (serverToken == null || !serverToken.authorize(port)) {
            return String.format("Out-of-range %s port to bind [%s]", proxyType, port);
        }
        if (!registeredPorts.add(port)) {
            return String.format("Duplicate %s port in registration [%s]", proxyType, port);
        }
        return null;
    }

    private String validateDomain(RemoteConfig remoteConfig, ServerConfig serverConfig, Set<String> registeredDomains) {
        if (serverConfig.getHttpPort() == 0) {
            return "HTTP tunneling is not enabled on the server";
        }
        if (!StringUtils.hasText(remoteConfig.getDomain())) {
            return String.format("Invalid domain to bind on server [%s]", remoteConfig.getDomain());
        }
        if (!registeredDomains.add(normalizeDomain(remoteConfig.getDomain()))) {
            return String.format("Duplicate domain in registration [%s]", remoteConfig.getDomain());
        }
        return null;
    }

    private boolean isReservedPort(int port, ServerConfig serverConfig) {
        return port == 0 || port == serverConfig.getServerPort() || port == serverConfig.getHttpPort() || port == serverConfig.getDashboardPort();
    }

    private ProxyType proxyType(RemoteConfig remoteConfig) {
        return Optional.ofNullable(remoteConfig.getProxyType()).orElse(ProxyType.TCP);
    }

    private String normalizeDomain(String domain) {
        return domain.toLowerCase(Locale.ROOT);
    }

    private List<RemoteConfig> remoteConfigs(Meta meta) {
        return Optional.ofNullable(meta.getRemoteConfigList()).orElse(Collections.emptyList());
    }

    /**
     * 安全踢除同 clientKey 且存在端口或域名冲突的旧控制会话，避免网络闪断重连时受制于旧会话心跳超时。
     */
    private List<ChannelFuture> preemptStaleSessions(Channel currentChannel, String clientKey, RegistrationPlan plan) {
        List<ChannelFuture> closeFutures = new ArrayList<>();
        for (Channel old : ServerChannelCache.getServerChannelMap().values()) {
            if (old == currentChannel || !Objects.equals(clientKey, old.attr(Server.CLIENT_KEY).get())) {
                continue;
            }
            if (!hasOverlap(old, plan)) {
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

    private boolean hasOverlap(Channel old, RegistrationPlan plan) {
        Map<Integer, ChannelFuture> oldTcp = old.attr(Server.TCP_PORT_CHANNEL_FUTURE).get();
        if (oldTcp != null && !Collections.disjoint(oldTcp.keySet(), plan.tcpPorts)) {
            return true;
        }
        Map<Integer, ChannelFuture> oldUdp = old.attr(Server.UDP_PORT_CHANNEL_FUTURE).get();
        if (oldUdp != null && !Collections.disjoint(oldUdp.keySet(), plan.udpPorts)) {
            return true;
        }
        List<String> oldDomains = old.attr(Server.DOMAIN).get();
        return oldDomains != null && !Collections.disjoint(oldDomains, plan.domains);
    }

    private void closePortMap(Map<Integer, ChannelFuture> portMap, List<ChannelFuture> closeFutures) {
        if (portMap == null) {
            return;
        }
        for (ChannelFuture future : portMap.values()) {
            closeFutures.add(future.channel().close());
        }
    }

    private void startRegistration(Channel serverChannel, Meta meta) {
        new RegistrationTask(serverChannel, meta).start();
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
        Message response = new Message();
        response.setType(MessageType.TYPE_AUTH);
        response.setMeta(meta);
        ChannelFuture channelFuture = serverChannel.writeAndFlush(response);
        if (!meta.isConnection()) {
            channelFuture.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private void registerHttp(RegistrationTask registration, RemoteConfig remoteConfig) {
        Channel serverChannel = registration.serverChannel;
        serverChannel.attr(Server.DOMAIN).setIfAbsent(new CopyOnWriteArrayList<>());
        String domain = normalizeDomain(remoteConfig.getDomain());
        logger.info("[register] binding domain [{}]", domain);
        // 域名不区分大小写；compute 原子完成冲突检查和绑定。
        ServerChannelCache.getServerDomainChannelMap().compute(domain, (key, channel) -> {
            if (channel != null) {
                registration.meta.setConnection(false).addRemoteResult(String.format("Domain [%s] is already bound on server", key));
                return channel;
            }
            serverChannel.attr(Server.DOMAIN).get().add(key);
            if (StringUtils.hasText(remoteConfig.getToken())) {
                ServerChannelCache.getServerDomainToken().put(key, remoteConfig.getToken());
            }
            registration.meta.addRemoteResult(String.format("Domain [%s] bound on server", key));
            return serverChannel;
        });
        registration.completeOne();
    }

    private void registerTcp(RegistrationTask registration, RemoteConfig remoteConfig) {
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        long idleTimeout = serverConfig != null ? serverConfig.getTcpIdleTimeout() : 600;
        bindTcpPort(registration, remoteConfig, ProxyType.TCP, pipeline -> {
            pipeline.addLast(new IdleStateHandler(0, 0, idleTimeout, TimeUnit.SECONDS));
            pipeline.addLast(new TcpHandler(registration.serverChannel, remoteConfig));
        });
    }

    private void registerSocks5(RegistrationTask registration, RemoteConfig remoteConfig) {
        bindTcpPort(registration, remoteConfig, ProxyType.SOCKS5, pipeline -> pipeline.addLast(new Socks5Handler(registration.serverChannel, remoteConfig)));
    }

    private void bindTcpPort(RegistrationTask registration, RemoteConfig remoteConfig, ProxyType proxyType, Consumer<ChannelPipeline> pipelineInitializer) {
        Channel serverChannel = registration.serverChannel;
        serverChannel.attr(Server.TCP_PORT_CHANNEL_FUTURE).setIfAbsent(new ConcurrentHashMap<>());
        ensureEventLoopGroups();

        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        ServerBootstrap remoteBootstrap = new ServerBootstrap();
        // 允许端口复用，解决快速重连时端口未释放的问题。
        remoteBootstrap.group(remoteBossGroup, remoteWorkerGroup).channel(TransportFactory.serverSocketChannelClass()).option(ChannelOption.SO_REUSEADDR, true).childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true).childHandler(new ChannelInitializer<SocketChannel>() {
            @Override
            public void initChannel(SocketChannel channel) {
                if (ConfigHolder.getServerConfig().ipFilterEnabled()) {
                    channel.pipeline().addLast(ruleBasedIpFilter);
                }
                pipelineInitializer.accept(channel.pipeline());
            }
        });

        logger.info("[register] binding {} port [{}]", proxyType, remoteConfig.getRemotePort());
        Map<Integer, ChannelFuture> portMap = serverChannel.attr(Server.TCP_PORT_CHANNEL_FUTURE).get();
        remoteBootstrap.bind(serverConfig.getServerIp(), remoteConfig.getRemotePort()).addListener((ChannelFutureListener) future -> registration.completeBind(future, remoteConfig, proxyType, portMap));
    }

    private void registerUdp(RegistrationTask registration, RemoteConfig remoteConfig) {
        Channel serverChannel = registration.serverChannel;
        serverChannel.attr(Server.UDP_PORT_CHANNEL_FUTURE).setIfAbsent(new ConcurrentHashMap<>());
        ensureEventLoopGroups();

        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        Bootstrap udpBootstrap = new Bootstrap();
        udpBootstrap.group(remoteWorkerGroup).channel(TransportFactory.datagramChannelClass())
            // 数据报读缓冲固定 64KB：adaptive 在满载下翻倍/收缩会导致大包间歇性截断。
            .option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(MAX_DATAGRAM_SIZE)).option(ChannelOption.SO_RCVBUF, UDP_SOCKET_BUFFER_SIZE).option(ChannelOption.SO_SNDBUF, UDP_SOCKET_BUFFER_SIZE).handler(new ChannelInitializer<DatagramChannel>() {
                @Override
                protected void initChannel(DatagramChannel channel) {
                    channel.pipeline().addLast(new UdpHandler(serverChannel, remoteConfig, udpSessionQuota));
                }
            });

        logger.info("[register] binding UDP port [{}]", remoteConfig.getRemotePort());
        Map<Integer, ChannelFuture> portMap = serverChannel.attr(Server.UDP_PORT_CHANNEL_FUTURE).get();
        udpBootstrap.bind(serverConfig.getServerIp(), remoteConfig.getRemotePort()).addListener((ChannelFutureListener) future -> registration.completeBind(future, remoteConfig, ProxyType.UDP, portMap));
    }

    /**
     * 单次注册的状态只在控制通道 eventLoop 上访问，bind 回调统一切回该线程，避免超时与迟到回调竞争。
     */
    private class RegistrationTask {

        private final Channel serverChannel;

        private final Meta meta;

        private final List<RemoteConfig> remoteConfigs;

        private final ScheduledFuture<?> timeoutFuture;

        private int remaining;

        private boolean finished;

        private RegistrationTask(Channel serverChannel, Meta meta) {
            this.serverChannel = serverChannel;
            this.meta = meta;
            this.remoteConfigs = new ArrayList<>(remoteConfigs(meta));
            this.remaining = remoteConfigs.size();
            meta.setConnection(true).setServerId(serverChannel.id().asLongText()).setRemoteResult(new ArrayList<>(remaining));
            this.timeoutFuture = serverChannel.eventLoop().schedule(this::timeout, REGISTRATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        private void start() {
            if (remoteConfigs.isEmpty()) {
                finish();
                return;
            }
            for (RemoteConfig remoteConfig : remoteConfigs) {
                register(remoteConfig);
            }
        }

        private void register(RemoteConfig remoteConfig) {
            ProxyType proxyType = proxyType(remoteConfig);
            try {
                switch (proxyType) {
                    case TCP:
                        registerTcp(this, remoteConfig);
                        break;
                    case HTTP:
                        registerHttp(this, remoteConfig);
                        break;
                    case UDP:
                        registerUdp(this, remoteConfig);
                        break;
                    case SOCKS5:
                        registerSocks5(this, remoteConfig);
                        break;
                    default:
                        fail("Unsupported proxy type");
                }
            } catch (Exception e) {
                logger.warn("[register] failed to register proxy type {}", proxyType, e);
                fail(String.format("Failed to register %s: %s", proxyType, e.getMessage()));
            }
        }

        private void fail(String error) {
            meta.setConnection(false).addRemoteResult(error);
            completeOne();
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
            if (finished) {
                return;
            }
            finished = true;
            timeoutFuture.cancel(false);
            completeRegistration(serverChannel, meta);
        }
    }

    /**
     * 校验结果同时作为旧会话冲突查询条件，避免校验通过后再重建端口和域名集合。
     */
    private static class RegistrationPlan {

        private final List<String> errors = new ArrayList<>();

        private final Set<Integer> tcpPorts = new HashSet<>();

        private final Set<Integer> udpPorts = new HashSet<>();

        private final Set<String> domains = new HashSet<>();

        private boolean hasErrors() {
            return !errors.isEmpty();
        }
    }
}
