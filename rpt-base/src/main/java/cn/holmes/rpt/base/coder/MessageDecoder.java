package cn.holmes.rpt.base.coder;

import cn.holmes.rpt.base.protocol.Message;
import cn.holmes.rpt.base.protocol.MessageType;
import cn.holmes.rpt.base.protocol.Meta;
import cn.holmes.rpt.base.serialize.SerializerDispatcher;
import cn.holmes.rpt.base.serialize.api.SerializationType;
import cn.holmes.rpt.base.utils.Attributes;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.MessageToMessageDecoder;

import java.util.List;

/**
 * messageLength|messageType|serializerType|metaLength|meta|data
 */
public class MessageDecoder extends MessageToMessageDecoder<ByteBuf> {

    private static final SerializerDispatcher SERIALIZER_DISPATCHER = new SerializerDispatcher();

    @Override
    protected void decode(ChannelHandlerContext channelHandlerContext, ByteBuf byteBuf, List<Object> list) throws Exception {
        if (byteBuf.readableBytes() < 12) {
            throw new CorruptedFrameException("Message frame too short: " + byteBuf.readableBytes());
        }
        MessageType type = MessageType.getInstance(byteBuf.readInt());
        SerializationType serialization = SerializationType.getInstance(byteBuf.readInt());
        if (type == null || serialization == null) {
            throw new CorruptedFrameException("Invalid message type or serialization");
        }
        int metaByteLength = byteBuf.readInt();
        if (metaByteLength < 0 || metaByteLength > byteBuf.readableBytes()) {
            throw new CorruptedFrameException("Invalid meta length: " + metaByteLength);
        }
        Message message = new Message();
        message.setType(type);
        message.setSerialization(serialization);
        channelHandlerContext.channel().attr(Attributes.SERIALIZATION_TYPE).set(serialization);
        if (metaByteLength > 0) {
            byte[] metaByte = new byte[metaByteLength];
            byteBuf.readBytes(metaByte);
            Meta meta = SERIALIZER_DISPATCHER.deserialize(serialization, metaByte, Meta.class);
            message.setMeta(meta);
        }
        if (byteBuf.isReadable()) {
            message.setDataBuf(byteBuf.retainedSlice());
        }
        list.add(message);
    }
}
