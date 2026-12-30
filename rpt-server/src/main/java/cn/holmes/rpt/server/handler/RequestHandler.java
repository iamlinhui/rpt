package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.base.utils.ChannelUtils;
import cn.holmes.rpt.base.utils.StringUtils;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.coder.HttpEncoder;
import cn.holmes.rpt.server.session.ServerSession;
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
        ServerSession current = ServerSession.of(ctx.channel());
        if (current != null) {
            current.drain();
        }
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
        if (evt instanceof ChannelEvent) {
            ChannelEvent event = (ChannelEvent) evt;
            if (event.getMessageType() == MessageType.TYPE_CONNECTED) {
                session.onConnected(ctx, event.getChannelId(), event.getProxyChannel());
            } else if (event.getMessageType() == MessageType.TYPE_DISCONNECTED && session.isConnecting(event.getChannelId())) {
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
            handleUpgradedMessage(ctx, msg);
            return;
        }
        if (msg instanceof HttpRequest) {
            handleHttpRequest(ctx, (HttpRequest) msg);
            return;
        }
        if (msg instanceof HttpContent) {
            handleHttpContent(ctx, (HttpContent) msg);
            return;
        }
        if (msg instanceof ByteBuf) {
            ((ByteBuf) msg).release();
            ctx.close();
            return;
        }
        ctx.fireChannelRead(msg);
    }

    private void handleUpgradedMessage(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ByteBuf) {
            session.send(ctx, (ByteBuf) msg);
            return;
        }
        ReferenceCountUtil.release(msg);
    }

    private void handleHttpRequest(ChannelHandlerContext ctx, HttpRequest req) throws Exception {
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
            return;
        }
        if (req instanceof HttpContent && localResponder != null && localResponder.onContent(ctx, (HttpContent) req)) {
            localResponder = null;
        }
    }

    private void handleHttpContent(ChannelHandlerContext ctx, HttpContent content) throws Exception {
        if (content.decoderResult().isFailure()) {
            logger.debug("[http] failed to decode request content, remote={}: {}", ctx.channel().remoteAddress(), content.decoderResult().cause());
            content.release();
            ctx.close();
            return;
        }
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
            if (!ctx.channel().isOpen()) {
                localResponder = LocalResponder.discard();
                return false;
            }
            localResponder = LocalResponder.index(req);
            return false;
        }

        String token = ServerChannelCache.getServerDomainToken().get(domain);
        if (token != null && !AuthGuard.hasValidCookie(req, token)) {
            routeAuthLogin(ctx, req, token);
            return false;
        }

        if (!session.open(ctx, domain, serverChannel)) {
            localResponder = LocalResponder.discard();
            return false;
        }
        pendingUpgrade = req.headers().contains(HttpHeaderNames.UPGRADE);
        return true;
    }

    private void routeAuthLogin(ChannelHandlerContext ctx, HttpRequest req, String token) {
        // 切入本地鉴权响应前无条件关闭旧后端会话，避免同域 Keep-Alive 残留 autoRead=false 或响应字节交错
        session.close(ctx);
        if (!ctx.channel().isOpen()) {
            localResponder = LocalResponder.discard();
            return;
        }
        if (AuthGuard.isLoginFormCandidate(req)) {
            ByteBuf bodyBuf = (req instanceof FullHttpRequest) ? null : ctx.alloc().buffer(256);
            localResponder = LocalResponder.authLogin(req, token, bodyBuf);
            return;
        }
        if (HttpUtil.isTransferEncodingChunked(req) || HttpUtil.getContentLength(req, 0) > 0) {
            AuthGuard.renderLoginPage(ctx, req, "", true);
            localResponder = LocalResponder.discard();
            return;
        }
        localResponder = LocalResponder.authLogin(req, token, null);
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
        private ServerSession activeSession;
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
            if (!ctx.channel().isOpen()) {
                return false;
            }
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
            String ruleKey = TrafficStatsCache.ruleKey(ProxyType.HTTP, 0, targetDomain);
            activeSession = ServerSession.open(ctx.channel(), targetServer, sessionId, ruleKey);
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

        void onConnected(ChannelHandlerContext ctx, String eventChannelId, Channel eventTunnel) {
            if (!isConnecting(eventChannelId)) {
                return;
            }
            cancelConnectTimeout();
            Channel activeTunnel = ctx.channel().attr(Server.PROXY).get();
            if (activeTunnel == null) {
                // 交接窗口内后端已正常断开并进入 closeAfterDrain，仅释放待发缓冲，不提前强关也不再开读
                releasePending();
                return;
            }
            if (!activeTunnel.isActive()) {
                releasePending();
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
                dispatchData(activeTunnel, buf);
            }
            if (activeSession != null) {
                activeSession.resumeReadIfAllowed(activeTunnel);
            }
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
            boolean hadActiveSession = active;
            ServerSession closingSession = activeSession;
            cancelConnectTimeout();
            releasePending();
            domain = null;
            serverChannel = null;
            sessionId = null;
            activeSession = null;
            active = false;
            connected = false;
            long discarded = closingSession != null ? closingSession.close() : 0L;
            if (discarded > 0 && ctx.channel().isOpen()) {
                // 上一会话仍有未排空的响应字节被丢弃，无法继续在 Keep-Alive 连接上拼接新响应，直接以 RST 中止
                logger.debug("[http] discarded {} undrained bytes while switching session, resetting channel {}", discarded, ctx.channel());
                ChannelUtils.reset(ctx.channel());
            } else if (hadActiveSession && ctx.channel().isOpen()) {
                // 恢复上一会话可能残留的 autoRead=false，避免切换至本地响应时卡住
                ctx.channel().config().setAutoRead(true);
            }
        }

        private void releasePending() {
            ByteBuf buf;
            while ((buf = pending.poll()) != null) {
                buf.release();
            }
        }

        private void cancelConnectTimeout() {
            if (connectTimeoutFuture != null) {
                connectTimeoutFuture.cancel(false);
                connectTimeoutFuture = null;
            }
        }

        private void dispatchData(Channel tunnel, ByteBuf data) {
            if (activeSession == null) {
                data.release();
                return;
            }
            activeSession.forward(tunnel, data);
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
                return handleDirectAuthContent(ctx, chunk, isLast);
            }
            if (chunk.isReadable() && bodyBuf.readableBytes() + chunk.readableBytes() > AuthGuard.MAX_LOGIN_BODY_BYTES) {
                AuthGuard.renderLoginPage(ctx, req, "", !isLast);
                release();
                if (!isLast) {
                    mode = Mode.DISCARD;
                }
                return isLast;
            }
            if (chunk.isReadable()) {
                bodyBuf.writeBytes(chunk);
            }
            if (!isLast) {
                return false;
            }
            AuthGuard.handleLoginBody(ctx, req, token, bodyBuf);
            release();
            return true;
        }

        private boolean handleDirectAuthContent(ChannelHandlerContext ctx, ByteBuf chunk, boolean isLast) throws Exception {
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
