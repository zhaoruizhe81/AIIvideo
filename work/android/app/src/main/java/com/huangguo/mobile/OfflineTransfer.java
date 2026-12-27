package com.huangguo.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 每个任务独占一个私有目录和一个传输实例，取消后由新实例接续。 */
final class OfflineTransfer {
    interface Observer {
        boolean cancelled();
        void progress(long bytes, long total);
    }

    static final class Failure extends IOException {
        Failure(String message) { super(message); }
    }

    private static final long MIB = 1024L * 1024;
    private static final long MAX_VIDEO = 16 * 1024 * MIB;
    private static final long MAX_SEGMENT = 256 * MIB;
    private static final long RESERVE = 32 * MIB;
    private static final int MAX_PLAYLIST = 2 * 1024 * 1024;
    private static final Pattern RANGE = Pattern.compile("(?i)bytes ([0-9]{1,18})-([0-9]{1,18})/([0-9]{1,18})");
    private static final Pattern STRONG_ETAG = Pattern.compile("\"[!#-~]{0,1024}\"");
    private static final Pattern SEGMENT = Pattern.compile("seg[0-9]+\\.(?:ts|mp4|m4s)");

    private final SiteProfile profile;
    private final Observer observer;
    private final byte[] buffer = new byte[64 * 1024];
    private volatile boolean stopped;
    private volatile Call active;
    private long lastProgress;

    OfflineTransfer(SiteProfile profile, Observer observer) {
        this.profile = profile;
        this.observer = observer;
    }

    void cancel() {
        stopped = true;
        Call call = active;
        if (call != null) call.cancel();
    }

    private void check() throws Failure {
        if (stopped || Thread.currentThread().isInterrupted() || (observer != null && observer.cancelled())) {
            throw new Failure("下载已取消");
        }
    }

    private void report(long bytes, long total, boolean force) throws Failure {
        long now = System.nanoTime();
        if (observer != null && (force || now - lastProgress >= 250_000_000L)) {
            lastProgress = now;
            observer.progress(bytes, total);
        }
        check();
    }

    static JSONArray qualities(String url, SiteProfile profile) throws IOException {
        OfflineTransfer probe = new OfflineTransfer(profile, null);
        JSONArray result = new JSONArray();
        try (Response response = probe.open(address(url), null)) {
            long length = length(response, 0);
            if (playlist(response)) {
                OfflineHls hls = readPlaylist(response, length);
                if (hls.master()) {
                    for (int height : hls.heights()) result.put(new JSONObject().put("height", height));
                } else {
                    result.put(new JSONObject().put("height", 0));
                }
            } else {
                requireMedia(response, "video.mp4");
                JSONObject single = new JSONObject().put("height", 0);
                if (length > 0) single.put("bytes", length);
                result.put(single);
            }
            return result;
        } catch (Failure e) {
            throw e;
        } catch (IOException | JSONException | IllegalArgumentException e) {
            throw new Failure("暂时无法获取视频清晰度");
        }
    }

    String download(String url, File dir, int height) throws IOException {
        try {
            check();
            if (!dir.isDirectory()) throw new Failure("下载目录不可用");
            return transfer(address(url), dir, height);
        } catch (Failure e) {
            throw e;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            check();
            throw new Failure("下载中断，请检查网络和存储空间后重试");
        } finally {
            active = null;
        }
    }

    private String transfer(HttpUrl url, File dir, int height) throws IOException {
        File partial = new File(dir, "video.part");
        File version = new File(dir, "video.resume");
        Resume resume = Resume.read(partial, version, url);
        OfflineHls hls;
        while (true) {
            try (Response response = open(url, resume)) {
                long offset = 0;
                if (resume != null && (response.code() == 416 || response.code() == 206)) {
                    if (!resume.matches(response)) {
                        // 弱校验、换版、越界或分段响应不完整时，仅重试一次完整 GET。
                        resume = null;
                        continue;
                    }
                    offset = resume.offset;
                }
                long total = length(response, offset);
                if (offset > 0 || !playlist(response)) {
                    if (offset == 0) {
                        requireMedia(response, "video.mp4");
                        if (total > MAX_VIDEO) throw tooLarge();
                        clearSegments(dir);
                        // 先移除旧版本的字节，再写新版本标记，避免进程退出后混拼。
                        Files.deleteIfExists(partial.toPath());
                        Files.deleteIfExists(version.toPath());
                        String tag = etag(response);
                        if (tag != null) {
                            write(version, hash(url.toString()) + "\n" + hash(response.request().url().toString())
                                    + "\n" + tag + "\n" + total);
                        }
                    }
                    try {
                        report(offset, total, true);
                        long bytes = copy(response, partial, offset, total, false);
                        report(bytes, total, true);
                        move(partial, new File(dir, "video.mp4"));
                    } finally {
                        if (!version.isFile()) Files.deleteIfExists(partial.toPath());
                    }
                    Files.deleteIfExists(version.toPath());
                    return "video.mp4";
                }
                hls = readPlaylist(response, total);
                break;
            }
        }
        if (hls.master()) {
            try (Response response = open(hls.select(height), null)) {
                hls = readPlaylist(response, length(response, 0));
                if (hls.master()) throw new Failure("暂不支持多层主清单");
            }
        }
        Files.deleteIfExists(partial.toPath());
        Files.deleteIfExists(version.toPath());
        Files.deleteIfExists(new File(dir, "video.mp4").toPath());
        return segments(hls, dir);
    }

