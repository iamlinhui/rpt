package cn.holmes.rpt.server.cache;

import cn.holmes.rpt.base.config.ProxyType;
import cn.holmes.rpt.base.config.RemoteConfig;
import cn.holmes.rpt.base.utils.StringUtils;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * 服务端流量与会话统计中心（热路径无锁，支持全局 / 在线客户端 / 代理规则三层统计）。
 * <p>
 * 仅保留在线客户端及其规则统计，客户端断开后立即清理以保持内存恒定。
 */
public final class TrafficStatsCache {

    public static final int SPEED_WINDOW_SECONDS = 5;
    public static final int HISTORY_BUCKETS = 60;
    public static final int HISTORY_STEP_SECONDS = 2;

    private static final LongSupplier SYSTEM_CLOCK = () -> System.currentTimeMillis() / 1000L;
    private static volatile LongSupplier clock = SYSTEM_CLOCK;

    private static final long START_TIME = System.currentTimeMillis();
    private static final LongAdder GLOBAL_SESSIONS = new LongAdder();
    private static final LongAdder CONNECT_FAILURES = new LongAdder();
    private static final LongAdder BACKPRESSURE_EVENTS = new LongAdder();
    private static final LongAdder AUTH_FAILURES = new LongAdder();
    private static final TrafficMeter GLOBAL_TRAFFIC = new TrafficMeter();
    private static final RingWindow GLOBAL_HISTORY = new RingWindow(HISTORY_BUCKETS, HISTORY_STEP_SECONDS);
    private static final Map<String, ClientStats> CLIENTS = new ConcurrentHashMap<>();

    private TrafficStatsCache() {
    }

    // ==================== Public Snapshots ====================

    public static final class TrendPoint {
        public final long ts;
        public final long speedIn;
        public final long speedOut;

        TrendPoint(long ts, long speedIn, long speedOut) {
            this.ts = ts;
            this.speedIn = speedIn;
            this.speedOut = speedOut;
        }
    }

    public static final class RuleSnapshot {
        public final String ruleKey;
        public final ProxyType proxyType;
        public final String target;
        public final int remotePort;
        public final String domain;
        public final String description;
        public final boolean authEnabled;
        public final long activeSessions;
        public final long totalSessions;
        public final long bytesIn;
        public final long bytesOut;
        public final long speedIn;
        public final long speedOut;

        RuleSnapshot(RuleStats rule, long nowSeconds) {
            RuleMeta m = rule.meta;
            long[] sp = rule.traffic.speed(nowSeconds);
            this.ruleKey = rule.ruleKey;
            this.proxyType = m.proxyType;
            this.target = m.target;
            this.remotePort = m.remotePort;
            this.domain = m.domain;
            this.description = m.description;
            this.authEnabled = m.authEnabled;
            this.activeSessions = rule.sessions.active();
            this.totalSessions = rule.sessions.total();
            this.bytesIn = rule.traffic.bytesIn();
            this.bytesOut = rule.traffic.bytesOut();
            this.speedIn = sp[0];
            this.speedOut = sp[1];
        }
    }

    public static final class ClientSnapshot {
        static final ClientSnapshot EMPTY = new ClientSnapshot();

        public final long activeSessions;
        public final long totalSessions;
        public final long bytesIn;
        public final long bytesOut;
        public final long speedIn;
        public final long speedOut;
        public final List<RuleSnapshot> rules;

        private ClientSnapshot() {
            this.activeSessions = 0;
            this.totalSessions = 0;
            this.bytesIn = 0;
            this.bytesOut = 0;
            this.speedIn = 0;
            this.speedOut = 0;
            this.rules = Collections.emptyList();
        }

        ClientSnapshot(ClientStats client, long nowSeconds) {
            long[] sp = client.traffic.speed(nowSeconds);
            List<RuleSnapshot> list = new ArrayList<>(client.rules.size());
            for (RuleStats rule : client.rules.values()) {
                list.add(new RuleSnapshot(rule, nowSeconds));
            }
            this.activeSessions = client.sessions.active();
            this.totalSessions = client.sessions.total();
            this.bytesIn = client.traffic.bytesIn();
            this.bytesOut = client.traffic.bytesOut();
            this.speedIn = sp[0];
            this.speedOut = sp[1];
            this.rules = Collections.unmodifiableList(list);
        }
    }

