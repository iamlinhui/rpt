package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.base.protocol.Endpoint;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.ServerSessions;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.handler.timeout.ReadTimeoutHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * SOCKS5 握手与目标建连处理器：
 * 收到客户端 TYPE_CONNECTED ACK 后再回复 SUCCESS 并交接给 TcpHandler。
 */
public class Socks5Handler extends SimpleChannelInboundHandler<Socks5Message> {

    private static final Logger logger = LoggerFactory.getLogger(Socks5Handler.class);

    private static final String NAME_TIMEOUT = "socksTimeout";
    private static final String NAME_IDLE = "socksIdle";
    private static final String NAME_INIT_DECODER = "socksInitDecoder";
    private static final String NAME_AUTH_DECODER = "socksAuthDecoder";
    private static final String NAME_CMD_DECODER = "socksCmdDecoder";
    private static final String NAME_ENCODER = "socksMessageEncoder";

    private enum Stage {
        HANDSHAKING, CONNECTING, RESPONDING, HANDED_OFF, CLOSED
    }

    private final Channel serverChannel;
    private final RemoteConfig remoteConfig;
    private final boolean requireAuth;
    private ScheduledFuture<?> connectTimeoutFuture;
    private Stage stage = Stage.HANDSHAKING;

    public Socks5Handler(Channel serverChannel, RemoteConfig remoteConfig) {
        this.serverChannel = serverChannel;
        this.remoteConfig = remoteConfig;
        this.requireAuth = remoteConfig != null && remoteConfig.getToken() != null && !remoteConfig.getToken().isEmpty();
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.pipeline().addBefore(ctx.name(), NAME_TIMEOUT, new ReadTimeoutHandler(10, TimeUnit.SECONDS));
        ctx.pipeline().addBefore(ctx.name(), NAME_INIT_DECODER, new Socks5InitialRequestDecoder());
        ctx.pipeline().addBefore(ctx.name(), NAME_ENCODER, Socks5ServerEncoder.DEFAULT);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Socks5Message msg) {
        if (msg instanceof Socks5InitialRequest) {
            handleInit(ctx, (Socks5InitialRequest) msg);
        } else if (msg instanceof Socks5PasswordAuthRequest) {
            handleAuth(ctx, (Socks5PasswordAuthRequest) msg);
        } else if (msg instanceof Socks5CommandRequest) {
            handleCmd(ctx, (Socks5CommandRequest) msg);
        } else {
            ctx.close();
        }
    }

    private void handleInit(ChannelHandlerContext ctx, Socks5InitialRequest req) {
        Socks5AuthMethod method = requireAuth ? Socks5AuthMethod.PASSWORD : Socks5AuthMethod.NO_AUTH;
        if (!req.authMethods().contains(method)) {
            logger.info("[socks5] client did not offer {} auth, remote={}", method, ctx.channel().remoteAddress());
            failAndClose(ctx, new DefaultSocks5InitialResponse(Socks5AuthMethod.UNACCEPTED));
            return;
        }
        ctx.writeAndFlush(new DefaultSocks5InitialResponse(method));
        if (requireAuth) {
            ctx.pipeline().replace(NAME_INIT_DECODER, NAME_AUTH_DECODER, new Socks5PasswordAuthRequestDecoder());
        } else {
            ctx.pipeline().replace(NAME_INIT_DECODER, NAME_CMD_DECODER, new Socks5CommandRequestDecoder());
        }
    }

    private void handleAuth(ChannelHandlerContext ctx, Socks5PasswordAuthRequest req) {
        if (!checkCredential(req.username(), req.password())) {
            logger.info("[socks5] username/password authentication failed, user={}, remote={}", req.username(), ctx.channel().remoteAddress());
            failAndClose(ctx, new DefaultSocks5PasswordAuthResponse(Socks5PasswordAuthStatus.FAILURE));
            return;
        }
        ctx.writeAndFlush(new DefaultSocks5PasswordAuthResponse(Socks5PasswordAuthStatus.SUCCESS));
        ctx.pipeline().replace(NAME_AUTH_DECODER, NAME_CMD_DECODER, new Socks5CommandRequestDecoder());
    }