    private String segments(OfflineHls hls, File dir) throws IOException {
        File journal = new File(dir, "hls.resume");
        File partial = new File(dir, "seg.part");
        long bytes = 0;
        // 记录清单指纹和各分片的完整长度。只有改名完成、长度也已记账的文件才能复用。
        try (RandomAccessFile state = new RandomAccessFile(journal, "rw")) {
            if (state.length() < 65 || !hls.identity.equals(state.readLine())) {
                state.setLength(0);
                deleteParts(dir);
                state.writeBytes(hls.identity + "\n");
            }
            boolean resumed = true;
            for (OfflineHls.Part part : hls.parts) {
                check();
                File target = new File(dir, part.name);
                long position = state.getFilePointer();
                long saved = state.length() >= position + 8 ? state.readLong() : 0;
                if (saved > 0 && saved <= MAX_SEGMENT && target.isFile() && target.length() == saved) {
                    bytes += saved;
                    if (bytes > MAX_VIDEO) throw tooLarge();
                } else {
                    if (resumed) report(bytes, 0, true);
                    resumed = false;
                    try (Response response = open(part.url, null)) {
                        long size = length(response, 0);
                        requireMedia(response, part.name);
                        long end = copy(response, partial, bytes, size, true);
                        if (part.name.endsWith(".ts") && (end - bytes) % 188 != 0) throw incomplete();
                        check();
                        move(partial, target);
                        state.seek(position);
                        state.writeLong(end - bytes);
                        bytes = end;
                    }
                }
                report(bytes, 0, false);
            }
        } finally {
            Files.deleteIfExists(partial.toPath());
        }
        report(bytes, 0, true);
        write(new File(dir, "index.m3u8"), hls.playlist());
        Files.deleteIfExists(journal.toPath());
        return "index.m3u8";
    }

    private long copy(Response response, File file, long base, long size, boolean segment) throws IOException {
        long expected = segment || size == 0 ? size : size - base;
        long limit = Math.min(MAX_VIDEO - base, segment ? MAX_SEGMENT : MAX_VIDEO);
        if (expected > limit) throw tooLarge();
        space(file.getParentFile(), expected > 0 ? expected : 4 * MIB);
        long written = 0, nextSpaceCheck = 4 * MIB;
        InputStream input = response.body().byteStream();
        try (FileOutputStream output = new FileOutputStream(file, !segment && base > 0)) {
            int n;
            while ((n = input.read(buffer)) != -1) {
                check();
                written += n;
                if (written > limit) throw tooLarge();
                if (expected > 0 && written > expected) throw incomplete();
                if (written >= nextSpaceCheck) {
                    space(file.getParentFile(), expected > 0 ? expected - written + n : 4 * MIB);
                    nextSpaceCheck = written + 4 * MIB;
                }
                output.write(buffer, 0, n);
                report(base + written, segment ? 0 : size, false);
            }
        }
        if (written == 0 || (expected > 0 && written != expected)) throw incomplete();
        return base + written;
    }

    private Response open(HttpUrl url, Resume resume) throws IOException {
        check();
        Request.Builder request = new Request.Builder().url(url);
        Outbound.applyHeaders(request, profile, url.toString());
        request.header("Accept-Encoding", "identity").removeHeader("Range").removeHeader("If-Range");
        if (resume != null) {
            request.header("Range", "bytes=" + resume.offset + "-").header("If-Range", resume.tag);
        }
        Call call = MediaProxy.relayClient(profile).newCall(request.build());
        if (observer == null) call.timeout().timeout(12, TimeUnit.SECONDS);
        active = call;
        check();
        return call.execute();
    }

