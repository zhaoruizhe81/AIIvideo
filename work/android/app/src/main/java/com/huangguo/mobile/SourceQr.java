package com.huangguo.mobile;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Locale;
import com.sparrowwallet.hummingbird.Bytewords;
import com.sparrowwallet.hummingbird.ResultType;
import com.sparrowwallet.hummingbird.UR;
import com.sparrowwallet.hummingbird.UREncoder;
import com.sparrowwallet.hummingbird.fountain.FountainDecoder;
import com.sparrowwallet.hummingbird.fountain.FountainEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 默认发送 BC-UR bytes，兼容旧 AIIQR1。恢复出的文件仍须走源包校验与预览。 */
final class SourceQr {
    static final int LIMIT = 128 * 1024;
    private static final int CHUNK = 300;
    private static final int MAX_PARTS = (LIMIT + 5 + CHUNK - 1) / CHUNK;
    static final int GIF_FRAMES = 2 * MAX_PARTS;
    private static final Pattern UR_FRAME = Pattern.compile(
            "ur:bytes/(?:([1-9][0-9]{0,9})-([1-9][0-9]{0,2})/)?([a-z]{10,660})", Pattern.CASE_INSENSITIVE);
    private static final Pattern FRAME = Pattern.compile(
            "AIIQR1:([0-9a-f]{64}):([1-9][0-9]{0,2}):([1-9][0-9]{0,2}):([A-Za-z0-9_-]{2,400})");
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static String digest(byte[] data) throws IOException {
        try { return SourcePackage.digest(data); }
        catch (Exception e) { throw new IOException("无法校验源文件", e); }
    }

    static String checkedUrl(String text) throws IOException {
        if (text != null && text.startsWith("https://") && text.length() <= 2048
                && text.getBytes(StandardCharsets.UTF_8).length <= 2048
                && !text.matches(".*[\\p{Cf}\\p{Cntrl}].*")) {
            try {
                URI uri = URI.create(text);
                if (uri.getHost() != null && uri.getRawUserInfo() == null && uri.getPort() <= 65535
                        && uri.getPort() != 0) return text;
            } catch (IllegalArgumentException ignored) { }
        }
        throw new IOException("请扫描 HTTPS 源地址或 AIIvideo 动态码");
    }

    static void checkSize(int size) throws IOException {
        if (size < 1 || size > LIMIT) throw new IOException("动态码支持 1 至 131072 字节，请改用源文件分享");
    }

    static final class Sender {
        private final UREncoder encoder;

        Sender(byte[] file) throws IOException {
            checkSize(file.length);
            try { encoder = new UREncoder(UR.fromBytes(file), CHUNK, 10, 0); }
            catch (UR.URException | RuntimeException e) { throw new IOException("源文件编码失败", e); }
        }

        int total() { return encoder.getSeqLen(); }
        String next() throws IOException {
            try { return encoder.nextPart().toUpperCase(Locale.ROOT); }
            catch (RuntimeException e) { throw new IOException("生成喷泉码失败", e); }
        }
    }

