package cn.holmes.rpt.client.handler;

import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.executor.MessageExecutorFactory;
import cn.holmes.rpt.base.utils.ChannelUtils;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.utils.Attributes.Client;
import cn.holmes.rpt.client.ClientApplication;
import cn.holmes.rpt.client.cache.TunnelPool;
import cn.holmes.rpt.client.session.ClientSession;
import io.netty.bootstrap.Bootstrap;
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
 * 服务器连接处理器：控制通道负责注册/重连，共享数据隧道承载多路复用会话
 */
public class ClientHandler extends SimpleChannelInboundHandler<Message> {

    private static final Logger logger = LoggerFactory.getLogger(ClientHandler.class);

    /**
     * 隧道级背压：隧道写缓冲区满时暂停其上所有通道的本地连接读取。
     * <p>
     * 恢复时跳过被通道级TYPE_PAUSE暂停的通道，否则会顶掉更细粒度的暂停。
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        propagateWritability(ctx.channel());
        super.channelWritabilityChanged(ctx);
    }

    private void propagateWritability(Channel tunnel) {
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        Channel control = tunnel.attr(Client.CONTROL).get();
        Map<String, Channel> channelMap = control != null ? control.attr(Client.CHANNELS).get() : null;
        if (streamSet == null || channelMap == null) {
            return;
        }
        boolean writable = tunnel.isWritable();
        for (String channelId : streamSet) {
            notifyWritabilityChanged(channelMap.get(channelId), writable);
        }
    }

    private void notifyWritabilityChanged(Channel localChannel, boolean writable) {
        if (localChannel == null) {
            return;
        }
        ClientSession session = ClientSession.of(localChannel);
        if (session != null) {
            session.onTunnelWritabilityChanged();
            return;
        }
        localChannel.config().setAutoRead(writable);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext context, Message message) throws Exception {
        MessageExecutor messageExecutor = MessageExecutorFactory.getMessageExecutor(message.getType());
        if (Objects.nonNull(messageExecutor)) {
            messageExecutor.execute(context, message);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Application<Bootstrap> application = ctx.channel().attr(Client.APPLICATION).getAndSet(null);
        if (Objects.nonNull(application)) {
            // 控制通道中断：关闭所有隧道与本地连接，整体重连
            logger.info("[client] connection to server lost, {}:{}", ConfigHolder.getClientConfig().getServerIp(), ConfigHolder.getClientConfig().getServerPort());
            TunnelPool.getInstance().closeAll();
            Optional.ofNullable(ctx.channel().attr(Client.CHANNELS).get()).ifPresent(this::clear);
            if (Boolean.TRUE.equals(ctx.channel().attr(Client.AUTH_FATAL).get())) {
                application.stop();
                return;
            }
            if (Boolean.TRUE.equals(ctx.channel().attr(Client.AUTH_REJECTED).get()) && application instanceof ClientApplication) {
                ((ClientApplication) application).reconnectAfterAuthRejection();
                return;
            }
            application.start(3);
            return;
        }
        // 共享数据隧道中断：关闭其上承载的会话本地连接，由隧道池自动补连
        logger.info("[client] shared data tunnel closed, current tunnel count: {}", TunnelPool.getInstance().size());
        Channel controlChannel = ctx.channel().attr(Client.CONTROL).get();
        Map<String, Channel> channelMap = Objects.nonNull(controlChannel) ? controlChannel.attr(Client.CHANNELS).get() : null;
        Set<String> streamSet = ctx.channel().attr(Client.STREAM_SET).getAndSet(null);
        if (Objects.nonNull(streamSet) && Objects.nonNull(channelMap)) {
            for (String channelId : streamSet) {
                close(channelMap.remove(channelId));
            }
        }
        TunnelPool.getInstance().onTunnelClosed(ctx.channel());
    }

    private void close(Channel localChannel) {
        if (localChannel == null || !localChannel.isActive()) {
            return;
        }
        localChannel.attr(Client.TUNNEL).set(null);
        // UDP DatagramChannel不接受原始byte[]写入，直接关闭
        if (localChannel.attr(Client.UDP_TARGET).getAndSet(null) != null) {
            localChannel.close();
            return;
        }
        // 隧道中断时流必然不完整，以RST告知本地服务传输失败，FIN会让截断的流被当成正常结束
        ChannelUtils.reset(localChannel);
    }

    private void clear(Map<String, Channel> channelMap) {
        channelMap.values().forEach(this::close);
        channelMap.clear();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.info("[client] connection to server error: {}", cause.getMessage());
        ctx.close();
    }
}