    private static HttpUrl address(String text) throws Failure {
        HttpUrl url = text == null ? null : HttpUrl.parse(text);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()) {
            throw new Failure("视频地址无效");
        }
        return url;
    }

    /** 仅接受完整实体或从指定偏移一直到实体末尾的单一区间。 */
    private static long length(Response response, long offset) throws Failure {
        if (response.code() != 200 && response.code() != 206) {
            throw new Failure("视频请求失败（" + response.code() + "）");
        }
        if (response.body() == null || !"identity".equalsIgnoreCase(response.header("Content-Encoding", "identity"))) {
            throw incomplete();
        }
        long size = response.body().contentLength();
        if (response.code() == 200) {
            if (offset != 0 || response.header("Content-Range") != null) throw incomplete();
            return Math.max(0, size);
        }
        Matcher range = RANGE.matcher(response.header("Content-Range", ""));
        if (response.headers("Content-Range").size() != 1 || !range.matches()) throw incomplete();
        long total = Long.parseLong(range.group(3));
        if (offset >= total || Long.parseLong(range.group(1)) != offset
                || Long.parseLong(range.group(2)) != total - 1
                || (size >= 0 && size != total - offset)) throw incomplete();
        return total;
    }

    private static String etag(Response response) {
        String tag = response.header("ETag", "");
        return response.headers("ETag").size() == 1 && STRONG_ETAG.matcher(tag).matches() ? tag : null;
    }

    private static final class Resume {
        final long offset, total;
        final String destination, tag;

        Resume(long offset, long total, String destination, String tag) {
            this.offset = offset;
            this.total = total;
            this.destination = destination;
            this.tag = tag;
        }

        static Resume read(File file, File version, HttpUrl url) throws IOException {
            long offset = file.length();
            if (offset == 0 || offset >= MAX_VIDEO || !version.isFile() || version.length() > 2048) return null;
            List<String> lines = Files.readAllLines(version.toPath(), UTF_8);
            if (lines.size() != 4 || !hash(url.toString()).equals(lines.get(0))
                    || !STRONG_ETAG.matcher(lines.get(2)).matches() || !lines.get(3).matches("[0-9]{1,18}")) return null;
            long total = Long.parseLong(lines.get(3));
            if (total != 0 && offset >= total) return null;
            return new Resume(offset, total, lines.get(1), lines.get(2));
        }

        boolean matches(Response response) throws IOException {
            if (!tag.equals(etag(response)) || !destination.equals(hash(response.request().url().toString()))) return false;
            try {
                long current = length(response, offset);
                return total == 0 || total == current;
            } catch (Failure invalidRange) {
                return false;
            }
        }
    }

    private static boolean playlist(Response response) throws IOException {
        String head = new String(response.peekBody(10).bytes(), UTF_8);
        return head.startsWith("#EXTM3U") || head.startsWith("\ufeff#EXTM3U");
    }

    private static OfflineHls readPlaylist(Response response, long length) throws IOException {
        if (length > MAX_PLAYLIST) throw new Failure("视频清单过大");
        byte[] data = Assets.read(response.body().byteStream(), MAX_PLAYLIST);
        if (length > 0 && data.length != length) throw incomplete();
        return OfflineHls.parse(response.request().url(), new String(data, UTF_8));
    }

    private static void requireMedia(Response response, String name) throws IOException {
        // 以实际容器头识别伪装后缀，也阻止把错误页、二级清单等交给本地播放器。
        boolean ts = name.endsWith(".ts");
        byte[] head = response.peekBody(ts ? 377 : 16).bytes();
        if (ts) {
            if (head.length < 188) throw unsupported();
            for (int i = 0; i < head.length; i += 188) if (head[i] != 0x47) throw unsupported();
            return;
        }
        if (head.length < 12) throw unsupported();
        String box = new String(head, 4, 4, UTF_8);
        if (name.endsWith(".m4s")) {
            if (!box.matches("styp|sidx|moof|emsg|prft")) throw unsupported();
        } else if (!box.equals("ftyp") || new String(head, 8, 4, UTF_8).matches("avif|avis|heic|mif1|qt  ")) {
            throw unsupported();
        }
    }

    static String hash(String value) throws IOException {
        try {
            return SiteProfile.hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new Failure("下载记录校验失败");
        }
    }

    private static void clearSegments(File dir) throws IOException {
        Files.deleteIfExists(new File(dir, "index.m3u8").toPath());
        Files.deleteIfExists(new File(dir, "seg.part").toPath());
        Files.deleteIfExists(new File(dir, "hls.resume").toPath());
        deleteParts(dir);
    }

    private static void deleteParts(File dir) throws IOException {
        File[] old = dir.listFiles((parent, name) -> SEGMENT.matcher(name).matches());
        if (old == null) throw new Failure("读取下载目录失败");
        for (File file : old) Files.deleteIfExists(file.toPath());
    }

    private static void write(File file, String text) throws IOException {
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            Files.write(temp.toPath(), text.getBytes(UTF_8));
            move(temp, file);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static void move(File temp, File target) throws IOException {
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void space(File dir, long required) throws Failure {
        if (dir.getUsableSpace() < RESERVE + required) throw new Failure("存储空间不足，请清理后重试");
    }

    private static Failure incomplete() { return new Failure("视频数据不完整，请重试"); }
    private static Failure tooLarge() { return new Failure("视频或分段超过下载大小限制"); }
    private static Failure unsupported() { return new Failure("暂不支持下载此视频格式"); }
}
