package cn.holmes.rpt.client.handler;

import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 客户端 TCP 本地连接处理器：将本地通道的绑定、双向转发与背压委托给 {@link ClientSession}。
 */
public class TcpHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger logger = LoggerFactory.getLogger(TcpHandler.class);

    private final Channel control;
    private final Channel tunnel;
    private final Meta dataMeta;
    private ClientSession session;

    public TcpHandler(Channel control, Channel tunnel, Meta dataMeta) {
        this.control = control;
        this.tunnel = tunnel;
        this.dataMeta = dataMeta;
    }

    /**
     * 本地连接恢复可写：只排空本通道积压，不再停整条隧道（原实现是队头阻塞的根源）
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (session != null) {
            session.drain();
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        session = ClientSession.bind(ctx.channel(), control, tunnel, dataMeta);
        if (session == null) {
            notifyDisconnectedIfControlActive();
            ctx.close();
            return;
        }
        session.activate();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) {
        if (session == null) {
            ctx.close();
            return;
        }
        session.forward(buf.retain());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (session != null) {
            session.close();
            session = null;
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.debug("[tcp] local channel error, channelId={}: {}", dataMeta.getChannelId(), cause.getMessage());
        ctx.close();
    }

    private void notifyDisconnectedIfControlActive() {
        if (control.isActive()) {
            control.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }
}
