package cn.holmes.rpt.client.cache;

import cn.holmes.rpt.base.bootstrap.Application;
import cn.holmes.rpt.base.config.ClientConfig;
import cn.holmes.rpt.base.config.ConfigHolder;
import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.utils.Attributes.Client;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 共享数据隧道池：控制通道认证成功后建立n条常驻隧道，
 * k个外部会话通过channelId复用这n条隧道（可写优先 + 最少连接 + 轮询破平）。
 * 隧道断开自动补连，控制通道断开时全部关闭；generation 隔离防止僵尸隧道混入新池。
 */
public class TunnelPool {

    private static final Logger logger = LoggerFactory.getLogger(TunnelPool.class);

    private TunnelPool() {
    }

    private static final TunnelPool INSTANCE = new TunnelPool();

    /**
     * 补连退避上限（秒）
     */
    private static final int RECONNECT_BACKOFF_LIMIT = 30;

    private final List<Channel> tunnels = new CopyOnWriteArrayList<>();

    private final AtomicInteger roundRobin = new AtomicInteger();

    private final Object poolLock = new Object();

    private long generation = 0;

    public static TunnelPool getInstance() {
        return INSTANCE;
    }

    /**
     * 初始化n条共享隧道
     */
    public void init(Channel control, String serverId) {
        List<Channel> stale;
        long gen;
        synchronized (poolLock) {
            gen = ++generation;
            stale = new ArrayList<>(tunnels);
            tunnels.clear();
        }
        for (Channel old : stale) {
            old.attr(Client.CONTROL).set(null);
            old.close();
        }
        control.attr(Client.SERVER_ID).set(serverId);
        int tunnelCount = Math.max(1, Math.min(ConfigHolder.getClientConfig().getTunnelCount(), 16));
        logger.info("[tunnel] establishing {} shared data tunnels", tunnelCount);
        for (int i = 0; i < tunnelCount; i++) {
            connect(control, serverId, gen, 0);
        }
    }

    /**
     * 可写优先 + 最少连接 + 轮询破平选取一条活跃隧道
     */
    public Channel pick() {
        Channel[] snapshot = tunnels.toArray(new Channel[0]);
        int size = snapshot.length;
        if (size == 0) {
            return null;
        }
        int start = Math.floorMod(roundRobin.getAndIncrement(), size);
        Channel bestWritable = null;
        int bestWritableLoad = Integer.MAX_VALUE;
        Channel bestFallback = null;
        int bestFallbackLoad = Integer.MAX_VALUE;
        for (int i = 0; i < size; i++) {
            Channel tunnel = snapshot[(start + i) % size];
            if (!tunnel.isActive()) {
                continue;
            }
            Set<String> streamSet = tunnel.attr(Client.STREAM_SET).get();
            int load = streamSet != null ? streamSet.size() : 0;
            if (tunnel.isWritable()) {
                if (load < bestWritableLoad) {
                    bestWritable = tunnel;
                    bestWritableLoad = load;
                    if (load == 0) {
                        return bestWritable;
                    }
                }
            } else if (load < bestFallbackLoad) {
                bestFallback = tunnel;
                bestFallbackLoad = load;
            }
        }
        return bestWritable != null ? bestWritable : bestFallback;
    }

    /**
     * 隧道断开回调：移出池并在控制通道存活且属于当前代际时自动补连
     */
    public void onTunnelClosed(Channel tunnel) {
        Channel control = tunnel.attr(Client.CONTROL).getAndSet(null);
        long gen;
        synchronized (poolLock) {
            if (!tunnels.remove(tunnel)) {
                return;
            }
            gen = generation;
        }
        if (Objects.isNull(control) || !control.isActive()) {
            return;
        }
        String serverId = control.attr(Client.SERVER_ID).get();
        if (Objects.isNull(serverId)) {
            return;
        }
        control.eventLoop().schedule(() -> connect(control, serverId, gen, 3), 3, TimeUnit.SECONDS);
    }

    /**
     * 控制通道断开时关闭所有隧道并推进代际，拒绝在途僵尸隧道
     */
    public void closeAll() {
        List<Channel> toClose;
        synchronized (poolLock) {
            generation++;
            toClose = new ArrayList<>(tunnels);
            tunnels.clear();
        }
        for (Channel tunnel : toClose) {
            tunnel.attr(Client.CONTROL).set(null);
            tunnel.close();
        }
    }

    public int size() {
        return tunnels.size();
    }

    private void connect(Channel control, String serverId, long gen, int backoff) {
        if (!control.isActive()) {
            return;
        }
        synchronized (poolLock) {
            if (gen != generation) {
                return;
            }
        }
        ClientConfig clientConfig = ConfigHolder.getClientConfig();
        Application<Bootstrap> application = control.attr(Client.APPLICATION).get();
        if (application == null) {
            return;
        }
        Bootstrap bootstrap = application.bootstrap();
        bootstrap.connect(clientConfig.getServerIp(), clientConfig.getServerPort()).addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                handleConnectFailure(control, serverId, gen, backoff, future.cause());
                return;
            }
            Channel tunnel = future.channel();
            if (!isCurrentGeneration(control, gen)) {
                tunnel.close();
                return;
            }
            tunnel.attr(Client.CONTROL).set(control);
            tunnel.attr(Client.STREAM_SET).setIfAbsent(ConcurrentHashMap.newKeySet());
            // 先于入池写出 TYPE_TUNNEL，保证服务端在该隧道收到任何 TYPE_CONNECTED 前先完成归属注册
            Message message = new Message();
            message.setType(MessageType.TYPE_TUNNEL);
            message.setMeta(new Meta().setClientKey(clientConfig.getClientKey()).setServerId(serverId));
            tunnel.writeAndFlush(message);
            int currentCount;
            synchronized (poolLock) {
                if (gen != generation || !control.isActive()) {
                    tunnel.close();
                    return;
                }
                tunnels.add(tunnel);
                currentCount = tunnels.size();
            }
            logger.info("[tunnel] shared data tunnel established, current count: {}", currentCount);
        });
    }

    private boolean isCurrentGeneration(Channel control, long gen) {
        if (!control.isActive()) {
            return false;
        }
        synchronized (poolLock) {
            return gen == generation;
        }
    }

    private void handleConnectFailure(Channel control, String serverId, long gen, int backoff, Throwable cause) {
        if (!isCurrentGeneration(control, gen)) {
            return;
        }
        int retryTime = Math.min(backoff + 3, RECONNECT_BACKOFF_LIMIT);
        logger.info("[tunnel] failed to establish shared data tunnel: {}, retrying in {}s", cause.getMessage(), retryTime);
        control.eventLoop().schedule(() -> connect(control, serverId, gen, retryTime), retryTime, TimeUnit.SECONDS);
    }
}
