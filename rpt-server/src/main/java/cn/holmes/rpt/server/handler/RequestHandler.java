package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.base.utils.StringUtils;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.coder.HttpEncoder;
import cn.holmes.rpt.server.session.ServerSessions;
import cn.holmes.rpt.server.utils.AuthGuard;
import cn.holmes.rpt.server.utils.FullHttpHelper;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.*;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.EmptyArrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * HTTP 反向代理入口处理器：
 * 1. 入站常驻 HttpRequestDecoder 流式解码，支持 Keep-Alive 与任意大小请求体转发；
 * 2. 出站统一为原始 ByteBuf，支持本地响应（首页/AuthGuard）与后端响应零冲突共处；
 * 3. 后端代理会话 ID（sessionId）与前端连接解耦，支持同一连接池跨域名复用并重新走 Host 路由与鉴权；
 * 4. 仅在协议升级（Upgrade）时移除 HttpRequestDecoder 切为纯 ByteBuf 透传。
 */
public class RequestHandler extends ChannelInboundHandlerAdapter {

    private static final Logger logger = LoggerFactory.getLogger(RequestHandler.class);

    private final HttpEncoder.RequestEncoder requestEncoder = new HttpEncoder.RequestEncoder();
    private final ProxySession session = new ProxySession();

    private LocalResponder localResponder;
    private boolean pendingUpgrade;
    private boolean upgraded;

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        ctx.channel().attr(Server.PROXY_TYPE).set(ProxyType.HTTP);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        ServerSessions.drainBuffer(ctx.channel());
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.debug("[http] connection error, remote={}: {}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        ctx.channel().config().setAutoRead(true);
        clearLocalResponder();
        session.close(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            ctx.close();
            return;
        }
        if (Objects.equals(ProxyType.HTTP, evt)) {
            session.onConnected(ctx);
            return;
        }
        if (evt instanceof ChannelEvent) {
            ChannelEvent event = (ChannelEvent) evt;
            if (event.getMessageType() == MessageType.TYPE_DISCONNECTED && session.isConnecting(event.getChannelId())) {
                TrafficStatsCache.recordConnectFailure();
                FullHttpResponse resp = FullHttpHelper.buildResponse(ctx, HttpResponseStatus.BAD_GATEWAY, EmptyArrays.EMPTY_BYTES);
                FullHttpHelper.writeKeepAlive(ctx, null, resp, true);
                session.close(ctx);
            }
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (upgraded) {
            if (msg instanceof ByteBuf) {
                session.send(ctx, (ByteBuf) msg);
            } else {
                ReferenceCountUtil.release(msg);
            }
            return;
        }

        if (msg instanceof HttpRequest) {
            HttpRequest req = (HttpRequest) msg;
            if (req.decoderResult().isFailure()) {
                logger.debug("[http] failed to decode request, remote={}: {}", ctx.channel().remoteAddress(), req.decoderResult().cause());
                ReferenceCountUtil.release(req);
                ctx.close();
                return;
            }
            if (routeRequest(ctx, req)) {
                encodeAndDispatch(ctx, req);
                if (req instanceof LastHttpContent && pendingUpgrade) {
                    completeUpgrade(ctx);
                }
            } else if (req instanceof HttpContent && localResponder != null) {
                if (localResponder.onContent(ctx, (HttpContent) req)) {
                    localResponder = null;
                }
            }
            return;
        }

        if (msg instanceof HttpContent) {
            HttpContent content = (HttpContent) msg;
            if (localResponder != null) {
                if (localResponder.onContent(ctx, content)) {
                    localResponder = null;
                }
                return;
            }
            boolean isLast = content instanceof LastHttpContent;
            encodeAndDispatch(ctx, content);
            if (isLast && pendingUpgrade) {
                completeUpgrade(ctx);
            }
            return;
        }

        if (msg instanceof ByteBuf) {
            ((ByteBuf) msg).release();
            ctx.close();
            return;
        }
        ctx.fireChannelRead(msg);
    }

    /**
     * 路由决策：返回 true 表示转发到后端代理会话，返回 false 表示由 localResponder 处理本地响应。
     */
    private boolean routeRequest(ChannelHandlerContext ctx, HttpRequest req) throws Exception {
        clearLocalResponder();
        pendingUpgrade = false;

        String domain = parseDomain(req.headers().get(HttpHeaderNames.HOST));
        Channel serverChannel = StringUtils.hasText(domain) ? ServerChannelCache.getServerDomainChannelMap().get(domain) : null;
        if (serverChannel == null || !serverChannel.isOpen()) {
            session.close(ctx);
            localResponder = LocalResponder.index(req);
            return false;
        }

        String token = ServerChannelCache.getServerDomainToken().get(domain);
        if (token != null && !AuthGuard.hasValidCookie(req, token)) {
            if (!Objects.equals(domain, session.domain)) {
                session.close(ctx);
            }
            if (AuthGuard.isLoginFormCandidate(req)) {
                ByteBuf bodyBuf = (req instanceof FullHttpRequest) ? null : ctx.alloc().buffer(256);
                localResponder = LocalResponder.authLogin(req, token, bodyBuf);
            } else if (HttpUtil.isTransferEncodingChunked(req) || HttpUtil.getContentLength(req, 0) > 0) {
                AuthGuard.renderLoginPage(ctx, req, "", true);
                localResponder = LocalResponder.discard();
            } else {
                localResponder = LocalResponder.authLogin(req, token, null);
            }
            return false;
        }

        if (!session.open(ctx, domain, serverChannel)) {
            localResponder = LocalResponder.discard();
            return false;
        }
        pendingUpgrade = req.headers().contains(HttpHeaderNames.UPGRADE);
        return true;
    }

    private void encodeAndDispatch(ChannelHandlerContext ctx, Object httpObj) throws Exception {
        requestEncoder.encode(ctx, httpObj, buf -> session.send(ctx, buf));
    }

    private void completeUpgrade(ChannelHandlerContext ctx) {
        pendingUpgrade = false;
        upgraded = true;
        if (ctx.pipeline().get(HttpRequestDecoder.class) != null) {
            ctx.pipeline().remove(HttpRequestDecoder.class);
        }
    }

    private void clearLocalResponder() {
        if (localResponder != null) {
            localResponder.release();
            localResponder = null;
        }
    }

    static String parseDomain(String host) {
        if (host == null) {
            return null;
        }
        String trimmed = host.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            return close > 1 ? trimmed.substring(1, close).toLowerCase(Locale.ROOT) : null;
        }
        int colon = trimmed.indexOf(':');
        String domain = (colon >= 0 ? trimmed.substring(0, colon) : trimmed).trim();
        return domain.isEmpty() ? null : domain.toLowerCase(Locale.ROOT);
    }

