package com.huangguo.mobile;

import android.util.Log;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 并发查清单，下载时探测镜像吞吐量并校验 APK。 */
public final class UpdateMirror {

    private static final String UA = "AIIvideo-Updater";

    private UpdateMirror() {}

    public static String fetch(String urlsJson, int timeoutSeconds) {
        return fetch(urlsJson, timeoutSeconds, url -> read(url, timeoutSeconds));
    }

    interface Reader {
        String read(String url) throws Exception;
    }

    /** 所有镜像共用一个截止时间。同版本按配置顺序选择，避免受返回顺序影响。 */
    static String fetch(String urlsJson, int timeoutSeconds, Reader reader) {
        List<String> urls = parse(urlsJson);
        if (urls.isEmpty()) return null;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, urls.size()));
        try {
            List<Callable<String>> tasks = new ArrayList<>();
            for (String url : urls) tasks.add(() -> reader.read(url));
            List<String> bodies = new ArrayList<>();
            for (Future<String> result : pool.invokeAll(tasks, timeoutSeconds, TimeUnit.SECONDS)) {
                if (result.isCancelled()) continue;
                try {
                    bodies.add(result.get());
                } catch (java.util.concurrent.ExecutionException error) {
                    Log.d("AIIvideo", "[update] 清单读取失败：" + brief(error));
                }
            }
            return newestOf(bodies);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 从若干份候选清单里挑 versionCode 最大的那份。
     *
     * 抽成独立方法是为了能单测 —— 这一层出错的后果很隐蔽：不会报错，只会
     * 让一部分用户永远收不到更新。网络那部分（read）交给真机验。
     */
    static String newestOf(List<String> bodies) {
        String best = null;
        long bestCode = 0;
        for (String body : bodies) {
            UpdateManager.Candidate candidate = UpdateManager.parseCandidate(body);
            if (candidate != null && candidate.code > bestCode) {
                bestCode = candidate.code;
                best = body;
            }
        }
        return best;
    }

    /** 单行异常摘要。 */
    private static String brief(Throwable e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : (": " + message));
    }

    private static final int PROBE_BYTES = 262144;

    interface Opener {
        HttpURLConnection open(String url, int timeoutSeconds, String range) throws Exception;
    }

    // 只比较读满同样字节数的耗时，避免把快速返回的短错误页当成最快镜像。
    private static long probe(String url, int bytes, Opener opener) throws Exception {
        long started = System.nanoTime();
        HttpURLConnection conn = opener.open(url, 6, "bytes=0-" + (bytes - 1));
        if (conn == null) throw new IOException("连不上测速地址");
        try {
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int left = bytes;
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    int read = in.read(buf, 0, Math.min(left, buf.length));
                    if (read <= 0) throw new IOException("测速样本不足");
                    left -= read;
                }
                return System.nanoTime() - started;
            }
        } finally {
            conn.disconnect();
        }
    }

    /** 只测一轮。不支持 Range 或超时的地址按原顺序留作最后的整包重试。 */
    static List<String> pick(String urlsJson, long size, Opener opener) throws InterruptedException {
        List<String> urls = new ArrayList<>(new LinkedHashSet<>(parse(urlsJson)));
        if (urls.size() < 2) return urls;
        int bytes = (int) Math.min(size, PROBE_BYTES);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, urls.size()));
        try {
            List<Callable<Long>> tasks = new ArrayList<>();
            for (String url : urls) tasks.add(() -> probe(url, bytes, opener));
            List<Future<Long>> probes = pool.invokeAll(tasks, 6, TimeUnit.SECONDS);
            Map<String, Long> times = new HashMap<>();
            for (int i = 0; i < urls.size(); i++) {
                Future<Long> result = probes.get(i);
                if (result.isCancelled()) continue;
                try {
                    times.put(urls.get(i), result.get());
                } catch (java.util.concurrent.ExecutionException error) {
                    Log.d("AIIvideo", "[update] 测速失败：" + brief(error.getCause()));
                }
            }
            urls.sort(Comparator.comparingLong(url -> times.getOrDefault(url, Long.MAX_VALUE)));
            return urls;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 手动处理镜像和 GitHub 附件的重定向，限制跳转次数。 */
    static HttpURLConnection open(String url, int timeoutSeconds, String range) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            if (Thread.currentThread().isInterrupted()) return null;
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(timeoutSeconds * 1000);
            conn.setReadTimeout(timeoutSeconds * 1000);
            conn.setRequestProperty("User-Agent", UA);
            if (range != null) conn.setRequestProperty("Range", range);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.length() == 0) return null;
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return conn;
        }
        return null;
    }

    /** 忽略超过 1 MiB 的清单。 */
    public static String read(String url, int timeoutSeconds) {
        HttpURLConnection conn = null;
        try {
            conn = open(url, timeoutSeconds, null);
            if (conn == null) return null;
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int read;
            int total = 0;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                total += read;
                if (total > 1048576 || Thread.currentThread().isInterrupted()) return null;
            }
            return new String(out.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            Log.d("AIIvideo", "[update] 清单地址拉取失败 " + url + "：" + brief(e));
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    static File download(UpdateManager.Candidate target, File dest, UpdateManager.Progress sink,
                         Opener opener) throws Exception {
        if (dest.exists() && !dest.delete()) throw new IOException("旧安装包清理失败");
        Exception failure = null;
        for (String url : pick(target.mirrors, target.size, opener)) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (failure != null) sink.onPercent(0);
            HttpURLConnection conn = null;
            try {
                conn = opener.open(url, 30, null);
                if (conn == null) throw new IOException("连不上下载地址");
                int code = conn.getResponseCode();
                if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                long length = conn.getContentLengthLong();
                if (length >= 0 && length != target.size) throw new IOException("安装包长度与清单不符");
                return copyVerified(conn.getInputStream(), target.size, dest, sink, target.digest);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception error) {
                failure = error;
                Log.d("AIIvideo", "[update] 镜像下载失败：" + brief(error));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        if (failure != null) throw failure;
        throw new IOException("没有可用的下载地址");
    }

    static File copyVerified(InputStream source, long total, File dest, UpdateManager.Progress sink,
                             String digest) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = source; FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            long done = 0;
            int lastPct = -1;
            while (done < total) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                int read = in.read(buf, 0, (int) Math.min(buf.length, total - done));
                if (read <= 0) throw new IOException("下载包被截断");
                out.write(buf, 0, read);
                md.update(buf, 0, read);
                done += read;
                int pct = (int) Math.min(99, done * 100.0 / total);
                if (pct != lastPct) {
                    lastPct = pct;
                    sink.onPercent(pct);
                }
            }
            // 即使没有 Content-Length，也只多看一个字节，绝不写入超限内容。
            if (total <= 0 || in.read() != -1) throw new IOException("下载包超过清单大小");
        } catch (Exception failure) {
            deletePartial(dest);
            throw failure;
        }
        StringBuilder hex = new StringBuilder("sha256:");
        for (byte b : md.digest()) {
            hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        if (digest == null || !MessageDigest.isEqual(
                digest.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                hex.toString().getBytes(StandardCharsets.UTF_8))) {
            deletePartial(dest);
            throw new IOException("下载包的 SHA-256 与清单不符");
        }
        sink.onPercent(100);
        return dest;
    }

    private static void deletePartial(File dest) {
        if (dest.exists() && !dest.delete()) {
            Log.d("AIIvideo", "[update] 残包删除失败：" + dest.getName());
        }
    }

    /** JSON 数组 → 只留 https 的。也容忍传单个 url 字符串。 */
    static List<String> parse(String urlsJson) {
        List<String> out = new ArrayList<String>();
        if (urlsJson == null || urlsJson.length() == 0) return out;
        try {
            JSONArray array = new JSONArray(urlsJson);
            for (int i = 0; i < array.length(); i++) {
                String url = array.optString(i, "");
                if (url != null && url.startsWith("https://")) out.add(url);
            }
        } catch (Throwable e) {
            if (urlsJson.startsWith("https://")) out.add(urlsJson.trim());
        }
        return out;
    }
}