    public static final class GlobalSnapshot {
        public final long uptimeMs;
        public final long totalSessions;
        public final long bytesIn;
        public final long bytesOut;
        public final long speedIn;
        public final long speedOut;
        public final long connectFailures;
        public final long backpressureEvents;
        public final long authFailures;
        public final List<TrendPoint> history;

        GlobalSnapshot(long nowSeconds) {
            long[] sp = GLOBAL_TRAFFIC.speed(nowSeconds);
            this.uptimeMs = System.currentTimeMillis() - START_TIME;
            this.totalSessions = GLOBAL_SESSIONS.sum();
            this.bytesIn = GLOBAL_TRAFFIC.bytesIn();
            this.bytesOut = GLOBAL_TRAFFIC.bytesOut();
            this.speedIn = sp[0];
            this.speedOut = sp[1];
            this.connectFailures = CONNECT_FAILURES.sum();
            this.backpressureEvents = BACKPRESSURE_EVENTS.sum();
            this.authFailures = AUTH_FAILURES.sum();
            this.history = Collections.unmodifiableList(GLOBAL_HISTORY.history(nowSeconds));
        }
    }

    // ==================== Write & Query API ====================

    public static String ruleKey(ProxyType proxyType, int remotePort, String domain) {
        if (proxyType == ProxyType.HTTP) {
            return "HTTP:" + normalizeDomain(domain);
        }
        return (proxyType != null ? proxyType.name() : ProxyType.TCP.name()) + ":" + remotePort;
    }

    public static void registerClient(String serverId, List<RemoteConfig> remoteConfigs) {
        if (!isOnline(serverId)) {
            return;
        }
        ClientStats client = CLIENTS.computeIfAbsent(serverId, k -> new ClientStats());
        if (remoteConfigs == null) {
            return;
        }
        for (RemoteConfig rc : remoteConfigs) {
            if (rc == null) {
                continue;
            }
            RuleMeta meta = RuleMeta.fromConfig(rc);
            String key = ruleKey(meta.proxyType, meta.remotePort, meta.domain);
            RuleStats rule = client.rules.get(key);
            if (rule == null) {
                client.rules.putIfAbsent(key, new RuleStats(key, meta));
            } else {
                rule.meta = meta;
            }
        }
    }

    public static void onSessionOpen(String serverId, String ruleKey) {
        if (!isOnline(serverId)) {
            return;
        }
        GLOBAL_SESSIONS.increment();
        ClientStats client = CLIENTS.computeIfAbsent(serverId, k -> new ClientStats());
        client.sessions.open();
        if (ruleKey != null) {
            client.rule(ruleKey).sessions.open();
        }
    }

    public static void onSessionClose(String serverId, String ruleKey) {
        ClientStats client = serverId != null ? CLIENTS.get(serverId) : null;
        if (client == null) {
            return;
        }
        client.sessions.close();
        if (ruleKey != null) {
            RuleStats rule = client.rules.get(ruleKey);
            if (rule != null) {
                rule.sessions.close();
            }
        }
    }

    public static void recordIn(String serverId, String ruleKey, int bytes) {
        record(serverId, ruleKey, bytes, true);
    }

    public static void recordOut(String serverId, String ruleKey, int bytes) {
        record(serverId, ruleKey, bytes, false);
    }

    public static void recordConnectFailure() {
        CONNECT_FAILURES.increment();
    }

    public static void recordBackpressure() {
        BACKPRESSURE_EVENTS.increment();
    }

    public static void recordAuthFailure() {
        AUTH_FAILURES.increment();
    }

    public static long activeSessions(String serverId) {
        ClientStats client = serverId != null ? CLIENTS.get(serverId) : null;
        return client != null ? client.sessions.active() : 0L;
    }

