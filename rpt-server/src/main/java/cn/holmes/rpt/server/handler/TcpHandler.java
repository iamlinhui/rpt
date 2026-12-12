package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.protocol.Endpoint;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.ServerSessions;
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
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 处理服务器接收到的外部请求
 */
public class TcpHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger logger = LoggerFactory.getLogger(TcpHandler.class);

    private final Channel serverChannel;
    private final RemoteConfig remoteConfig;
    private final boolean alreadyConnected;
    private boolean activated;
    private final Deque<ByteBuf> pending = new ArrayDeque<>();
    private ScheduledFuture<?> connectTimeoutFuture;

    public TcpHandler(Channel serverChannel, RemoteConfig remoteConfig) {
        this(serverChannel, remoteConfig, false);
    }

    public TcpHandler(Channel serverChannel, RemoteConfig remoteConfig, boolean alreadyConnected) {
        this.serverChannel = serverChannel;
        this.remoteConfig = remoteConfig;
        this.alreadyConnected = alreadyConnected;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isActive()) {
            channelActive(ctx);
        }
    }

    /**
     * 外部连接恢复可写：只排空本通道积压，不再停整条隧道（队头阻塞）
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        // 外部连接恢复可写时排空积压
        ServerSessions.drainBuffer(ctx.channel());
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
            if (!buf.isReadable() || Objects.isNull(tunnel)) {
                buf.release();
                continue;
            }
            TrafficStatsCache.recordIn(serverChannel.id().asLongText(), ctx.channel().attr(Server.RULE_KEY).get(), buf.readableBytes());
            send(tunnel, MessageType.TYPE_DATA, buf, ctx);
        }
        ServerSessions.resumeReadIfAllowed(ctx.channel(), tunnel);
    }

    /**
     * 连接初始化，建立连接
     */
    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (activated) {
            return;
        }
        activated = true;
        ctx.channel().attr(Server.PROXY_TYPE).set(ProxyType.TCP);
        // 通道级背压回调据此定位会话与所属客户端
        ctx.channel().attr(Server.CHANNEL_ID).set(ctx.channel().id().asLongText());
        ctx.channel().attr(Server.SERVER_ID).set(serverChannel.id().asLongText());
        if (ctx.channel().attr(Server.RULE_KEY).get() == null && remoteConfig != null) {
            ProxyType ruleType = remoteConfig.getProxyType() != null ? remoteConfig.getProxyType() : ProxyType.TCP;
            ctx.channel().attr(Server.RULE_KEY).set(TrafficStatsCache.ruleKey(ruleType, remoteConfig.getRemotePort(), null));
        }
        if (alreadyConnected) {
            return;
        }
        serverChannel.attr(Server.CHANNELS).get().put(ctx.channel().id().asLongText(), ctx.channel());
        ctx.channel().config().setAutoRead(false);
        send(serverChannel, MessageType.TYPE_CONNECTED, Unpooled.EMPTY_BUFFER, ctx);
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

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
        // 从外部连接接收到的数据 转发到客户端
        Channel tunnel = ctx.channel().attr(Server.PROXY).get();
        if (Objects.isNull(tunnel)) {
            pending.add(buf.retain());
            return;
        }
        TrafficStatsCache.recordIn(serverChannel.id().asLongText(), ctx.channel().attr(Server.RULE_KEY).get(), buf.readableBytes());
        send(tunnel, MessageType.TYPE_DATA, buf.retain(), ctx);
    }

    /**
     * 连接中断
     */
    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cancelConnectTimeout();
        ByteBuf buf;
        while ((buf = pending.poll()) != null) {
            buf.release();
        }
        // 外部连接断开时释放积压，防止ByteBuf泄漏
        ServerSessions.releaseBuffer(ctx.channel());
        ServerSessions.unbind(ctx.channel(), serverChannel, ctx.channel().id().asLongText());
    }

    /**
     * 连接异常
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.debug("[tcp] channel error, remote={}: {}", ctx.channel().remoteAddress(), cause.getMessage());
        ctx.close();
    }

    private void cancelConnectTimeout() {
        if (connectTimeoutFuture != null) {
            connectTimeoutFuture.cancel(false);
            connectTimeoutFuture = null;
        }
    }

    /**
     * 发送数据到内网客户端流程封装
     **/
    public void send(Channel complex, MessageType type, ByteBuf data, ChannelHandlerContext ctx) {
        Meta meta = new Meta(ctx.channel().id().asLongText(), getRemoteConfig(type, ctx));
        meta.setServerId(serverChannel.id().asLongText());
        complex.writeAndFlush(new Message(type, meta, data));
    }

    /**
     * build config
     */
    protected RemoteConfig getRemoteConfig(MessageType type, ChannelHandlerContext ctx) {
        if (!MessageType.TYPE_CONNECTED.equals(type)) {
            return null;
        }
        Endpoint target = ctx.channel().attr(Server.DYNAMIC_TARGET).get();
        if (target != null) {
            RemoteConfig cfg = new RemoteConfig();
            cfg.setLocalIp(target.getHost());
            cfg.setLocalPort(target.getPort());
            return cfg;
        }
        return remoteConfig;
    }
}
