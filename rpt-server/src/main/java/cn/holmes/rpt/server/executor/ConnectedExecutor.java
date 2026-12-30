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
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 客户端 ACK 处理：将到达的共享数据隧道与外部会话绑定。
 */
public class ConnectedExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_CONNECTED;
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
            // 会话已不存在，通知客户端释放该流
            reject(context, meta);
            return;
        }
        Channel tunnel = context.channel();
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        if (streamSet == null) {
            reject(context, meta);
            return;
        }
        ProxyType proxyType = localChannel.attr(Server.PROXY_TYPE).get();
        if (Objects.equals(ProxyType.UDP, proxyType)) {
            bindUdp(localChannel, tunnel, streamSet, meta);
            return;
        }
        ServerSession session = ServerSession.of(localChannel);
        if (session == null || !session.matches(channelId) || !session.bindTunnel(tunnel)) {
            reject(context, meta);
            return;
        }
        if (Objects.equals(ProxyType.HTTP, proxyType)) {
            localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, getMessageType()));
            return;
        }
        localChannel.pipeline().fireUserEventTriggered(proxyType);
    }

    private void bindUdp(Channel localChannel, Channel tunnel, Set<String> streamSet, Meta meta) {
        String channelId = meta.getChannelId();
        if (!streamSet.add(channelId)) {
            return;
        }
        TrafficStatsCache.onSessionOpen(meta.getServerId(), localChannel.attr(Server.RULE_KEY).get());
        localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, getMessageType()));
    }

    private void reject(ChannelHandlerContext context, Meta meta) {
        context.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, meta, Unpooled.EMPTY_BUFFER));
    }
}
