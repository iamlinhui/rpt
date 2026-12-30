package cn.holmes.rpt.base.serialize.json;


import cn.holmes.rpt.base.serialize.api.ObjectOutputStream;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

public class JsonDataOutputStream implements ObjectOutputStream {

    private final PrintWriter writer;

    public JsonDataOutputStream(OutputStream out) {
        this.writer = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
    }

    @Override
    public void writeInt(final int v) throws IOException {
        writeObject(v);
    }

    @Override
    public void writeByte(final byte v) throws IOException {
        writeObject(v);
    }

    @Override
    public void writeBytes(final byte[] b) throws IOException {
        writer.println(new String(b, StandardCharsets.UTF_8));
    }

    @Override
    public void writeUTF(final String v) throws IOException {
        writeObject(v);
    }

    @Override
    public void writeObject(final Object obj) throws IOException {
        final String content = JacksonUtil.getJsonMapper().writeValueAsString(obj);
        writer.println(content);
    }

    @Override
    public void flush() throws IOException {
        writer.flush();
    }

    @Override
    public void close() throws IOException {
        this.writer.close();
    }
}
