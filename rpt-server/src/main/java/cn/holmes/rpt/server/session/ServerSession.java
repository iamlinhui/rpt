package cn.holmes.rpt.server.session;

import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.ServerConfig;
import cn.holmes.rpt.base.mux.ChannelBuffer;
import cn.holmes.rpt.base.mux.Watermarks;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Server;
import cn.holmes.rpt.server.cache.ServerChannelCache;
import cn.holmes.rpt.server.cache.TrafficStatsCache;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;

/**
 * 服务端单个代理会话：统一承载外部连接的会话标识、路由元数据、隧道绑定、双向转发、通道级缓冲区与背压状态。
 * <p>
 * HTTP Keep-Alive 同一前端连接顺序承载多个后端会话时，每次切换都会创建新的 {@code ServerSession}
 * 并原子替换连接上的当前引用；所有操作通过 {@link #matches(String)} / {@link #isCurrent()} 与当前会话对齐，
 * 确保旧会话迟到的数据、背压信号或断开指令不会干扰新会话。
 */
public final class ServerSession {

    private static final AttributeKey<ServerSession> KEY = AttributeKey.valueOf("SERVER_SESSION");

    private final Channel localChannel;

    private final Channel serverChannel;

    private final String channelId;

    private final String serverId;

    private final String ruleKey;

    private final Meta dataMeta;

    private final ChannelBuffer buffer;

    private volatile boolean paused;

    private ServerSession(Channel localChannel, Channel serverChannel, String channelId, String ruleKey) {
        this.localChannel = localChannel;
        this.serverChannel = serverChannel;
        this.channelId = channelId;
        this.serverId = serverChannel.id().asLongText();
        this.ruleKey = ruleKey;
        this.dataMeta = Meta.routing(channelId, serverId);
        ServerConfig config = ConfigHolder.getServerConfig();
        Watermarks watermarks = config != null ? config.watermarks() : Watermarks.DEFAULT;
        this.buffer = new ChannelBuffer(localChannel, watermarks, this::signal);
    }

    public static ServerSession open(Channel localChannel, Channel serverChannel, String channelId, String ruleKey) {
        if (ruleKey != null) {
            localChannel.attr(Server.RULE_KEY).set(ruleKey);
        }
        ServerSession session = new ServerSession(localChannel, serverChannel, channelId, ruleKey);
        localChannel.attr(KEY).set(session);
        return session;
    }

    public static ServerSession of(Channel localChannel) {
        return localChannel != null ? localChannel.attr(KEY).get() : null;
    }

    public static Map<String, Channel> channelMap(Channel tunnel, Meta meta) {
        if (meta == null || meta.getServerId() == null || meta.getChannelId() == null) {
            return null;
        }
        String serverId = meta.getServerId();
        if (!Objects.equals(tunnel.attr(Server.SERVER_ID).get(), serverId)) {
            return null;
        }
        Channel serverChannel = ServerChannelCache.getServerChannelMap().get(serverId);
        return serverChannel != null ? serverChannel.attr(Server.CHANNELS).get() : null;
    }

    public static Channel locateChannel(Channel tunnel, Meta meta) {
        Map<String, Channel> channels = channelMap(tunnel, meta);
        return channels != null ? channels.get(meta.getChannelId()) : null;
    }

    public static ServerSession find(Channel tunnel, Meta meta) {
        Channel localChannel = locateChannel(tunnel, meta);
        if (localChannel == null || Objects.equals(ProxyType.UDP, localChannel.attr(Server.PROXY_TYPE).get())) {
            return null;
        }
        ServerSession session = of(localChannel);
        return session != null && session.matches(meta.getChannelId()) ? session : null;
    }

    public boolean matches(String id) {
        return channelId.equals(id);
    }

    public String ruleKey() {
        return ruleKey;
    }

    /**
     * 将共享隧道原子绑定到本会话；若期间外部连接已关闭或已被新会话替换则自动回滚并返回 false。
     */
    public boolean bindTunnel(Channel tunnel) {
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        Map<String, Channel> channelMap = serverChannel.attr(Server.CHANNELS).get();
        if (streamSet == null || channelMap == null || !localChannel.isActive() || !isCurrent()) {
            return false;
        }
        // 跨隧道原子占位，防止重复 ACK 覆盖 PROXY 并导致计数翻倍
        if (!localChannel.attr(Server.PROXY).compareAndSet(null, tunnel)) {
            return false;
        }
        // 先于 streamSet.add 记入活跃会话，保证并发 unbind()/remove 永远发生在 onSessionOpen 之后
        TrafficStatsCache.onSessionOpen(serverId, ruleKey);
        if (!streamSet.add(channelId)) {
            TrafficStatsCache.onSessionClose(serverId, ruleKey);
            localChannel.attr(Server.PROXY).compareAndSet(tunnel, null);
            return false;
        }
        if (!localChannel.isActive() || !isCurrent() || channelMap.get(channelId) != localChannel) {
            rollbackTunnelBinding(tunnel, streamSet);
            return false;
        }
        return true;
    }

