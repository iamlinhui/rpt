package cn.holmes.rpt.client.session;

import cn.holmes.rpt.base.config.ClientConfig;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.mux.Watermarks;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;

/**
 * 客户端单个本地代理会话：统一承载本地连接的路由登记、双向转发、通道级缓冲区与背压状态。
 */
public final class ClientSession {

    private static final AttributeKey<ClientSession> KEY = AttributeKey.valueOf("CLIENT_SESSION");

    private final Channel localChannel;

    private final Channel control;

    private final Channel tunnel;

    private final Meta dataMeta;

    private final ChannelBuffer buffer;

    private volatile boolean paused;

    private ClientSession(Channel localChannel, Channel control, Channel tunnel, Meta dataMeta) {
        this.localChannel = localChannel;
        this.control = control;
        this.tunnel = tunnel;
        this.dataMeta = dataMeta;
        ClientConfig config = ConfigHolder.getClientConfig();
        Watermarks watermarks = config != null ? config.watermarks() : Watermarks.DEFAULT;
        this.buffer = new ChannelBuffer(localChannel, watermarks, this::signal);
    }

    /**
     * 登记本地连接到控制通道与共享隧道；若期间控制通道或隧道已失效则自动回滚并返回 null。
     */
    public static ClientSession bind(Channel localChannel, Channel control, Channel tunnel, Meta dataMeta) {
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        if (!control.isActive() || !tunnel.isActive() || channelMap == null || streamSet == null) {
            return null;
        }
        String channelId = dataMeta.getChannelId();
        localChannel.config().setAutoRead(false);
        localChannel.attr(Client.TUNNEL).set(tunnel);
        ClientSession session = new ClientSession(localChannel, control, tunnel, dataMeta);
        localChannel.attr(KEY).set(session);
        streamSet.add(channelId);
        channelMap.put(channelId, localChannel);
        if (!control.isActive() || !tunnel.isActive()) {
            session.rollback(channelMap, streamSet, channelId);
            return null;
        }
        return session;
    }

    public static ClientSession of(Channel localChannel) {
        return localChannel != null ? localChannel.attr(KEY).get() : null;
    }

    public static Channel locateChannel(Channel tunnel, Meta meta) {
        if (meta == null || meta.getChannelId() == null) {
            return null;
        }
        Channel control = tunnel.attr(Client.CONTROL).get();
        Map<String, Channel> channels = (control != null ? control : tunnel).attr(Client.CHANNELS).get();
        return channels != null ? channels.get(meta.getChannelId()) : null;
    }

    public static Channel removeChannel(Channel tunnel, Meta meta) {
        if (meta == null || meta.getChannelId() == null) {
            return null;
        }
        Channel control = tunnel.attr(Client.CONTROL).get();
        Map<String, Channel> channels = (control != null ? control : tunnel).attr(Client.CHANNELS).get();
        return channels != null ? channels.remove(meta.getChannelId()) : null;
    }

    public static ClientSession find(Channel tunnel, Meta meta) {
        Channel localChannel = locateChannel(tunnel, meta);
        if (localChannel == null || !localChannel.isActive() || localChannel.attr(Client.UDP_TARGET).get() != null) {
            return null;
        }
        return of(localChannel);
    }

