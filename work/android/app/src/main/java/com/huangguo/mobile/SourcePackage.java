package com.huangguo.mobile;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.zip.*;
import org.json.JSONObject;
import org.json.JSONTokener;

/** .aiisource v1。只在内存读取固定条目，不按压缩包提供的路径落盘。 */
final class SourcePackage {
    private static final int MANIFEST = 16384, SITE = 1024 * 1024, SCRIPT = 2 * SITE, FILE = 4 * SITE;

    static final class Data {
        final JSONObject site;
        final byte[] script;
        final String name, version, author;

        Data(JSONObject site, byte[] script, String name, String version, String author) {
            this.site = site;
            this.script = script;
            this.name = name;
            this.version = version;
            this.author = author;
        }
    }

    private static byte[] bytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (out.size() + n > limit) throw new IOException("源文件或条目过大");
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static String text(byte[] raw) throws IOException {
        String s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
        if (s.indexOf('\0') >= 0 || s.trim().isEmpty()) throw new IOException("源文件内容无效");
        return s;
    }

    private static JSONObject json(byte[] raw) throws Exception {
        String s = text(raw);
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoted && c == '\\') i++;
            else if (c == '"') quoted = !quoted;
            else if (!quoted && (c == '{' || c == '[')) {
                if (++depth > 64) throw new IOException("源配置嵌套过深");
            } else if (!quoted && (c == '}' || c == ']')) depth--;
        }
        JSONTokener parser = new JSONTokener(s);
        Object value = parser.nextValue();
        if (!(value instanceof JSONObject) || parser.nextClean() != 0) throw new IOException("源配置格式错误");
        return (JSONObject) value;
    }

    static String digest(byte[] data) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
            hex.append(Character.forDigit((b & 255) >> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }

    private static String label(Object value, boolean required) throws IOException {
        if (value == null && !required) return "";
        if (!(value instanceof String)) throw new IOException("源信息缺失或格式错误");
        String s = ((String) value).trim();
        if ((required && s.isEmpty()) || s.length() > 128 || s.matches("(?s).*[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069].*"))
            throw new IOException("源信息过长或包含控制字符");
        return s;
    }

    static Data read(InputStream in) throws Exception {
        if (in == null) throw new IOException("无法读取源文件");
        byte[] file = bytes(in, FILE);
        // ZipInputStream 只读本地条目，即使中央目录被截断也会正常结束。
        int end = file.length - 22;
        ByteBuffer zip = ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        while (end >= 0 && end >= file.length - 65557 && (zip.getInt(end) != 0x06054b50
                || end + 22 + (zip.getShort(end + 20) & 65535) != file.length)) end--;
        if (end < 0 || end < file.length - 65557 || (long) zip.getInt(end + 12) + zip.getInt(end + 16) != end)
            throw new IOException("请选择完整的 .aiisource 文件");
        byte[] manifest = null, site = null, script = null;
        try (ZipInputStream stream = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry entry; (entry = stream.getNextEntry()) != null;) {
                String name = entry.getName();
                if (name.equals("manifest.json") && manifest == null) manifest = bytes(stream, MANIFEST);
                else if (name.equals("site.json") && site == null) site = bytes(stream, SITE);
                else if (name.equals("spider.js") && script == null) script = bytes(stream, SCRIPT);
                else throw new IOException("源文件包含重复或未知条目");
            }
        }
        if (manifest == null || site == null || zip.getShort(end + 10) != (script == null ? 2 : 3))
            throw new IOException("源文件条目不完整");
        JSONObject m = json(manifest);
        if (!"aiisource".equals(m.opt("format")) || !Integer.valueOf(1).equals(m.opt("formatVersion")))
            throw new IOException("暂不支持此源文件版本");
        if (!digest(site).equals(m.opt("siteSha256")) || (script == null ? m.has("spiderSha256")
                : !digest(script).equals(m.opt("spiderSha256")))) throw new IOException("源文件校验失败");
        if (script != null) text(script);
        return new Data(json(site), script, label(m.opt("name"), true), label(m.opt("version"), false), label(m.opt("author"), false));
    }

    private static void put(ZipOutputStream out, String name, byte[] data, int max) throws IOException {
        if (data.length > max) throw new IOException("源文件条目过大");
        out.putNextEntry(new ZipEntry(name));
        out.write(data);
        out.closeEntry();
    }

    static byte[] encode(Data data) throws Exception {
        byte[] site = data.site.toString().getBytes(StandardCharsets.UTF_8);
        JSONObject m = new JSONObject().put("format", "aiisource").put("formatVersion", 1)
                .put("name", label(data.name, true)).put("version", label(data.version, false))
                .put("author", label(data.author, false)).put("siteSha256", digest(site));
        if (data.script != null) {
            text(data.script);
            m.put("spiderSha256", digest(data.script));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(buffer)) {
            put(out, "manifest.json", m.toString().getBytes(StandardCharsets.UTF_8), MANIFEST);
            put(out, "site.json", site, SITE);
            if (data.script != null) put(out, "spider.js", data.script, SCRIPT);
        }
        return buffer.toByteArray();
    }
}
