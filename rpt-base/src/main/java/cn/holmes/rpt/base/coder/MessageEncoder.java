package cn.holmes.rpt.base.coder;

import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.serialize.SerializerDispatcher;
import cn.holmes.rpt.base.serialize.api.SerializationType;
import cn.holmes.rpt.base.utils.Attributes;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.netty.util.internal.EmptyArrays;

import java.util.List;
import java.util.Optional;

/**
 * length|messageType|serializerType|metaLength|meta|data
 */
public class MessageEncoder extends MessageToMessageEncoder<Message> {

    private static final int SMALL_PAYLOAD_THRESHOLD = 512;
    private static final SerializerDispatcher SERIALIZER_DISPATCHER = new SerializerDispatcher();

    @Override
    protected void encode(ChannelHandlerContext ctx, Message message, List<Object> out) throws Exception {
        SerializationType serializationType = Optional.ofNullable(ctx.channel().attr(Attributes.SERIALIZATION_TYPE).get()).orElse(message.getSerialization());
        MessageType type = message.getType();
        Meta meta = message.getMeta();
        byte[] metaBytes = meta == null ? EmptyArrays.EMPTY_BYTES : SERIALIZER_DISPATCHER.serialize(serializationType, meta);

        boolean hasData = message.hasDataBuf();
        ByteBuf dataBuf = hasData ? message.getDataBuf() : null;
        int dataLen = hasData ? dataBuf.readableBytes() : 0;
        int bodyLen = 12 + metaBytes.length + dataLen;
        int headerLen = 4 + 12 + metaBytes.length;

        if (dataLen <= SMALL_PAYLOAD_THRESHOLD) {
            ByteBuf frame = ctx.alloc().ioBuffer(headerLen + dataLen);
            try {
                frame.writeInt(bodyLen);
                frame.writeInt(type.getCode());
                frame.writeInt(serializationType.getCode());
                frame.writeInt(metaBytes.length);
                frame.writeBytes(metaBytes);
                if (dataLen > 0) {
                    frame.writeBytes(dataBuf);
                }
            } catch (Throwable t) {
                frame.release();
                throw t;
            }
            out.add(frame);
            return;
        }

        ByteBuf header = ctx.alloc().ioBuffer(headerLen);
        try {
            header.writeInt(bodyLen);
            header.writeInt(type.getCode());
            header.writeInt(serializationType.getCode());
            header.writeInt(metaBytes.length);
            header.writeBytes(metaBytes);
        } catch (Throwable t) {
            header.release();
            throw t;
        }
        out.add(header);
        out.add(dataBuf.retain());
    }
}