    public static ClientSnapshot clientSnapshot(String serverId) {
        ClientStats client = serverId != null ? CLIENTS.get(serverId) : null;
        return client == null ? ClientSnapshot.EMPTY : new ClientSnapshot(client, clock.getAsLong());
    }

    public static GlobalSnapshot globalSnapshot() {
        return new GlobalSnapshot(clock.getAsLong());
    }

    public static void remove(String serverId) {
        if (serverId != null) {
            CLIENTS.remove(serverId);
        }
    }

    public static void reset() {
        clock = SYSTEM_CLOCK;
        GLOBAL_SESSIONS.reset();
        CONNECT_FAILURES.reset();
        BACKPRESSURE_EVENTS.reset();
        AUTH_FAILURES.reset();
        GLOBAL_TRAFFIC.clear();
        GLOBAL_HISTORY.clear();
        CLIENTS.clear();
    }

    static void setClockForTest(LongSupplier secondsClock) {
        clock = secondsClock != null ? secondsClock : SYSTEM_CLOCK;
    }

    private static void record(String serverId, String ruleKey, int bytes, boolean inbound) {
        if (bytes <= 0 || !isOnline(serverId)) {
            return;
        }
        long now = clock.getAsLong();
        GLOBAL_TRAFFIC.record(now, bytes, inbound);
        GLOBAL_HISTORY.record(now, bytes, inbound);

        ClientStats client = CLIENTS.computeIfAbsent(serverId, k -> new ClientStats());
        client.traffic.record(now, bytes, inbound);
        if (ruleKey != null) {
            client.rule(ruleKey).traffic.record(now, bytes, inbound);
        }
    }

    private static boolean isOnline(String serverId) {
        return serverId != null && ServerChannelCache.getServerChannelMap().containsKey(serverId);
    }

    private static String normalizeDomain(String domain) {
        return domain != null ? domain.toLowerCase(Locale.ROOT) : "";
    }

    // ==================== Internal Lock-Free Building Blocks ====================

    private static final class ClientStats {
        final SessionCounter sessions = new SessionCounter();
        final TrafficMeter traffic = new TrafficMeter();
        final Map<String, RuleStats> rules = new ConcurrentHashMap<>();

        RuleStats rule(String key) {
            return rules.computeIfAbsent(key, k -> new RuleStats(k, RuleMeta.fromKey(k)));
        }
    }

    private static final class RuleStats {
        final String ruleKey;
        volatile RuleMeta meta;
        final SessionCounter sessions = new SessionCounter();
        final TrafficMeter traffic = new TrafficMeter();

        RuleStats(String ruleKey, RuleMeta meta) {
            this.ruleKey = ruleKey;
            this.meta = meta;
        }
    }

    private static final class RuleMeta {
        final ProxyType proxyType;
        final String target;
        final int remotePort;
        final String domain;
        final String description;
        final boolean authEnabled;

        RuleMeta(ProxyType proxyType, String target, int remotePort, String domain, String description, boolean authEnabled) {
            this.proxyType = proxyType;
            this.target = target;
            this.remotePort = remotePort;
            this.domain = domain;
            this.description = description;
            this.authEnabled = authEnabled;
        }

        static RuleMeta fromConfig(RemoteConfig rc) {
            ProxyType type = rc.getProxyType() != null ? rc.getProxyType() : ProxyType.TCP;
            String dom = normalizeDomain(rc.getDomain());
            int port = rc.getRemotePort();
            String target = type == ProxyType.HTTP ? dom : ":" + port;
            String desc = rc.getDescription() != null ? rc.getDescription() : "";
            return new RuleMeta(type, target, port, dom, desc, StringUtils.hasText(rc.getToken()));
        }

        static RuleMeta fromKey(String key) {
            int sep = key.indexOf(':');
            if (sep <= 0) {
                return new RuleMeta(ProxyType.TCP, key, 0, "", "", false);
            }
            ProxyType type = parseType(key.substring(0, sep));
            String suffix = key.substring(sep + 1);
            if (type == ProxyType.HTTP) {
                return new RuleMeta(ProxyType.HTTP, suffix, 0, suffix, "", false);
            }
            int port = parsePort(suffix);
            return new RuleMeta(type, ":" + port, port, "", "", false);
        }

