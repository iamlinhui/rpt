package cn.holmes.rpt.client.executor;

import cn.holmes.rpt.base.config.ClientConfig;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.executor.MessageExecutor;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.StringUtils;
import cn.holmes.rpt.client.cache.TunnelPool;
import cn.holmes.rpt.client.handler.TcpHandler;
import cn.holmes.rpt.client.handler.UdpHandler;
import cn.holmes.rpt.client.transport.LocalConnector;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

public class ConnectedExecutor implements MessageExecutor {

    private static final Logger logger = LoggerFactory.getLogger(ConnectedExecutor.class);

    private final LocalConnector connector;

    public ConnectedExecutor() {
        this(LocalConnector.getInstance());
    }

    ConnectedExecutor(LocalConnector connector) {
        this.connector = connector;
    }

    @Override
    public MessageType getMessageType() {
        return MessageType.TYPE_CONNECTED;
    }

    @Override
    public void execute(ChannelHandlerContext context, Message message) {
        Meta meta = message.getMeta();
        if (meta == null) {
            return;
        }
        Channel control = context.channel();
        Meta dataMeta = meta.routingOnly();
        RemoteConfig target = resolveTarget(meta.getRemoteConfig(), dataMeta.getChannelId());
        if (target == null) {
            sendDisconnected(control, dataMeta);
            return;
        }
        // 轮询/选路选取共享隧道
        Channel tunnel = TunnelPool.getInstance().pick();
        if (tunnel == null) {
            sendDisconnected(control, dataMeta);
            return;
        }
        ChannelFuture future = openTarget(control, tunnel, dataMeta, target);
        if (future == null) {
            sendDisconnected(control, dataMeta);
            return;
        }
        future.addListener((ChannelFutureListener) result -> {
            if (!result.isSuccess()) {
                sendDisconnected(control, dataMeta);
            }
        });
    }

    private RemoteConfig resolveTarget(RemoteConfig remoteConfig, String channelId) {
        if (remoteConfig == null) {
            return null;
        }
        RemoteConfig resolved = remoteConfig;
        if (remoteConfig.getProxyType() == ProxyType.HTTP) {
            ClientConfig clientConfig = ConfigHolder.getClientConfig();
            String domain = remoteConfig.getDomain();
            resolved = clientConfig != null ? clientConfig.getHttpConfig(domain) : null;
            if (resolved == null) {
                logger.warn("[http] no local config for domain {}, rejecting session {}", domain, channelId);
                return null;
            }
        }
        if (!StringUtils.hasText(resolved.getLocalIp()) || resolved.getLocalPort() <= 0 || resolved.getLocalPort() > 65535) {
            logger.warn("[connect] invalid local target {}:{}, rejecting session {}", resolved.getLocalIp(), resolved.getLocalPort(), channelId);
            return null;
        }
        return resolved;
    }

    private ChannelFuture openTarget(Channel control, Channel tunnel, Meta dataMeta, RemoteConfig target) {
        if (target.getProxyType() != ProxyType.UDP) {
            return connector.connectTcp(target.getLocalIp(), target.getLocalPort(), new TcpHandler(control, tunnel, dataMeta));
        }
        InetSocketAddress udpTarget = new InetSocketAddress(target.getLocalIp(), target.getLocalPort());
        if (udpTarget.isUnresolved()) {
            logger.warn("[udp] unresolved local target {}:{}, rejecting session {}", target.getLocalIp(), target.getLocalPort(), dataMeta.getChannelId());
            return null;
        }
        return connector.bindUdp(new UdpHandler(control, tunnel, dataMeta, udpTarget));
    }

    private void sendDisconnected(Channel control, Meta dataMeta) {
        control.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
    }
}
