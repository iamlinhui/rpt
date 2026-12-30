package cn.holmes.rpt.server.handler;

import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.executor.MessageExecutorFactory;
import cn.holmes.rpt.base.utils.ChannelUtils;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.ServerSession;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 处理服务器接收到的客户端连接（控制通道 + 共享数据隧道）
 */
public class ServerHandler extends SimpleChannelInboundHandler<Message> {

    private static final Logger logger = LoggerFactory.getLogger(ServerHandler.class);

    /**
     * 隧道级背压：隧道写缓冲区满时暂停其上所有通道的外部连接读取。
     * <p>
     * 恢复时跳过被通道级TYPE_PAUSE暂停的通道，否则会顶掉更细粒度的暂停。
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        propagateWritability(ctx.channel());
        super.channelWritabilityChanged(ctx);
    }

    private void propagateWritability(Channel tunnel) {
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        String serverId = tunnel.attr(Server.SERVER_ID).get();
        if (streamSet == null || serverId == null) {
            return;
        }
        Channel serverChannel = ServerChannelCache.getServerChannelMap().get(serverId);
        Map<String, Channel> channelMap = serverChannel != null ? serverChannel.attr(Server.CHANNELS).get() : null;
        if (channelMap == null) {
            return;
        }
        for (String channelId : streamSet) {
            notifyWritabilityChanged(channelMap.get(channelId), channelId);
        }
    }

    private void notifyWritabilityChanged(Channel localChannel, String channelId) {
        // UDP监听通道由整个端口共享；拥塞时按会话丢包，不能暂停其他隧道上的会话。
        if (localChannel == null || Objects.equals(localChannel.attr(Server.PROXY_TYPE).get(), ProxyType.UDP)) {
            return;
        }
        ServerSession session = ServerSession.of(localChannel);
        if (session != null && session.matches(channelId)) {
            session.onTunnelWritabilityChanged();
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext context, Message message) throws Exception {
        MessageExecutor messageExecutor = MessageExecutorFactory.getMessageExecutor(message.getType());
        if (Objects.isNull(messageExecutor)) {
            return;
        }
        messageExecutor.execute(context, message);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.info("[server] client connection error: {}", cause.getMessage());
        ctx.close();
    }

    /**
     * 连接中断：区分控制通道与共享数据隧道
     */
    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        String clientKey = ctx.channel().attr(Server.CLIENT_KEY).getAndSet(null);
        if (Objects.isNull(clientKey)) {
            // 共享数据隧道断开：关闭其上承载的所有会话
            closeTunnelStreams(ctx.channel());
            return;
        }
        logger.info("[server] client connection closed, {}", clientKey);
        String serverId = ctx.channel().id().asLongText();
        ServerChannelCache.getServerChannelMap().remove(serverId);
        TrafficStatsCache.remove(serverId);
        Optional.ofNullable(ctx.channel().attr(Server.TUNNEL_SET).getAndSet(null)).ifPresent(tunnelSet -> tunnelSet.forEach(Channel::close));
        Optional.ofNullable(ctx.channel().attr(Server.CHANNELS).getAndSet(null)).ifPresent(this::clear);
        Optional.ofNullable(ctx.channel().attr(Server.TCP_PORT_CHANNEL_FUTURE).getAndSet(null)).ifPresent(this::close);
        Optional.ofNullable(ctx.channel().attr(Server.UDP_PORT_CHANNEL_FUTURE).getAndSet(null)).ifPresent(this::close);
        Optional.ofNullable(ctx.channel().attr(Server.DOMAIN).getAndSet(null)).ifPresent(domains -> ServerChannelCache.remove(domains, ctx.channel()));
    }

    /**
     * 隧道断开：按反向索引关闭其上承载的外部连接并递减计数
     */
    private void closeTunnelStreams(Channel tunnel) {
        String serverId = tunnel.attr(Server.SERVER_ID).getAndSet(null);
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).getAndSet(null);
        Channel serverChannel = serverId != null ? ServerChannelCache.getServerChannelMap().get(serverId) : null;
        Optional.ofNullable(serverChannel).map(ch -> ch.attr(Server.TUNNEL_SET).get()).ifPresent(tunnelSet -> tunnelSet.remove(tunnel));
        if (streamSet == null) {
            return;
        }
        Map<String, Channel> channelMap = serverChannel != null ? serverChannel.attr(Server.CHANNELS).get() : null;
        logger.info("[server] data tunnel closed, serverId: {}, sessions carried: {}", serverId, streamSet.size());
        for (String channelId : streamSet) {
            if (!streamSet.remove(channelId)) {
                continue;
            }
            String ruleKey = closeTunnelStream(tunnel, channelMap, channelId);
            if (serverId != null) {
                TrafficStatsCache.onSessionClose(serverId, ruleKey);
            }
        }
    }

    private String closeTunnelStream(Channel tunnel, Map<String, Channel> channelMap, String channelId) {
        Channel localChannel = channelMap != null ? channelMap.remove(channelId) : null;
        if (localChannel == null) {
            return null;
        }
        if (Objects.equals(localChannel.attr(Server.PROXY_TYPE).get(), ProxyType.UDP)) {
            // UDP本地通道按端口共享，通知UdpHandler清理该会话状态
            localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, MessageType.TYPE_DISCONNECTED));
            return localChannel.attr(Server.RULE_KEY).get();
        }
        ServerSession session = ServerSession.of(localChannel);
        if (session != null && !session.matches(channelId)) {
            return null;
        }
        localChannel.attr(Server.PROXY).compareAndSet(tunnel, null);
        // 未收到TYPE_DISCONNECTED，流必然不完整，以RST告知外部连接传输失败
        ChannelUtils.reset(localChannel);
        return session != null ? session.ruleKey() : localChannel.attr(Server.RULE_KEY).get();
    }

    private void clear(Map<String, Channel> channelMap) {
        for (Channel localChannel : channelMap.values()) {
            ProxyType proxyType = localChannel.attr(Server.PROXY_TYPE).get();
            // UDP DatagramChannel是共享的，由PORT_CHANNEL_FUTURE.close()统一关闭，此处跳过
            if (Objects.equals(proxyType, ProxyType.UDP)) {
                continue;
            }
            ChannelUtils.reset(localChannel);
        }
    }

    private void close(Map<Integer, ChannelFuture> channelFutureMap) {
        for (ChannelFuture future : channelFutureMap.values()) {
            future.channel().close();
        }
    }

}
