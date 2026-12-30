package cn.holmes.rpt.server.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.server.session.ServerSession;
import io.netty.channel.ChannelHandlerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通道级背压：收到 TYPE_PAUSE 后暂停该通道的外部连接读取。
 * <p>
 * UDP 本地通道按端口共享且不排队，不参与通道级背压。
 */
public class PauseExecutor implements MessageExecutor {

    private static final Logger logger = LoggerFactory.getLogger(PauseExecutor.class);

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_PAUSE;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        ServerSession session = ServerSession.find(context.channel(), message.getMeta());
        if (session == null) {
            return;
        }
        session.pause();
        logger.debug("[pause] channel {} paused by backpressure", message.getMeta().getChannelId());
    }
}