    public void activate() {
        tunnel.writeAndFlush(new Message(MessageType.TYPE_CONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        Channel activeTunnel = localChannel.attr(Client.TUNNEL).get();
        if (!paused && activeTunnel != null && activeTunnel.isWritable()) {
            localChannel.config().setAutoRead(true);
        }
    }

    /**
     * 上行转发（本地服务 → 共享隧道）。
     * <p>
     * 若会话已因服务端 TYPE_DISCONNECTED 进入排空关闭（TUNNEL 已解绑），仅释放数据并停读，
     * 不主动关闭连接以免截断正在排空的下行数据；若隧道已断开则直接关闭本地连接。
     */
    public void forward(ByteBuf data) {
        Channel activeTunnel = localChannel.attr(Client.TUNNEL).get();
        if (activeTunnel == null) {
            data.release();
            localChannel.config().setAutoRead(false);
            return;
        }
        if (!activeTunnel.isActive()) {
            data.release();
            localChannel.close();
            return;
        }
        activeTunnel.writeAndFlush(new Message(MessageType.TYPE_DATA, dataMeta, data));
    }

    public void write(ByteBuf data) {
        buffer.write(data);
    }

    public void drain() {
        buffer.drain();
    }

    /**
     * 收到服务端 TYPE_DISCONNECTED：解绑路由与隧道索引，并在排空本地积压后关闭。
     */
    public void onRemoteDisconnected() {
        String channelId = dataMeta.getChannelId();
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        if (channelMap != null) {
            channelMap.remove(channelId, localChannel);
        }
        Channel boundTunnel = localChannel.attr(Client.TUNNEL).getAndSet(null);
        Set<String> streamSet = (boundTunnel != null ? boundTunnel : tunnel).attr(Client.STREAM_SET).get();
        if (streamSet != null) {
            streamSet.remove(channelId);
        }
        buffer.closeAfterDrain();
    }

    /**
     * 释放缓冲区并解绑控制通道与共享隧道；若隧道仍活跃则通知服务端结束该会话。
     */
    public void close() {
        localChannel.attr(KEY).compareAndSet(this, null);
        paused = false;
        buffer.release();
        Channel activeTunnel = localChannel.attr(Client.TUNNEL).getAndSet(null);
        String channelId = dataMeta.getChannelId();
        Map<String, Channel> channelMap = control.attr(Client.CHANNELS).get();
        if (channelMap != null) {
            channelMap.remove(channelId, localChannel);
        }
        Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
        if (streamSet != null) {
            streamSet.remove(channelId);
        }
        if (activeTunnel != null && activeTunnel.isActive()) {
            activeTunnel.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }

    public void pause() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            paused = true;
            localChannel.config().setAutoRead(false);
        });
    }

    public void resume() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            paused = false;
            // 通道级标记清除后，仅在隧道仍绑定且可写时恢复读取，避免顶掉隧道级背压或唤醒排空中的连接
            Channel activeTunnel = localChannel.attr(Client.TUNNEL).get();
            if (activeTunnel != null && activeTunnel.isWritable()) {
                localChannel.config().setAutoRead(true);
            }
        });
    }

    /**
     * 隧道可写性变化：切回本地连接 EventLoop 读取实时可写态，避免与 pause/resume/closeAfterDrain 竞态。
     */
    public void onTunnelWritabilityChanged() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            Channel activeTunnel = localChannel.attr(Client.TUNNEL).get();
            if (activeTunnel == null) {
                return;
            }
            boolean writable = activeTunnel.isWritable();
            if (writable && paused) {
                return;
            }
            localChannel.config().setAutoRead(writable);
        });
    }

    private boolean isCurrent() {
        return localChannel.attr(KEY).get() == this;
    }

    private void runOnEventLoop(Runnable task) {
        if (localChannel.eventLoop().inEventLoop()) {
            task.run();
            return;
        }
        try {
            localChannel.eventLoop().execute(task);
        } catch (RejectedExecutionException ignored) {
            // eventLoop 关闭中，连接随之关闭
        }
    }

    private void rollback(Map<String, Channel> channelMap, Set<String> streamSet, String channelId) {
        streamSet.remove(channelId);
        channelMap.remove(channelId, localChannel);
        localChannel.attr(KEY).compareAndSet(this, null);
        localChannel.attr(Client.TUNNEL).set(null);
        buffer.release();
    }

    private void signal(MessageType type) {
        if (!isCurrent()) {
            return;
        }
        Channel activeTunnel = localChannel.attr(Client.TUNNEL).get();
        if (activeTunnel != null && activeTunnel.isActive()) {
            activeTunnel.writeAndFlush(new Message(type, dataMeta, Unpooled.EMPTY_BUFFER));
        }
    }
}
