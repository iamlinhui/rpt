package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.ServerSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 服务端外部 TCP 连接处理器：负责建连握手、上行透传与连接生命周期管理。
 */
public class TcpHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger logger = LoggerFactory.getLogger(TcpHandler.class);

    private final Channel serverChannel;
    private final RemoteConfig remoteConfig;
    private final Deque<ByteBuf> pending = new ArrayDeque<>();
    private ServerSession session;
    private ScheduledFuture<?> connectTimeoutFuture;

    public TcpHandler(Channel serverChannel, RemoteConfig remoteConfig) {
        this.serverChannel = serverChannel;
        this.remoteConfig = remoteConfig;
    }

    private TcpHandler(ServerSession session) {
        this.serverChannel = null;
        this.remoteConfig = null;
        this.session = session;
    }

    /**
     * 接管已完成建连握手的外部连接（例如 SOCKS5 握手完成后切入纯 TCP 透传）。
     */
    public static TcpHandler relay(ServerSession session) {
        return new TcpHandler(session);
    }

    /**
     * 外部连接恢复可写：只排空本通道积压，不再停整条隧道（队头阻塞）
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (session != null) {
            session.drain();
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            ctx.close();
            return;
        }
        if (!Objects.equals(ProxyType.TCP, evt)) {
            ctx.fireUserEventTriggered(evt);
            return;
        }
        cancelConnectTimeout();
        Channel tunnel = ctx.channel().attr(Server.PROXY).get();
        ByteBuf buf;
        while ((buf = pending.poll()) != null) {
            if (!buf.isReadable() || tunnel == null || session == null) {
                buf.release();
                continue;
            }
            session.forward(tunnel, buf);
        }
        if (session != null) {
            session.resumeReadIfAllowed(tunnel);
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        if (session != null || serverChannel == null) {
            return;
        }
        ctx.channel().attr(Server.PROXY_TYPE).set(ProxyType.TCP);
        String channelId = ctx.channel().id().asLongText();
        String ruleKey = remoteConfig != null
            ? TrafficStatsCache.ruleKey(ProxyType.TCP, remoteConfig.getRemotePort(), null)
            : null;
        session = ServerSession.open(ctx.channel(), serverChannel, channelId, ruleKey);
        connectBackend(ctx, channelId);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) {
        Channel tunnel = ctx.channel().attr(Server.PROXY).get();
        if (tunnel == null) {
            pending.add(buf.retain());
            return;
        }
        if (session != null) {
            session.forward(tunnel, buf.retain());
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cancelConnectTimeout();
        ByteBuf buf;
        while ((buf = pending.poll()) != null) {
            buf.release();
        }
        if (session != null) {
            session.close();
            session = null;
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.debug("[tcp] channel error, remote={}: {}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }

    private void connectBackend(ChannelHandlerContext ctx, String channelId) {
        Map<String, Channel> channels = serverChannel.attr(Server.CHANNELS).get();
        if (channels == null || !serverChannel.isActive()) {
            ctx.close();
            return;
        }
        channels.put(channelId, ctx.channel());
        ctx.channel().config().setAutoRead(false);
        Meta connectMeta = new Meta(channelId, remoteConfig).setServerId(serverChannel.id().asLongText());
        serverChannel.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, connectMeta, Unpooled.EMPTY_BUFFER));
        ServerConfig serverConfig = ConfigHolder.getServerConfig();
        long connectTimeout = serverConfig != null ? serverConfig.getTcpConnectTimeout() : 10;
        connectTimeoutFuture = ctx.channel().eventLoop().schedule(() -> {
            if (ctx.channel().isOpen() && ctx.channel().attr(Server.PROXY).get() == null) {
                logger.debug("[tcp] connect ACK timed out, closing {}", ctx.channel().remoteAddress());
                TrafficStatsCache.recordConnectFailure();
                ctx.close();
            }
        }, connectTimeout, TimeUnit.SECONDS);
    }

    private void cancelConnectTimeout() {
        if (connectTimeoutFuture != null) {
            connectTimeoutFuture.cancel(false);
            connectTimeoutFuture = null;
        }
    }
}
