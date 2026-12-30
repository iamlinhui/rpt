package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import cn.holmes.rpt.client.ClientApplication;
import cn.holmes.rpt.client.cache.TunnelPool;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandlerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public class AuthExecutor implements MessageExecutor {

    private final Logger logger = LoggerFactory.getLogger(AuthExecutor.class);

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_AUTH;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        if (meta == null) {
            return;
        }
        List<String> results = Optional.ofNullable(meta.getRemoteResult()).orElse(Collections.emptyList());
        for (String remoteResult : results) {
            logger.info(remoteResult);
        }
        if (meta.isConnection()) {
            logger.info("[auth] connected successfully, clientKey: {}", meta.getClientKey());
            Application<Bootstrap> application = context.channel().attr(Client.APPLICATION).get();
            if (application instanceof ClientApplication) {
                ((ClientApplication) application).resetAuthBackoff();
            }
            context.channel().attr(Client.CHANNELS).setIfAbsent(new ConcurrentHashMap<>(1024));
            TunnelPool.getInstance().init(context.channel(), meta.getServerId());
            return;
        }
        boolean fatal = results.stream().anyMatch(r -> r != null && r.contains("Invalid client key"));
        if (fatal) {
            context.channel().attr(Client.AUTH_FATAL).set(true);
            logger.error("[auth] invalid clientKey {}, stopping reconnect", meta.getClientKey());
        } else {
            context.channel().attr(Client.AUTH_REJECTED).set(true);
            logger.warn("[auth] connection rejected, clientKey: {}", meta.getClientKey());
        }
    }
}
