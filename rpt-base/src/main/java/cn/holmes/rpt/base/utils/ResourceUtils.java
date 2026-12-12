package cn.holmes.rpt.base.utils;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/**
 * 资源加载工具：优先读取文件系统路径，不存在时回退到 classpath。
 */
public final class ResourceUtils {

    private ResourceUtils() {
    }

    public static InputStream openStream(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            throw new FileNotFoundException("Resource path must not be empty");
        }
        File file = new File(path);
        if (file.isFile()) {
            return Files.newInputStream(file.toPath());
        }
        InputStream stream = ClassLoader.getSystemResourceAsStream(path);
        if (stream != null) {
            return stream;
        }
        throw new FileNotFoundException("Resource not found: " + path);
    }
}
