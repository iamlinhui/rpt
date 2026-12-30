package cn.holmes.rpt.server.executor;

import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.executor.MessageExecutor;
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
import io.netty.channel.socket.DatagramPacket;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Objects;

/**
 * 隧道下行数据路由
 */
public class DataExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DATA;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        Channel localChannel = ServerSession.locateChannel(context.channel(), meta);
        if (localChannel == null) {
            return;
        }
        if (Objects.equals(ProxyType.UDP, localChannel.attr(Server.PROXY_TYPE).get())) {
            writeUdp(localChannel, meta, message);
            return;
        }
        ServerSession session = ServerSession.of(localChannel);
        if (session == null || !session.matches(meta.getChannelId())) {
            return;
        }
        ByteBuf data = message.hasDataBuf() ? message.getDataBuf().retain() : Unpooled.EMPTY_BUFFER;
        // TCP/HTTP: 经通道级缓冲区写出，慢的外部连接只堆自己的队列，不再拖停整条隧道
        session.write(data);
    }

    private void writeUdp(Channel localChannel, Meta meta, Message message) {
        ByteBuf data = message.hasDataBuf() ? message.getDataBuf().retain() : Unpooled.EMPTY_BUFFER;
        TrafficStatsCache.recordOut(meta.getServerId(), localChannel.attr(Server.RULE_KEY).get(), data.readableBytes());
        // UDP本地通道按端口共享，无法挂per-session缓冲区，直接写出不排队
        Map<String, InetSocketAddress> senders = localChannel.attr(Server.UDP_SENDERS).get();
        InetSocketAddress udpSender = senders != null ? senders.get(meta.getChannelId()) : null;
        if (udpSender == null || !localChannel.isWritable()) {
            data.release();
            return;
        }
        // 下行同样算活跃，只刷新仍存在的会话（replace 不会复活已回收的会话）
        Map<String, Long> lastActive = localChannel.attr(Server.UDP_LAST_ACTIVE).get();
        if (lastActive != null) {
            lastActive.replace(meta.getChannelId(), System.currentTimeMillis());
        }
        localChannel.writeAndFlush(new DatagramPacket(data, udpSender));
    }
}
