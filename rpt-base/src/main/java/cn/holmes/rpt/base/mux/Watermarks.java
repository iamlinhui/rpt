package cn.holmes.rpt.base.mux;

/**
 * 通道级缓冲区的不可变水位线与排空超时配置，统一收口默认值、边界规范化与阈值判定。
 */
public final class Watermarks {

    public static final long DEFAULT_HIGH_WATER = 256 * 1024L;

    public static final long DEFAULT_LOW_WATER = 64 * 1024L;

    public static final long DEFAULT_CAPACITY = 4 * 1024 * 1024L;

    /**
     * 未配置绝对上限时取 capacity 的倍数
     */
    public static final int DEFAULT_LIMIT_FACTOR = 8;

    /**
     * 关闭排空的停滞超时：连续这么久没有任何字节写出才放弃，慢但持续读取的连接不受影响
     */
    public static final long DEFAULT_DRAIN_TIMEOUT_MILLIS = 30_000L;

    public static final Watermarks DEFAULT = of(DEFAULT_HIGH_WATER, DEFAULT_LOW_WATER, DEFAULT_CAPACITY, 0L);

    private final long highWater;

    private final long lowWater;

    private final long capacity;

    private final long limit;

    private final long drainTimeoutMillis;

    private Watermarks(long highWater, long lowWater, long capacity, long limit, long drainTimeoutMillis) {
        long normalizedHigh = highWater > 0 ? highWater : DEFAULT_HIGH_WATER;
        long normalizedLow = lowWater > 0 ? lowWater : (lowWater == 0 && highWater > 0 ? 0L : DEFAULT_LOW_WATER);
        if (normalizedLow >= normalizedHigh) {
            normalizedLow = normalizedHigh / 4;
        }
        long normalizedCapacity = capacity > 0 ? capacity : Math.max(DEFAULT_CAPACITY, normalizedHigh);
        long normalizedLimit = limit > 0
                ? Math.max(limit, normalizedCapacity)
                : (normalizedCapacity > Long.MAX_VALUE / DEFAULT_LIMIT_FACTOR ? Long.MAX_VALUE : normalizedCapacity * DEFAULT_LIMIT_FACTOR);

        this.highWater = normalizedHigh;
        this.lowWater = normalizedLow;
        this.capacity = normalizedCapacity;
        this.limit = normalizedLimit;
        this.drainTimeoutMillis = drainTimeoutMillis > 0 ? drainTimeoutMillis : DEFAULT_DRAIN_TIMEOUT_MILLIS;
    }

    public static Watermarks of(long highWater, long lowWater, long capacity, long limit) {
        return new Watermarks(highWater, lowWater, capacity, limit, DEFAULT_DRAIN_TIMEOUT_MILLIS);
    }

    public Watermarks withDrainTimeoutMillis(long drainTimeoutMillis) {
        return new Watermarks(highWater, lowWater, capacity, limit, drainTimeoutMillis);
    }

    public boolean exceedsLimit(long totalBytes) {
        return totalBytes > limit;
    }

    public boolean exceedsCapacity(long totalBytes) {
        return totalBytes > capacity;
    }

    public boolean reachesHighWater(long totalBytes) {
        return totalBytes >= highWater;
    }

    public boolean reachesLowWater(long totalBytes) {
        return totalBytes <= lowWater;
    }

    public long drainCheckIntervalMillis(int checks) {
        return Math.max(1L, drainTimeoutMillis / Math.max(1, checks));
    }

    public long highWater() {
        return highWater;
    }

    public long lowWater() {
        return lowWater;
    }

    public long capacity() {
        return capacity;
    }

    public long limit() {
        return limit;
    }

    public long drainTimeoutMillis() {
        return drainTimeoutMillis;
    }
}