    /**
     * 当前前端连接绑定的后端代理会话，支持同域复用与跨域平滑切换。
     */
    private static final class ProxySession {

        private final Deque<ByteBuf> pending = new ArrayDeque<>();
        private String domain;
        private Channel serverChannel;
        private String sessionId;
        private long seq;
        private boolean active;
        private boolean connected;
        private ScheduledFuture<?> connectTimeoutFuture;

        boolean isConnecting(String channelId) {
            return active && !connected && Objects.equals(channelId, sessionId);
        }

        boolean open(ChannelHandlerContext ctx, String targetDomain, Channel targetServer) {
            if (active && serverChannel == targetServer && Objects.equals(domain, targetDomain)) {
                return true;
            }
            close(ctx);
            Map<String, Channel> channels = targetServer.attr(Server.CHANNELS).get();
            if (channels == null || !targetServer.isActive()) {
                ctx.close();
                return false;
            }
            domain = targetDomain;
            serverChannel = targetServer;
            sessionId = ctx.channel().id().asLongText() + "#" + (++seq);
            active = true;
            connected = false;

            ctx.channel().config().setAutoRead(false);
            ctx.channel().attr(Server.CHANNEL_ID).set(sessionId);
            ctx.channel().attr(Server.SERVER_ID).set(targetServer.id().asLongText());
            ctx.channel().attr(Server.RULE_KEY).set(TrafficStatsCache.ruleKey(ProxyType.HTTP, 0, targetDomain));
            channels.put(sessionId, ctx.channel());

            RemoteConfig remoteConfig = new RemoteConfig();
            remoteConfig.setProxyType(ProxyType.HTTP);
            remoteConfig.setDomain(targetDomain);
            Meta meta = new Meta(sessionId, remoteConfig).setServerId(targetServer.id().asLongText());
            targetServer.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, meta, Unpooled.EMPTY_BUFFER));

