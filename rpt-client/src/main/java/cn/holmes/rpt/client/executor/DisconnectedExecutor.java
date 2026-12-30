package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;

import java.net.InetSocketAddress;
import java.util.Set;

public class DisconnectedExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DISCONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        Channel localChannel = ClientSession.locateChannel(context.channel(), meta);
        if (localChannel == null) {
            return;
        }
        InetSocketAddress udpTarget = localChannel.attr(Client.UDP_TARGET).getAndSet(null);
        if (udpTarget != null) {
            closeUdpChannel(context.channel(), meta, localChannel);
            return;
        }
        // 通道缓冲区里可能还压着本地服务没收走的数据，必须排空后再关，否则尾部被静默丢弃
        ClientSession session = ClientSession.of(localChannel);
        if (session != null) {
            session.onRemoteDisconnected();
            return;
        }
        ClientSession.removeChannel(context.channel(), meta);
        localChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }

    private void closeUdpChannel(Channel tunnel, Meta meta, Channel localChannel) {
        ClientSession.removeChannel(tunnel, meta);
        Channel boundTunnel = localChannel.attr(Client.TUNNEL).getAndSet(null);
        Set<String> streamSet = boundTunnel != null ? boundTunnel.attr(Client.STREAM_SET).get() : null;
        if (streamSet != null) {
            streamSet.remove(meta.getChannelId());
        }
        localChannel.close();
    }
}