    // 仅用于旧版兼容回归。
    static List<String> frames(byte[] data) throws IOException {
        checkSize(data.length);
        int total = (data.length + CHUNK - 1) / CHUNK;
        String prefix = "AIIQR1:" + digest(data) + ":";
        List<String> frames = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            byte[] chunk = Arrays.copyOfRange(data, i * CHUNK, Math.min(data.length, (i + 1) * CHUNK));
            frames.add(prefix + (i + 1) + ":" + total + ":" + ENCODER.encodeToString(chunk));
        }
        return frames;
    }

    static final class Receiver {
        private String hash, url;
        private byte[][] parts;
        private int count;
        private byte[] data;
        private FountainDecoder fountain;

        int received() { return fountain == null ? count : fountain.getRecievedPartIndexes().size(); }
        int total() { return fountain != null ? fountain.getExpectedPartCount() : parts == null ? 0 : parts.length; }
        int scanned() { return fountain == null ? 0 : fountain.getProcessedPartsCount(); }
        byte[] data() { return data; }
        String url() { return url; }

        void accept(String text) throws IOException {
            if (data != null || url != null) return;
            if (text != null && text.regionMatches(true, 0, "ur:", 0, 3)) {
                if (parts != null) throw new IOException("请先重置，再切换到喷泉码");
                try { acceptUr(text); }
                catch (RuntimeException e) { throw new IOException("喷泉码损坏，请继续扫描", e); }
                return;
            }
            if (fountain != null) throw new IOException("请继续扫描同一喷泉码，或重置后换码");
            if (text == null || !text.startsWith("AIIQR1:")) {
                if (parts != null) throw new IOException("请继续扫描同一动态码，或重置后换码");
                url = checkedUrl(text);
                return;
            }
            Matcher match = FRAME.matcher(text);
            if (!match.matches()) throw new IOException("动态码格式错误");
            String id = match.group(1);
            int index = Integer.parseInt(match.group(2)) - 1;
            int size = Integer.parseInt(match.group(3));
            int last = size - 1;
            if (index > last || last * CHUNK >= LIMIT) throw new IOException("动态码分片编号超限");
            String payload = match.group(4);
            byte[] chunk;
            try { chunk = Base64.getUrlDecoder().decode(payload); }
            catch (IllegalArgumentException e) { throw new IOException("动态码分片编码错误"); }
            if ((index != last && chunk.length != CHUNK) || index * CHUNK + chunk.length > LIMIT
                    || !ENCODER.encodeToString(chunk).equals(payload)) throw new IOException("动态码分片无效");
            if (parts == null) {
                parts = new byte[size][];
                hash = id;
            } else if (!hash.equals(id) || size != parts.length) {
                throw new IOException("检测到另一组动态码，请重置后再扫描");
            }
            if (parts[index] != null) {
                if (!Arrays.equals(parts[index], chunk)) throw new IOException("分片冲突，请重置后重新扫描");
                return;
            }
            parts[index] = chunk;
            if (++count != size) return;
            byte[] joined = new byte[last * CHUNK + parts[last].length];
            for (int i = 0; i < size; i++) System.arraycopy(parts[i], 0, joined, i * CHUNK, parts[i].length);
            if (!hash.equals(digest(joined))) {
                parts = null;
                count = 0;
                throw new IOException("源文件校验失败，请重新扫描");
            }
            data = joined;
        }

        private void acceptUr(String text) throws IOException {
            Matcher m = UR_FRAME.matcher(text);
            if (!m.matches()) throw new IOException("请扫描 AIIvideo 的 UR:BYTES 内容源二维码");
            byte[] raw = Bytewords.decode(m.group(3).toLowerCase(Locale.ROOT), Bytewords.Style.MINIMAL);
            if (m.group(1) == null) {
                if (fountain != null) throw new IOException("请先重置，再扫描另一组码");
                data = unpack(raw);
                return;
            }
            // 固定的五字段 CBOR。先限制长度再建分片，避免外部数据控制嵌套深度和内存分配。
            ByteBuffer in = ByteBuffer.wrap(raw);
            if ((in.get() & 255) != 0x85) throw new IOException("喷泉码结构错误");
            long seq = number(in, 0), k = number(in, 0), length = number(in, 0), crc = number(in, 0);
            long width = number(in, 2);
            if (seq != Long.parseLong(m.group(1)) || k != Long.parseLong(m.group(2)) || k > MAX_PARTS
                    || width < 1 || width > CHUNK || width != in.remaining() || length > LIMIT + 5
                    || length <= (k - 1) * width || length > k * width) throw new IOException("喷泉码分片超限或格式错误");
            byte[] fragment = new byte[in.remaining()];
            in.get(fragment);
            FountainDecoder decoder = fountain == null ? new FountainDecoder() : fountain;
            if (!decoder.receivePart(new FountainEncoder.Part(seq, (int)k, (int)length, crc, fragment)))
                throw new IOException("检测到另一组喷泉码，请重置后再扫描");
            fountain = decoder;
            FountainDecoder.Result result = decoder.getResult();
            if (result != null) {
                if (result.type != ResultType.SUCCESS) {
                    fountain = null;
                    throw new IOException("喷泉码校验失败，请重新扫描");
                }
                try { data = unpack(result.data); }
                finally { if (data == null) fountain = null; }
            } else if (scanned() > 8 * MAX_PARTS) {
                fountain = null;
                throw new IOException("扫描帧数过多，已重置，请重新对准");
            }
        }

        private static byte[] unpack(byte[] cbor) throws IOException {
            ByteBuffer in = ByteBuffer.wrap(cbor);
            if (number(in, 2) != in.remaining()) throw new IOException("源文件长度不符");
            checkSize(in.remaining());
            return Arrays.copyOfRange(cbor, in.position(), cbor.length);
        }

        private static long number(ByteBuffer in, int type) throws IOException {
            int header = in.get() & 255;
            if ((header >> 5) != type) throw new IOException("喷泉码字段类型错误");
            int n = header & 31;
            if (n < 24) return n;
            if (n == 24) return in.get() & 255;
            if (n == 25) return in.getShort() & 65535;
            if (n == 26) return in.getInt() & 0xffffffffL;
            throw new IOException("喷泉码字段超限");
        }
    }
}
