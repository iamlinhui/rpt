package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;


public class DisconnectedExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DISCONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        String channelId = Optional.ofNullable(message.getMeta()).map(Meta::getChannelId).orElse(null);
        if (channelId == null) {
            return;
        }
        Channel controlChannel = Optional.ofNullable(context.channel().attr(Client.CONTROL).get()).orElse(context.channel());
        Map<String, Channel> channelMap = controlChannel.attr(Client.CHANNELS).get();
        Channel localChannel = Objects.nonNull(channelMap) ? channelMap.remove(channelId) : null;
        if (Objects.isNull(localChannel)) {
            return;
        }
        Channel boundTunnel = localChannel.attr(Client.TUNNEL).getAndSet(null);
        Optional.ofNullable(boundTunnel).flatMap(tunnel -> Optional.ofNullable(tunnel.attr(Client.STREAM_SET).get())).ifPresent(streamSet -> streamSet.remove(channelId));
        InetSocketAddress udpTarget = localChannel.attr(Client.UDP_TARGET).getAndSet(null);
        if (udpTarget != null) {
            localChannel.close();
            return;
        }
        // 通道缓冲区里可能还压着本地服务没收走的数据，必须排空后再关，否则尾部被静默丢弃
        ChannelBuffer buffer = localChannel.attr(Client.BUFFER).get();
        if (Objects.nonNull(buffer)) {
            buffer.closeAfterDrain();
            return;
        }
        localChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }
}
