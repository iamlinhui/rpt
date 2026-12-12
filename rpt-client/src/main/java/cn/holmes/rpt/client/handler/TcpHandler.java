package cn.holmes.rpt.client.handler;

import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 客户端TCP本地连接处理器
 */
public class TcpHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger logger = LoggerFactory.getLogger(TcpHandler.class);

    private final Channel control;
    private final Channel tunnel;
    private final Meta meta;
    private final Meta dataMeta;

    public TcpHandler(Channel control, Channel tunnel, Meta meta) {
        this.control = control;
        this.tunnel = tunnel;
        this.meta = meta;
        this.dataMeta = new Meta().setChannelId(meta.getChannelId()).setServerId(meta.getServerId());
    }

    /**
     * 本地连接恢复可写：只排空本通道积压，不再停整条隧道（原实现是队头阻塞的根源）
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        // 本地连接恢复可写时排空积压
        ChannelBuffer buffer = ctx.channel().attr(Client.BUFFER).get();
        if (Objects.nonNull(buffer)) {
            buffer.drain();
        }
        super.channelWritabilityChanged(ctx);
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
        // 供通道级缓冲区回调构造PAUSE/RESUME的Meta
        ctx.channel().attr(Client.CHANNEL_ID).set(meta.getChannelId());
        ctx.channel().attr(Client.SERVER_ID).set(meta.getServerId());
        streamSet.add(meta.getChannelId());
        channelMap.put(meta.getChannelId(), ctx.channel());
        if (!control.isActive() || !tunnel.isActive()) {
            streamSet.remove(meta.getChannelId());
            channelMap.remove(meta.getChannelId(), ctx.channel());
            ctx.channel().attr(Client.TUNNEL).set(null);
            ctx.close();
            return;
        }
        send(tunnel, MessageType.TYPE_CONNECTED, Unpooled.EMPTY_BUFFER);
        ctx.channel().config().setAutoRead(true);
    }


    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
        if (!tunnel.isActive()) {
            ctx.close();
            return;
        }
        send(tunnel, MessageType.TYPE_DATA, buf.retain());
    }


    /**
     * 连接断开
     */
    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        // 本地连接断开时释放积压，防止ByteBuf泄漏
        ChannelBuffer buffer = ctx.channel().attr(Client.BUFFER).getAndSet(null);
        if (Objects.nonNull(buffer)) {
            buffer.release();
        }
        ctx.channel().attr(Client.PAUSED).set(null);
        Channel activeTunnel = ctx.channel().attr(Client.TUNNEL).getAndSet(null);
        Optional.ofNullable(control.attr(Client.CHANNELS).get()).ifPresent(channelMap -> channelMap.remove(meta.getChannelId(), ctx.channel()));
        Optional.ofNullable(tunnel.attr(Client.STREAM_SET).get()).ifPresent(streamSet -> streamSet.remove(meta.getChannelId()));
        if (Objects.nonNull(activeTunnel) && activeTunnel.isActive()) {
            send(activeTunnel, MessageType.TYPE_DISCONNECTED, Unpooled.EMPTY_BUFFER);
        }
    }

    /**
     * 连接异常
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.debug("[tcp] local channel error, channelId={}: {}", meta.getChannelId(), cause.getMessage());
        ctx.close();
    }

    private void send(Channel tunnel, MessageType type, ByteBuf data) {
        tunnel.writeAndFlush(new Message(type, dataMeta, data));
    }
}