        private static ProxyType parseType(String name) {
            try {
                return ProxyType.valueOf(name);
            } catch (IllegalArgumentException e) {
                return ProxyType.TCP;
            }
        }

        private static int parsePort(String text) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    private static final class SessionCounter {
        final AtomicLong active = new AtomicLong();
        final LongAdder total = new LongAdder();

        void open() {
            active.incrementAndGet();
            total.increment();
        }

        void close() {
            active.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }

        long active() {
            return active.get();
        }

        long total() {
            return total.sum();
        }
    }

    private static final class TrafficMeter {
        final LongAdder bytesIn = new LongAdder();
        final LongAdder bytesOut = new LongAdder();
        final RingWindow speed = new RingWindow(SPEED_WINDOW_SECONDS, 1);

        void record(long nowSeconds, int bytes, boolean inbound) {
            if (inbound) {
                bytesIn.add(bytes);
            } else {
                bytesOut.add(bytes);
            }
            speed.record(nowSeconds, bytes, inbound);
        }

        long bytesIn() {
            return bytesIn.sum();
        }

        long bytesOut() {
            return bytesOut.sum();
        }

        long[] speed(long nowSeconds) {
            return speed.averageSpeed(nowSeconds);
        }

        void clear() {
            bytesIn.reset();
            bytesOut.reset();
            speed.clear();
        }
    }

    private static final class RingWindow {
        private static final class Slot {
            final long key;
            final LongAdder in = new LongAdder();
            final LongAdder out = new LongAdder();

            Slot(long key) {
                this.key = key;
            }
        }

        private final int buckets;
        private final int stepSeconds;
        private final AtomicReferenceArray<Slot> slots;

        RingWindow(int buckets, int stepSeconds) {
            this.buckets = buckets;
            this.stepSeconds = stepSeconds;
            this.slots = new AtomicReferenceArray<>(buckets);
        }

        void record(long nowSeconds, int bytes, boolean inbound) {
            long key = Math.floorDiv(nowSeconds, (long) stepSeconds);
            int idx = (int) Math.floorMod(key, (long) buckets);
            Slot slot = slots.get(idx);
            while (slot == null || slot.key < key) {
                Slot next = new Slot(key);
                if (slots.compareAndSet(idx, slot, next)) {
                    slot = next;
                    break;
                }
                slot = slots.get(idx);
            }
            if (slot.key == key) {
                if (inbound) {
                    slot.in.add(bytes);
                } else {
                    slot.out.add(bytes);
                }
            }
        }

        long[] averageSpeed(long nowSeconds) {
            long currentKey = Math.floorDiv(nowSeconds, (long) stepSeconds);
            long totalIn = 0;
            long totalOut = 0;
            for (int i = 0; i < buckets; i++) {
                Slot slot = slots.get(i);
                if (slot != null) {
                    long age = currentKey - slot.key;
                    if (age >= 0 && age < buckets) {
                        totalIn += slot.in.sum();
                        totalOut += slot.out.sum();
                    }
                }
            }
            long windowSec = (long) buckets * stepSeconds;
            return new long[]{totalIn / windowSec, totalOut / windowSec};
        }

        List<TrendPoint> history(long nowSeconds) {
            long endKey = Math.floorDiv(nowSeconds, (long) stepSeconds) - 1;
            long startKey = endKey - (buckets - 1);
            List<TrendPoint> points = new ArrayList<>(buckets);
            for (long key = startKey; key <= endKey; key++) {
                Slot slot = slots.get((int) Math.floorMod(key, (long) buckets));
                long spIn = 0;
                long spOut = 0;
                if (slot != null && slot.key == key) {
                    spIn = slot.in.sum() / stepSeconds;
                    spOut = slot.out.sum() / stepSeconds;
                }
                points.add(new TrendPoint(key * stepSeconds * 1000L, spIn, spOut));
            }
            return points;
        }

        void clear() {
            for (int i = 0; i < buckets; i++) {
                slots.set(i, null);
            }
        }
    }
}