    /**
     * 收到对端 TYPE_DISCONNECTED 时，按本会话自身的 ruleKey 解绑路由与隧道索引。
     *
     * @return true 表示本会话之前已绑定过数据隧道；false 表示建连阶段即失败
     */
    public boolean detachForRemoteDisconnect(Channel tunnel) {
        Map<String, Channel> channelMap = serverChannel.attr(Server.CHANNELS).get();
        if (channelMap != null) {
            channelMap.remove(channelId, localChannel);
        }
        Channel boundTunnel = localChannel.attr(Server.PROXY).getAndSet(null);
        Channel streamOwner = boundTunnel != null ? boundTunnel : tunnel;
        Set<String> streamSet = streamOwner != null ? streamOwner.attr(Server.STREAM_SET).get() : null;
        if (streamSet != null && streamSet.remove(channelId)) {
            TrafficStatsCache.onSessionClose(serverId, ruleKey);
        }
        return boundTunnel != null;
    }

    /**
     * 上行转发（外部连接 → 共享隧道）：记录入站统计并复用缓存的路由 Meta。
     */
    public void forward(Channel tunnel, ByteBuf data) {
        TrafficStatsCache.recordIn(serverId, ruleKey, data.readableBytes());
        tunnel.writeAndFlush(new Message(MessageType.TYPE_DATA, dataMeta, data));
    }

    /**
     * 下行写出（共享隧道 → 外部连接）：记录出站统计并经通道级水位线缓冲区排队写出。
     */
    public void write(ByteBuf data) {
        TrafficStatsCache.recordOut(serverId, ruleKey, data.readableBytes());
        buffer.write(data);
    }

    public void drain() {
        buffer.drain();
    }

    public void closeAfterDrain() {
        buffer.closeAfterDrain();
    }

    /**
     * 释放本会话缓冲区并解绑路由表与共享隧道。
     *
     * @return 在目标 EventLoop 上同步释放时被丢弃的未写出字节数
     */
    public long close() {
        long discarded = release();
        unbind();
        return discarded;
    }

    public void pause() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            if (!paused) {
                paused = true;
                TrafficStatsCache.recordBackpressure();
            }
            localChannel.config().setAutoRead(false);
        });
    }

    public void resume() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            paused = false;
            resumeReadIfAllowed(localChannel.attr(Server.PROXY).get());
        });
    }

    public void resumeReadIfAllowed(Channel tunnel) {
        if (!paused && tunnel != null && tunnel.isWritable()) {
            localChannel.config().setAutoRead(true);
        }
    }

    /**
     * 隧道可写性变化：切回外部连接 EventLoop 读取实时可写态，避免与 pause/resume/closeAfterDrain 竞态。
     */
    public void onTunnelWritabilityChanged() {
        runOnEventLoop(() -> {
            if (!localChannel.isActive() || !isCurrent()) {
                return;
            }
            Channel tunnel = localChannel.attr(Server.PROXY).get();
            if (tunnel == null) {
                return;
            }
            boolean writable = tunnel.isWritable();
            if (writable && paused) {
                return;
            }
            localChannel.config().setAutoRead(writable);
        });
    }

    private long release() {
        localChannel.attr(KEY).compareAndSet(this, null);
        paused = false;
        return buffer.release();
    }

    private void rollbackTunnelBinding(Channel tunnel, Set<String> streamSet) {
        if (streamSet.remove(channelId)) {
            TrafficStatsCache.onSessionClose(serverId, ruleKey);
        }
        localChannel.attr(Server.PROXY).compareAndSet(tunnel, null);
    }

    private void unbind() {
        Map<String, Channel> channelMap = serverChannel.attr(Server.CHANNELS).get();
        if (channelMap != null) {
            channelMap.remove(channelId, localChannel);
        }
        Channel tunnel = localChannel.attr(Server.PROXY).getAndSet(null);
        if (tunnel == null) {
            return;
        }
        Set<String> streamSet = tunnel.attr(Server.STREAM_SET).get();
        if (streamSet != null && streamSet.remove(channelId)) {
            TrafficStatsCache.onSessionClose(serverId, ruleKey);
        }
        if (tunnel.isActive()) {
            tunnel.writeAndFlush(new Message(MessageType.TYPE_DISCONNECTED, dataMeta, Unpooled.EMPTY_BUFFER));
        }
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

    private void signal(MessageType type) {
        if (!isCurrent()) {
            return;
        }
        Channel tunnel = localChannel.attr(Server.PROXY).get();
        if (tunnel == null || !tunnel.isActive()) {
            return;
        }
        if (type == MessageType.TYPE_PAUSE) {
            TrafficStatsCache.recordBackpressure();
        }
        tunnel.writeAndFlush(new Message(type, dataMeta, Unpooled.EMPTY_BUFFER));
    }
}
