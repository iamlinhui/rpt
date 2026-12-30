package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.utils.Attributes.Client;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.DatagramPacket;

import java.net.InetSocketAddress;

public class DataExecutor implements MessageExecutor {

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_DATA;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Channel localChannel = ClientSession.locateChannel(context.channel(), message.getMeta());
        if (localChannel == null) {
            return;
        }
        InetSocketAddress udpTarget = localChannel.attr(Client.UDP_TARGET).get();
        if (udpTarget != null) {
            ByteBuf data = message.hasDataBuf() ? message.getDataBuf().retain() : Unpooled.EMPTY_BUFFER;
            // UDP: 数据报排队没有意义，直接转发，零拷贝
            if (localChannel.isWritable()) {
                localChannel.writeAndFlush(new DatagramPacket(data, udpTarget));
            } else {
                data.release();
            }
            return;
        }
        ClientSession session = ClientSession.of(localChannel);
        if (session == null) {
            return;
        }
        ByteBuf data = message.hasDataBuf() ? message.getDataBuf().retain() : Unpooled.EMPTY_BUFFER;
        // TCP/HTTP: 经通道级缓冲区写出，慢的本地服务只堆自己的队列，不再拖停整条隧道
        session.write(data);
    }
}
