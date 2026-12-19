package com.huangguo.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** 按大小上限读取配置与节点资源。 */
final class Assets {

    private Assets() {
    }

    /**
     * 读到底并返回字节。
     *
     * @param limit 上限字节数。超了抛，不截断 —— 截断的 JSON 解析失败时的报错
     *              指向的是「格式错误」，跟真实原因（文件被换成了个大东西）差得远。
     */
    static byte[] read(InputStream inputStream, int limit) throws IOException {
        try (InputStream in = inputStream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > limit) {
                    throw new IOException("资源文件大小超限");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }
}
