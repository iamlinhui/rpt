package cn.holmes.rpt.base.utils;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;

public class ChannelUtils {

    private static final int COMPACT_MIN_CAPACITY = 2048;

    /**
     * 以 RST 方式立即关闭连接并丢弃未写出的数据，用于数据流已不完整的场景。
     * FIN 会让接收方把截断的流当成正常结束（无长度标识的协议会把残缺文件当成功），RST 则明确报错。
     */
    public static void reset(Channel channel) {
        if (!channel.isOpen()) {
            return;
        }
        try {
            channel.config().setOption(ChannelOption.SO_LINGER, 0);
        } catch (Exception ignored) {
            // 连接已关闭或传输类型不支持 SO_LINGER，退化为普通关闭
        }
        channel.close();
    }

    /**
     * 复制固定大接收缓冲（如 64KB UDP 接收缓冲）中的小包，避免微包长期钉住整块直接内存。
     */
    public static ByteBuf compactCopy(ByteBufAllocator alloc, ByteBuf data) {
        int size = data.readableBytes();
        if (size == 0) {
            return Unpooled.EMPTY_BUFFER;
        }
        if (data.capacity() > Math.max(COMPACT_MIN_CAPACITY, size * 2)) {
            ByteBuf copy = alloc.buffer(size);
            copy.writeBytes(data, data.readerIndex(), size);
            return copy;
        }
        return data.retainedDuplicate();
    }
}
