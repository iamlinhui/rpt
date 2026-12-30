package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.channel.ChannelHandlerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通道级背压恢复：收到服务端的 TYPE_RESUME 后恢复该通道的本地连接读取。
 */
public class ResumeExecutor implements MessageExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ResumeExecutor.class);

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_RESUME;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        ClientSession session = ClientSession.find(context.channel(), message.getMeta());
        if (session == null) {
            return;
        }
        session.resume();
        logger.debug("[resume] local channel {} resumed by server", message.getMeta().getChannelId());
    }
}
