package cn.holmes.rpt.client.handler;

import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import cn.holmes.rpt.base.utils.ChannelUtils;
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
import java.util.Set;

/**
 * 客户端 UDP 本地连接处理器
 */
public class UdpHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final Logger logger = LoggerFactory.getLogger(UdpHandler.class);

    private final Channel control;
    private final Channel tunnel;
    private final Meta dataMeta;
    private final InetSocketAddress target;

    public UdpHandler(Channel control, Channel tunnel, Meta dataMeta, InetSocketAddress target) {
        this.control = control;
        this.tunnel = tunnel;
        this.dataMeta = dataMeta;
        this.target = target;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        if (!control.isActive() || !tunnel.isActive() || channelMap == null || streamSet == null) {
            notifyDisconnectedIfControlActive();
            ctx.close();
            return;
        }
        String channelId = dataMeta.getChannelId();
        ctx.channel().config().setAutoRead(false);
        ctx.channel().attr(Client.TUNNEL).set(tunnel);
        ctx.channel().attr(Client.UDP_TARGET).set(target);
        streamSet.add(channelId);
        channelMap.put(channelId, ctx.channel());
        if (!control.isActive() || !tunnel.isActive()) {
            streamSet.remove(channelId);
            channelMap.remove(channelId, ctx.channel());
            ctx.channel().attr(Client.TUNNEL).set(null);
            ctx.channel().attr(Client.UDP_TARGET).set(null);
            notifyDisconnectedIfControlActive();
            ctx.close();
            return;
        }
        tunnel.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        ctx.channel().config().setAutoRead(true);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        if (!tunnel.isActive() || !tunnel.isWritable()) {
            return;
        }
        ByteBuf payload = ChannelUtils.compactCopy(ctx.alloc(), packet.content());
        tunnel.writeAndFlush(new Message(MessageType.TYPE_DATA, dataMeta, payload));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        Channel activeTunnel = ctx.channel().attr(Client.TUNNEL).getAndSet(null);
        String channelId = dataMeta.getChannelId();
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        if (channelMap != null) {
            channelMap.remove(channelId, ctx.channel());
        }
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        if (streamSet != null) {
            streamSet.remove(channelId);
        }
        if (activeTunnel != null && activeTunnel.isActive()) {
            activeTunnel.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.debug("[udp] local channel error, channelId={}: {}", dataMeta.getChannelId(), cause.getMessage());
        ctx.close();
    }

    private void notifyDisconnectedIfControlActive() {
        if (control.isActive()) {
            control.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }
}
