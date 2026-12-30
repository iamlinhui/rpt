package cn.holmes.rpt.base.serialize.protostuff;

import cn.holmes.rpt.base.serialize.api.ObjectInputStream;
import cn.holmes.rpt.base.serialize.protostuff.utils.WrapperUtils;
import io.protostuff.GraphIOUtil;
import io.protostuff.Schema;
import io.protostuff.runtime.RuntimeSchema;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class ProtostuffDataInputStream implements ObjectInputStream {

    private static final int MAX_CLASS_NAME_LENGTH = 256;

    private static final int MAX_BYTES_LENGTH = 16 * 1024 * 1024;

    private final DataInputStream dis;

    public ProtostuffDataInputStream(InputStream inputStream) {
        dis = new DataInputStream(inputStream);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Override
    public <T> T readObject(Class<T> clazzType) throws IOException, ClassNotFoundException {
        if (clazzType == null) {
            throw new IOException("Target class must not be null");
        }
        int classNameLength = dis.readInt();
        int bytesLength = dis.readInt();

        if (classNameLength <= 0 || classNameLength > MAX_CLASS_NAME_LENGTH || bytesLength < 0 || bytesLength > MAX_BYTES_LENGTH) {
            throw new IOException("Invalid protostuff header");
        }

        byte[] classNameBytes = new byte[classNameLength];
        dis.readFully(classNameBytes, 0, classNameLength);

        byte[] bytes = new byte[bytesLength];
        dis.readFully(bytes, 0, bytesLength);

        String className = new String(classNameBytes, StandardCharsets.UTF_8);

        Object result;
        if (WrapperUtils.needWrapper(clazzType)) {
            if (!Wrapper.class.getName().equals(className)) {
                throw new IOException("Unexpected class: " + className);
            }
            Schema<Wrapper> schema = RuntimeSchema.getSchema(Wrapper.class);
            Wrapper wrapper = schema.newMessage();
            GraphIOUtil.mergeFrom(bytes, wrapper, schema);
            result = wrapper.getData();
            if (result != null && !clazzType.isInstance(result)) {
                throw new IOException("Unexpected wrapped type: " + result.getClass().getName());
            }
        } else {
            if (!clazzType.getName().equals(className)) {
                throw new IOException("Unexpected class: " + className);
            }
            Schema schema = RuntimeSchema.getSchema(clazzType);
            result = schema.newMessage();
            GraphIOUtil.mergeFrom(bytes, result, schema);
        }

        return (T) result;
    }

    @Override
    public int readInt() throws IOException {
        return dis.readInt();
    }

    @Override
    public byte readByte() throws IOException {
        return dis.readByte();
    }

    @Override
    public byte[] readBytes() throws IOException {
        int length = dis.readInt();
        if (length < 0 || length > MAX_BYTES_LENGTH) {
            throw new IOException("Invalid protostuff bytes length: " + length);
        }
        byte[] bytes = new byte[length];
        dis.readFully(bytes, 0, length);
        return bytes;
    }

    @Override
    public String readUTF() throws IOException {
        return new String(readBytes(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        dis.close();
    }
}
