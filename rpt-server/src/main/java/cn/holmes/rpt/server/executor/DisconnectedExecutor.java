package cn.holmes.rpt.server.executor;

import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.base.protocol.ChannelEvent;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;

import java.util.*;

/**
 * 客户端主动断开某个会话：按serverId+channelId路由到外部连接并关闭。
 */
public class DisconnectedExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DISCONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) throws Exception {
        Meta meta = message.getMeta();
        if (Objects.isNull(meta) || Objects.isNull(meta.getServerId()) || Objects.isNull(meta.getChannelId())) {
            return;
        }
        String serverId = meta.getServerId();
        if (!Objects.equals(context.channel().attr(Server.SERVER_ID).get(), serverId)) {
            return;
        }
        Channel serverChannel = ServerChannelCache.getServerChannelMap().get(serverId);
        if (Objects.isNull(serverChannel)) {
            return;
        }
        Map<String, Channel> localChannelMap = Optional.ofNullable(serverChannel.attr(Server.CHANNELS).get()).orElse(Collections.emptyMap());
        String channelId = meta.getChannelId();
        Channel localChannel = localChannelMap.get(channelId);
        if (Objects.isNull(localChannel)) {
            return;
        }
        // 会话计数与隧道反向索引解绑
        Channel tunnel = context.channel();
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        if (Objects.nonNull(streamSet) && streamSet.remove(channelId)) {
            TrafficStatsCache.onSessionClose(serverId, localChannel.attr(Server.RULE_KEY).get());
        }
        ProxyType proxyType = localChannel.attr(Server.PROXY_TYPE).get();
        if (Objects.equals(ProxyType.UDP, proxyType)) {
            ChannelEvent fireEvent = new ChannelEvent(channelId, tunnel, getMessageType());
            localChannel.pipeline().fireUserEventTriggered(fireEvent);
            return;
        }
        if (Objects.equals(ProxyType.HTTP, proxyType)) {
            String activeChannelId = localChannel.attr(Server.CHANNEL_ID).get();
            if (activeChannelId != null && !Objects.equals(channelId, activeChannelId)) {
                return;
            }
        }
        localChannelMap.remove(channelId);
        // 先清空隧道绑定，避免本地连接关闭时造成环路
        Channel boundTunnel = localChannel.attr(Server.PROXY).getAndSet(null);
        if (Objects.equals(ProxyType.SOCKS5, proxyType)
                || (Objects.equals(ProxyType.HTTP, proxyType) && boundTunnel == null)) {
            localChannel.pipeline().fireUserEventTriggered(new ChannelEvent(channelId, tunnel, getMessageType()));
            return;
        }
        if (boundTunnel == null) {
            TrafficStatsCache.recordConnectFailure();
        }
        // 通道缓冲区里可能还压着慢读者没收走的数据，必须排空后再关，否则尾部被静默丢弃
        ChannelBuffer buffer = localChannel.attr(Server.BUFFER).get();
        if (Objects.nonNull(buffer)) {
            buffer.closeAfterDrain();
            return;
        }
        localChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }
}
