package cn.holmes.rpt.client.handler;

import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 客户端UDP本地连接处理器
 */
public class UdpHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final Logger logger = LoggerFactory.getLogger(UdpHandler.class);

    private final Channel control;
    private final Channel tunnel;
    private final Meta meta;
    private final Meta dataMeta;

    public UdpHandler(Channel control, Channel tunnel, Meta meta) {
        this.control = control;
        this.tunnel = tunnel;
        this.meta = meta;
        this.dataMeta = new Meta().setChannelId(meta.getChannelId()).setServerId(meta.getServerId());
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        if (!control.isActive() || !tunnel.isActive() || channelMap == null || streamSet == null) {
            ctx.close();
            return;
        }
        ctx.channel().config().setAutoRead(false);
        ctx.channel().attr(Client.TUNNEL).set(tunnel);
        streamSet.add(meta.getChannelId());
        channelMap.put(meta.getChannelId(), ctx.channel());
        RemoteConfig remoteConfig = meta.getRemoteConfig();
        // 设置UDP目标地址，用于DataExecutor将数据发送到本地服务
        ctx.channel().attr(Client.UDP_TARGET).set(new InetSocketAddress(remoteConfig.getLocalIp(), remoteConfig.getLocalPort()));
        if (!control.isActive() || !tunnel.isActive()) {
            streamSet.remove(meta.getChannelId());
            channelMap.remove(meta.getChannelId(), ctx.channel());
            ctx.channel().attr(Client.TUNNEL).set(null);
            ctx.close();
            return;
        }
        tunnel.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        ctx.channel().config().setAutoRead(true);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) throws Exception {
        if (!tunnel.isActive() || !tunnel.isWritable()) {
            return;
        }
        ByteBuf data = packet.content();
        int size = data.readableBytes();
        ByteBuf payload;
        if (size == 0) {
            payload = Unpooled.EMPTY_BUFFER;
        } else if (data.capacity() > Math.max(2048, size * 2)) {
            payload = ctx.alloc().buffer(size);
            payload.writeBytes(data, data.readerIndex(), size);
        } else {
            payload = data.retainedDuplicate();
        }
        tunnel.writeAndFlush(new Message(MessageType.TYPE_DATA, dataMeta, payload));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Channel activeTunnel = ctx.channel().attr(Client.TUNNEL).getAndSet(null);
        Optional.ofNullable(control.attr(Client.CHANNELS).get()).ifPresent(channelMap -> channelMap.remove(meta.getChannelId(), ctx.channel()));
        Optional.ofNullable(tunnel.attr(Client.STREAM_SET).get()).ifPresent(streamSet -> streamSet.remove(meta.getChannelId()));
        if (Objects.nonNull(activeTunnel) && activeTunnel.isActive()) {
            activeTunnel.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.debug("[udp] local channel error, channelId={}: {}", meta.getChannelId(), cause.getMessage());
        ctx.close();
    }
}
