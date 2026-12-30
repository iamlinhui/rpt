package cn.holmes.rpt.base.mux;

import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.utils.ChannelUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOutboundBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 通道级带水位线缓冲区：隧道下行数据先入本通道队列，再按目标连接的可写性排空。
 * <p>
 * 共享隧道上一个慢通道不再拖停整条隧道——积压只堆在自己的队列里，达到高水位时
 * 通过 {@code onSignal} 向对端发 TYPE_PAUSE / TYPE_RESUME：积压达高水位时暂停对端读取，
 * 排空到低水位再恢复。
 * <p>
 * 线程模型：所有可变状态只在 {@code target.eventLoop()} 上访问，跨线程调用自动 hop 过去，
 * 天然保证写入顺序与关闭排空顺序。
 * <p>
 * 关闭语义：对端正常结束（TYPE_DISCONNECTED）走 {@link #closeAfterDrain}，积压全部写出后再发 FIN；
 * 数据已不完整的场景（积压超绝对上限、排空停滞）走 {@link ChannelUtils#reset} 发 RST。
 */
public final class ChannelBuffer {

    private static final Logger logger = LoggerFactory.getLogger(ChannelBuffer.class);

    /**
     * 停滞检测的采样次数（每个超时周期内）
     */
    private static final int DRAIN_CHECKS = 6;

    private enum State {
        OPEN, CLOSING, FINISHING, CLOSED
    }

    private final Channel target;

    private final Watermarks watermarks;

    private final Consumer<MessageType> onSignal;

    /**
     * 以下状态只在 target.eventLoop() 上读写
     */
    private final Deque<ByteBuf> pending = new ArrayDeque<>();

    private long bytes;

    private State state = State.OPEN;

    private boolean paused;

    private boolean warned;

    private DrainWatchdog watchdog;

    public ChannelBuffer(Channel target, Watermarks watermarks, Consumer<MessageType> onSignal) {
        this.target = target;
        this.watermarks = watermarks != null ? watermarks : Watermarks.DEFAULT;
        this.onSignal = onSignal;
    }

    /**
     * 写入数据，可从任意线程调用（隧道 eventLoop）。data 的所有权移交给本缓冲区。
     */
    public void write(ByteBuf data) {
        if (!data.isReadable()) {
            data.release();
            return;
        }
        runOnEventLoop(() -> offerAndDrain(data), data::release);
    }

    /**
     * 排空积压，目标连接可写性变化时调用。
     */
    public void drain() {
        runOnEventLoop(this::doDrain, null);
    }

    /**
     * 对端正常结束该会话：停止读取目标连接，积压全部写出并刷到内核后再关闭。
     */
    public void closeAfterDrain() {
        runOnEventLoop(this::doCloseAfterDrain, target::close);
    }

    /**
     * 释放全部积压（目标连接断开或 HTTP Keep-Alive 切换会话时调用）。
     *
     * @return 在 target.eventLoop() 上同步执行时返回被丢弃的未写出字节数；跨线程异步调度时返回 0
     */
    public long release() {
        if (target.eventLoop().inEventLoop()) {
            return doRelease();
        }
        runOnEventLoop(this::doRelease, () -> {
            if (target.eventLoop().isTerminated()) {
                doRelease();
            }
        });
        return 0L;
    }

    private void runOnEventLoop(Runnable task, Runnable onRejected) {
        if (target.eventLoop().inEventLoop()) {
            task.run();
            return;
        }
        try {
            target.eventLoop().execute(task);
        } catch (RejectedExecutionException e) {
            if (onRejected != null) {
                onRejected.run();
            }
        }
    }

    private boolean isAccepting() {
        return state == State.OPEN && target.isOpen();
    }

    private void offerAndDrain(ByteBuf data) {
        if (!isAccepting()) {
            data.release();
            return;
        }
        // 目标已恢复可写时先排空已有积压，避免可写状态下误判超限或先 PAUSE 再立刻 RESUME
        flushPending();
        if (!isAccepting()) {
            data.release();
            return;
        }
        // 快路径：队列空且目标可写时直写
        if (pending.isEmpty() && target.isWritable()) {
            target.writeAndFlush(data);
            updateBackpressure();
            return;
        }
        int size = data.readableBytes();
        // 绝对上限只约束已积压状态：单帧不可拆分，队列空时放行，避免极小 bufferLimit 下单帧误杀健康连接
        if (!pending.isEmpty() && watermarks.exceedsLimit(bytes + size)) {
            logger.warn("Channel backlog exceeded hard limit of {} bytes, aborting channel, target: {}", watermarks.limit(), target);
            data.release();
            abort();
            return;
        }
        pending.add(data);
        bytes += size;
        doDrain();
    }

    private void doDrain() {
        if (state == State.CLOSED) {
            return;
        }
        flushPending();
        if (state == State.CLOSED) {
            return;
        }
        if (state == State.CLOSING) {
            finishIfDrained();
            return;
        }
        updateBackpressure();
    }

    private void flushPending() {
        boolean wrote = false;
        while (target.isWritable() && !pending.isEmpty()) {
            ByteBuf buf = pending.poll();
            bytes -= buf.readableBytes();
            target.write(buf);
            wrote = true;
        }
        if (wrote) {
            target.flush();
        }
    }

    private void updateBackpressure() {
        if (state != State.OPEN) {
            return;
        }
        if (!warned && watermarks.exceedsCapacity(bytes)) {
            warned = true;
            logger.warn("Channel backlog {} bytes exceeded capacity {} bytes, peer is slow to honor backpressure, target: {}", bytes, watermarks.capacity(), target);
        }
        if (!paused && watermarks.reachesHighWater(bytes)) {
            paused = true;
            emit(MessageType.TYPE_PAUSE);
        } else if (watermarks.reachesLowWater(bytes)) {
            warned = false;
            if (paused) {
                paused = false;
                emit(MessageType.TYPE_RESUME);
            }
        }
    }

    private void doCloseAfterDrain() {
        if (!isAccepting()) {
            return;
        }
        state = State.CLOSING;
        // 会话已从路由表移除，后续入站数据不再转发给已关闭的后端会话，先停读
        target.config().setAutoRead(false);
        doDrain();
        long rem = remaining();
        if (state != State.CLOSED && target.isOpen() && rem > 0) {
            watchdog = startWatchdog(rem);
        }
    }

    private void finishIfDrained() {
        if (state != State.CLOSING || !pending.isEmpty()) {
            return;
        }
        state = State.FINISHING;
        // 空写的 future 在此前所有写入刷出后才完成，挂 CLOSE 保证 FIN 在最后一个字节之后；直接 close() 会丢弃出站缓冲
        target.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }

    private void abort() {
        doRelease();
        ChannelUtils.reset(target);
    }

    private void emit(MessageType type) {
        if (onSignal != null) {
            onSignal.accept(type);
        }
    }

    private long remaining() {
        ChannelOutboundBuffer outbound = target.unsafe().outboundBuffer();
        return bytes + (outbound != null ? outbound.totalPendingWriteBytes() : 0);
    }

    private long doRelease() {
        state = State.CLOSED;
        if (watchdog != null) {
            watchdog.cancel();
            watchdog = null;
        }
        long discarded = bytes;
        ByteBuf buf;
        while ((buf = pending.poll()) != null) {
            buf.release();
        }
        bytes = 0;
        paused = false;
        warned = false;
        return discarded;
    }

    private DrainWatchdog startWatchdog(long initialRemaining) {
        DrainWatchdog task = new DrainWatchdog(initialRemaining);
        long interval = watermarks.drainCheckIntervalMillis(DRAIN_CHECKS);
        try {
            task.future = target.eventLoop().scheduleAtFixedRate(task::check, interval, interval, TimeUnit.MILLISECONDS);
            return task;
        } catch (RejectedExecutionException ignored) {
            // eventLoop 关闭中，连接随之关闭
            return null;
        }
    }

    /**
     * 排空关闭阶段的停滞检测任务，仅在 {@link #closeAfterDrain()} 仍有剩余字节时按需创建。
     */
    private final class DrainWatchdog {

        private ScheduledFuture<?> future;

        private long lastRemaining;

        private int stalledChecks;

        DrainWatchdog(long initialRemaining) {
            this.lastRemaining = initialRemaining;
        }

        void check() {
            if (state == State.CLOSED || !target.isOpen()) {
                cancel();
                return;
            }
            long now = remaining();
            if (now <= 0 && state == State.FINISHING) {
                cancel();
                return;
            }
            if (now < lastRemaining) {
                lastRemaining = now;
                stalledChecks = 0;
                return;
            }
            if (++stalledChecks < DRAIN_CHECKS) {
                return;
            }
            logger.warn("Channel drain stalled for more than {}ms, discarding remaining {} bytes, target: {}", watermarks.drainTimeoutMillis(), now, target);
            abort();
        }

        void cancel() {
            future.cancel(false);
        }

        boolean isActive() {
            return !future.isCancelled();
        }
    }

    Watermarks watermarks() {
        return watermarks;
    }

    boolean isWarned() {
        return warned;
    }

    boolean isWatchdogActive() {
        return watchdog != null && watchdog.isActive();
    }
}
