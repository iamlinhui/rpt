package cn.holmes.rpt.server.coder;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpRequestEncoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.util.ReferenceCountUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * HTTP/1.1 线协议编码器封装：统一收口 Netty {@code HttpObjectEncoder} 的引用计数所有权。
 * <p>
 * 契约：调用 {@link RequestEncoder#encode} 或 {@link #encodeResponse} 即把输入对象的引用计数所有权
 * 移交给 Netty {@code HttpObjectEncoder.encode()}（其内部会在 {@code finally} 中释放输入对象），
 * 调用方在调用之后不得再读取或额外 {@code release} 该输入对象。
 */
public final class HttpEncoder {

    private HttpEncoder() {
    }

    /**
     * 有状态 HTTP 请求流式编码器（须在单条连接对应的 EventLoop 线程内使用）。
     */
    public static final class RequestEncoder {

        private final InternalRequestEncoder delegate = new InternalRequestEncoder();
        private final List<Object> out = new ArrayList<>(4);

        public void encode(ChannelHandlerContext ctx, Object msg, Consumer<ByteBuf> consumer) throws Exception {
            out.clear();
            try {
                delegate.encode(ctx, msg, out);
            } catch (Exception e) {
                releaseAll(out, 0);
                out.clear();
                throw e;
            }
            for (int i = 0, size = out.size(); i < size; i++) {
                Object item = out.get(i);
                if (!(item instanceof ByteBuf)) {
                    ReferenceCountUtil.release(item);
                    continue;
                }
                try {
                    consumer.accept((ByteBuf) item);
                } catch (RuntimeException | Error e) {
                    releaseAll(out, i + 1);
                    out.clear();
                    throw e;
                }
            }
            out.clear();
        }
    }

    /**
     * 将完整的 {@link FullHttpResponse} 编码为原始 {@link ByteBuf} 片段列表。
     */
    public static List<ByteBuf> encodeResponse(ChannelHandlerContext ctx, FullHttpResponse response) throws Exception {
        List<Object> raw = new ArrayList<>(2);
        try {
            new InternalResponseEncoder().encode(ctx, response, raw);
        } catch (Exception e) {
            releaseAll(raw, 0);
            throw e;
        }
        List<ByteBuf> result = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item instanceof ByteBuf) {
                result.add((ByteBuf) item);
            } else {
                ReferenceCountUtil.release(item);
            }
        }
        return result;
    }

    private static void releaseAll(List<Object> list, int fromIndex) {
        for (int i = fromIndex, size = list.size(); i < size; i++) {
            ReferenceCountUtil.release(list.get(i));
        }
    }

    private static final class InternalRequestEncoder extends HttpRequestEncoder {
        @Override
        protected void encode(ChannelHandlerContext ctx, Object msg, List<Object> out) throws Exception {
            super.encode(ctx, msg, out);
        }
    }

    private static final class InternalResponseEncoder extends HttpResponseEncoder {
        @Override
        protected void encode(ChannelHandlerContext ctx, Object msg, List<Object> out) throws Exception {
            super.encode(ctx, msg, out);
        }
    }
}