    private void handleCmd(ChannelHandlerContext ctx, Socks5CommandRequest req) {
        if (req.type() != Socks5CommandType.CONNECT) {
            logger.info("[socks5] unsupported command {}, remote={}", req.type(), ctx.channel().remoteAddress());
            failAndClose(ctx, new DefaultSocks5CommandResponse(Socks5CommandStatus.COMMAND_UNSUPPORTED, Socks5AddressType.IPv4));
            return;
        }
        String host = req.dstAddr();
        int port = req.dstPort();
        if (host == null || host.isEmpty() || port <= 0 || port > 65535) {
            logger.info("[socks5] invalid target host={} port={}, remote={}", host, port, ctx.channel().remoteAddress());
            failAndClose(ctx, new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4));
            return;
        }
        Map<String, Channel> channels = serverChannel.attr(Server.CHANNELS).get();
        if (channels == null || !serverChannel.isActive()) {
            failAndClose(ctx, new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE, Socks5AddressType.IPv4));
            return;
        }
        stage = Stage.CONNECTING;
        String channelId = ctx.channel().id().asLongText();
        ctx.channel().config().setAutoRead(false);
        ctx.channel().attr(Server.DYNAMIC_TARGET).set(new Endpoint(host, port));
        ctx.channel().attr(Server.PROXY_TYPE).set(ProxyType.SOCKS5);
        ctx.channel().attr(Server.CHANNEL_ID).set(channelId);
        ctx.channel().attr(Server.SERVER_ID).set(serverChannel.id().asLongText());
        ctx.channel().attr(Server.RULE_KEY).set(TrafficStatsCache.ruleKey(ProxyType.SOCKS5, remoteConfig != null ? remoteConfig.getRemotePort() : 0, null));
        channels.put(channelId, ctx.channel());

        RemoteConfig targetConfig = new RemoteConfig();
        targetConfig.setProxyType(ProxyType.SOCKS5);
        targetConfig.setRemotePort(remoteConfig != null ? remoteConfig.getRemotePort() : 0);
        targetConfig.setLocalIp(host);
        targetConfig.setLocalPort(port);

        Meta meta = new Meta(channelId, targetConfig).setServerId(serverChannel.id().asLongText());
        serverChannel.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, meta, Unpooled.EMPTY_BUFFER));
        logger.debug("[socks5] requested target connect, target={}:{}", host, port);

        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        long connectTimeout = serverConfig != null ? serverConfig.getTcpConnectTimeout() : 10;
        connectTimeoutFuture = ctx.channel().eventLoop().schedule(() -> {
            if (ctx.channel().isOpen()) {
                logger.debug("[socks5] target connect timed out, target={}:{}, remote={}", host, port, ctx.channel().remoteAddress());
                failCommand(ctx, Socks5CommandStatus.TTL_EXPIRED);
            }
        }, connectTimeout, TimeUnit.SECONDS);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof ChannelEvent && ((ChannelEvent) evt).getMessageType() == MessageType.TYPE_DISCONNECTED) {
            failCommand(ctx, Socks5CommandStatus.FAILURE);
            return;
        }
        if (Objects.equals(ProxyType.SOCKS5, evt)) {
            onTargetConnected(ctx);
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    private void onTargetConnected(ChannelHandlerContext ctx) {
        cancelConnectTimeout();
        if (stage != Stage.CONNECTING) {
            return;
        }
        stage = Stage.RESPONDING;
        Channel tunnel = ctx.channel().attr(Server.PROXY).get();
        ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS, Socks5AddressType.IPv4))
                .addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        ctx.close();
                        return;
                    }
                    handoffToTcp(ctx, tunnel);
                });
    }

    private void handoffToTcp(ChannelHandlerContext ctx, Channel tunnel) {
        if (stage != Stage.RESPONDING) {
            return;
        }
        stage = Stage.HANDED_OFF;
        ctx.channel().attr(Server.PROXY_TYPE).set(ProxyType.TCP);
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        long idleTimeout = serverConfig != null ? serverConfig.getTcpIdleTimeout() : 600;
        ChannelPipeline pipeline = ctx.pipeline();
        pipeline.addLast(new TcpHandler(serverChannel, remoteConfig, true));
        removeIfPresent(pipeline, NAME_CMD_DECODER);
        removeIfPresent(pipeline, NAME_ENCODER);
        if (pipeline.get(NAME_TIMEOUT) != null) {
            pipeline.replace(NAME_TIMEOUT, NAME_IDLE, new IdleStateHandler(0, 0, idleTimeout, TimeUnit.SECONDS));
        }
        if (pipeline.context(this) != null) {
            pipeline.remove(this);
        }
        ServerSessions.resumeReadIfAllowed(ctx.channel(), tunnel);
    }

    private void failCommand(ChannelHandlerContext ctx, Socks5CommandStatus status) {
        cancelConnectTimeout();
        if (stage != Stage.CONNECTING) {
            return;
        }
        stage = Stage.CLOSED;
        TrafficStatsCache.recordConnectFailure();
        ServerSessions.unbind(ctx.channel(), serverChannel, ctx.channel().id().asLongText());
        failAndClose(ctx, new DefaultSocks5CommandResponse(status, Socks5AddressType.IPv4));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cancelConnectTimeout();
        if (stage == Stage.CONNECTING || stage == Stage.RESPONDING) {
            stage = Stage.CLOSED;
            ServerSessions.unbind(ctx.channel(), serverChannel, ctx.channel().id().asLongText());
        }
        super.channelInactive(ctx);
    }

    private void cancelConnectTimeout() {
        if (connectTimeoutFuture != null) {
            connectTimeoutFuture.cancel(false);
            connectTimeoutFuture = null;
        }
    }

    private static void removeIfPresent(ChannelPipeline pipeline, String name) {
        if (pipeline.get(name) != null) {
            pipeline.remove(name);
        }
    }

    private void failAndClose(ChannelHandlerContext ctx, Socks5Message resp) {
        stage = Stage.CLOSED;
        ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
    }

    private boolean checkCredential(String user, String pass) {
        String token = remoteConfig != null ? remoteConfig.getToken() : null;
        if (token == null || user == null || pass == null) {
            return false;
        }
        int colon = token.indexOf(':');
        if (colon <= 0 || colon == token.length() - 1) {
            return false;
        }
        return MessageDigest.isEqual(token.substring(0, colon).getBytes(StandardCharsets.UTF_8), user.getBytes(StandardCharsets.UTF_8))
                && MessageDigest.isEqual(token.substring(colon + 1).getBytes(StandardCharsets.UTF_8), pass.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (cause instanceof ReadTimeoutException) {
            logger.info("[socks5] handshake timed out, closing, remote={}", ctx.channel().remoteAddress());
        } else {
            logger.info("[socks5] handshake error, remote={}, {}", ctx.channel().remoteAddress(), cause.getMessage());
        }
        ctx.close();
    }
}
