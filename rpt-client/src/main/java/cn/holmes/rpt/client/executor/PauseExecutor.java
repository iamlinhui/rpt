package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.channel.ChannelHandlerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通道级背压：收到服务端的 TYPE_PAUSE 后暂停该通道的本地连接读取。
 */
public class PauseExecutor implements MessageExecutor {

    private static final Logger logger = LoggerFactory.getLogger(PauseExecutor.class);

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_PAUSE;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        ClientSession session = ClientSession.find(context.channel(), message.getMeta());
        if (session == null) {
            return;
        }
        session.pause();
        logger.debug("[pause] local channel {} paused by server backpressure", message.getMeta().getChannelId());
    }
}