            long connectTimeout = ConfigHolder.getServerConfig() != null ? ConfigHolder.getServerConfig().getTcpConnectTimeout() : 10;
            if (connectTimeout <= 0) {
                connectTimeout = 10;
            }
            final String pendingId = sessionId;
            connectTimeoutFuture = ctx.executor().schedule(() -> {
                if (active && !connected && Objects.equals(pendingId, sessionId) && ctx.channel().isOpen()) {
                    TrafficStatsCache.recordConnectFailure();
                    FullHttpResponse resp = FullHttpHelper.buildResponse(ctx, HttpResponseStatus.GATEWAY_TIMEOUT, EmptyArrays.EMPTY_BYTES);
                    FullHttpHelper.writeKeepAlive(ctx, null, resp, true);
                    close(ctx);
                }
            }, connectTimeout, TimeUnit.SECONDS);
            return true;
        }

        void onConnected(ChannelHandlerContext ctx) {
            cancelConnectTimeout();
            Channel tunnel = ctx.channel().attr(Server.PROXY).get();
            if (tunnel == null) {
                ctx.close();
                return;
            }
            connected = true;
            ByteBuf buf;
            while ((buf = pending.poll()) != null) {
                if (!buf.isReadable()) {
                    buf.release();
                    continue;
                }
                dispatchData(tunnel, buf);
            }
            ServerSessions.resumeReadIfAllowed(ctx.channel(), tunnel);
        }

        void send(ChannelHandlerContext ctx, ByteBuf data) {
            if (!data.isReadable()) {
                data.release();
                return;
            }
            if (!connected) {
                pending.offer(data);
                return;
            }
            Channel tunnel = ctx.channel().attr(Server.PROXY).get();
            if (tunnel == null || !tunnel.isActive()) {
                data.release();
                ctx.close();
                return;
            }
            dispatchData(tunnel, data);
        }

        void close(ChannelHandlerContext ctx) {
            cancelConnectTimeout();
            ByteBuf buf;
            while ((buf = pending.poll()) != null) {
                buf.release();
            }
            ServerSessions.releaseBuffer(ctx.channel());
            ServerSessions.unbind(ctx.channel(), serverChannel, sessionId);
            domain = null;
            serverChannel = null;
            sessionId = null;
            active = false;
            connected = false;
        }

        private void cancelConnectTimeout() {
            if (connectTimeoutFuture != null) {
                connectTimeoutFuture.cancel(false);
                connectTimeoutFuture = null;
            }
        }

        private void dispatchData(Channel tunnel, ByteBuf data) {
            if (serverChannel == null || sessionId == null) {
                data.release();
                return;
            }
            String serverId = serverChannel.id().asLongText();
            TrafficStatsCache.recordIn(serverId, TrafficStatsCache.ruleKey(ProxyType.HTTP, 0, domain), data.readableBytes());
            Meta meta = new Meta().setChannelId(sessionId).setServerId(serverId);
            tunnel.writeAndFlush(new Message(MessageType.TYPE_DATA, meta, data));
        }
    }

    /**
     * 非转发请求处理器：负责首页、AuthGuard 登录页与小表单登录，统一管理请求与缓冲区生命周期。
     */
    private static final class LocalResponder {

        private enum Mode {
            INDEX, AUTH_LOGIN, DISCARD
        }

        private Mode mode;
        private HttpRequest req;
        private String token;
        private ByteBuf bodyBuf;

        private LocalResponder(Mode mode, HttpRequest req, String token, ByteBuf bodyBuf) {
            this.mode = mode;
            this.req = ReferenceCountUtil.retain(req);
            this.token = token;
            this.bodyBuf = bodyBuf;
        }

        static LocalResponder index(HttpRequest req) {
            return new LocalResponder(Mode.INDEX, req, null, null);
        }

        static LocalResponder authLogin(HttpRequest req, String token, ByteBuf bodyBuf) {
            return new LocalResponder(Mode.AUTH_LOGIN, req, token, bodyBuf);
        }

        static LocalResponder discard() {
            return new LocalResponder(Mode.DISCARD, null, null, null);
        }

        boolean onContent(ChannelHandlerContext ctx, HttpContent content) throws Exception {
            boolean isLast = content instanceof LastHttpContent;
            try {
                switch (mode) {
                    case INDEX:
                        if (isLast) {
                            FullHttpHelper.serveIndex(ctx, req);
                            release();
                            return true;
                        }
                        return false;
                    case AUTH_LOGIN:
                        return handleAuthContent(ctx, content.content(), isLast);
                    case DISCARD:
                    default:
                        if (isLast) {
                            release();
                            return true;
                        }
                        return false;
                }
            } finally {
                content.release();
            }
        }

        private boolean handleAuthContent(ChannelHandlerContext ctx, ByteBuf chunk, boolean isLast) throws Exception {
            if (bodyBuf == null) {
                if (!isLast) {
                    return false;
                }
                if (chunk.readableBytes() > AuthGuard.MAX_LOGIN_BODY_BYTES) {
                    AuthGuard.renderLoginPage(ctx, req, "", false);
                } else {
                    AuthGuard.handleLoginBody(ctx, req, token, chunk);
                }
                release();
                return true;
            }
            if (chunk.isReadable()) {
                if (bodyBuf.readableBytes() + chunk.readableBytes() > AuthGuard.MAX_LOGIN_BODY_BYTES) {
                    AuthGuard.renderLoginPage(ctx, req, "", !isLast);
                    release();
                    if (isLast) {
                        return true;
                    }
                    mode = Mode.DISCARD;
                    return false;
                }
                bodyBuf.writeBytes(chunk);
            }
            if (isLast) {
                AuthGuard.handleLoginBody(ctx, req, token, bodyBuf);
                release();
                return true;
            }
            return false;
        }

        void release() {
            if (req != null) {
                ReferenceCountUtil.release(req);
                req = null;
            }
            token = null;
            if (bodyBuf != null) {
                bodyBuf.release();
                bodyBuf = null;
            }
        }
    }
}
