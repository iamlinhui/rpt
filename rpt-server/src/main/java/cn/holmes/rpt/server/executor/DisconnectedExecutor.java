package cn.holmes.rpt.server.executor;

import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import cn.holmes.rpt.server.session.ServerSession;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 客户端主动断开某个会话：按 serverId+channelId 路由到外部连接并关闭。
 */
public class DisconnectedExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DISCONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        Map<String, Channel> localChannelMap = ServerSession.channelMap(context.channel(), meta);
        if (localChannelMap == null) {
            return;
        }
        String channelId = meta.getChannelId();
        Channel localChannel = localChannelMap.get(channelId);
        if (localChannel == null) {
            return;
        }
        Channel tunnel = context.channel();
        ProxyType proxyType = localChannel.attr(Server.PROXY_TYPE).get();
        if (Objects.equals(ProxyType.UDP, proxyType)) {
            disconnectUdp(localChannel, tunnel, meta);
            return;
        }
        ServerSession session = ServerSession.of(localChannel);
        if (session == null || !session.matches(channelId)) {
            return;
        }
        boolean wasBound = session.detachForRemoteDisconnect(tunnel);
        if (!wasBound && (Objects.equals(ProxyType.SOCKS5, proxyType) || Objects.equals(ProxyType.HTTP, proxyType))) {
            localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, getMessageType()));
            return;
        }
        if (!wasBound) {
            TrafficStatsCache.recordConnectFailure();
        }
        // 通道缓冲区里可能还压着慢读者没收走的数据，必须排空后再关，否则尾部被静默丢弃
        session.closeAfterDrain();
    }

    private void disconnectUdp(Channel localChannel, Channel tunnel, Meta meta) {
        String channelId = meta.getChannelId();
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        if (streamSet != null && streamSet.remove(channelId)) {
            TrafficStatsCache.onSessionClose(meta.getServerId(), localChannel.attr(Server.RULE_KEY).get());
        }
        localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, getMessageType()));
    }
}
