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
import java.util.List;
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

    /**
     * 并发下载前 256KB，返回**真实下载最快**的那条。全部失败返回第一个
     * （让下载端给出真实错误）。
     *
     * 为什么不用 HEAD 探速：GitHub 的 release asset 在边缘节点回 302 很快，
     * HEAD 一测全是 30ms，但真正的下行被限得厉害（实测 52KB/s，60MB 要下
     * 二十分钟）；gh 镜像反过来 —— TTFB 慢一点，带宽却够。只探头会把最慢的
     * 那条选出来，所以这里直接拉一段数据来计时。
     */
    private static final int PROBE_BYTES = 262144;

    public static String pick(String urlsJson) {
        final List<String> urls = parse(urlsJson);
        if (urls.isEmpty()) return "";
        if (urls.size() == 1) return urls.get(0);

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, urls.size()));
        try {
            List<Future<Long>> probes = new ArrayList<Future<Long>>();
            for (int i = 0; i < urls.size(); i++) {
                final String url = urls.get(i);
                probes.add(pool.submit(new Callable<Long>() {
                    @Override public Long call() {
                        long started = System.currentTimeMillis();
                        HttpURLConnection conn = null;
                        try {
                            conn = open(url, 8, "bytes=0-" + (PROBE_BYTES - 1));
                            if (conn == null) return Long.MAX_VALUE;
                            int code = conn.getResponseCode();
                            // 200 是服务器不支持 Range（那就照读），206 是正常分段。
                            if (code != 200 && code != 206) return Long.MAX_VALUE;
                            InputStream in = conn.getInputStream();
                            byte[] buf = new byte[8192];
                            int total = 0;
                            int read;
                            while (total < PROBE_BYTES) {
                                read = in.read(buf);
                                if (read <= 0) break;
                                total += read;
                            }
                            if (total <= 0) return Long.MAX_VALUE;
                            return System.currentTimeMillis() - started;
                        } catch (Throwable e) {
                            // 测速失败是常态（挂掉的镜像排到最后），但一个都不留痕的话，
                            // 「四条全挂、永远选中第一条」这类故障没人能对账。
                            Log.d("AIIvideo", "[update] 测速失败 " + url + "：" + brief(e));
                            return Long.MAX_VALUE;
                        } finally {
                            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
                        }
                    }
                }));
            }
            long best = Long.MAX_VALUE;
            String bestUrl = urls.get(0);
            for (int i = 0; i < probes.size(); i++) {
                try {
                    long cost = probes.get(i).get(6, TimeUnit.SECONDS).longValue();
                    if (cost < best) { best = cost; bestUrl = urls.get(i); }
                } catch (Throwable ignored) {}
            }
            return bestUrl;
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

    public static File download(String url, File dest, Object sink, String digest)
            throws Exception {
        HttpURLConnection conn = open(url, 30, null);
        if (conn == null) throw new IOException("连不上下载地址");
        try {
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            return copyVerified(conn.getInputStream(), conn.getContentLengthLong(), dest,
                    pct -> emit(sink, pct), digest);
        } finally {
            conn.disconnect();
        }
    }

    static File copyVerified(InputStream source, long total, File dest, UpdateManager.Progress sink,
                             String digest) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = source; FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            long done = 0;
            int lastPct = -1;
            int read;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                md.update(buf, 0, read);
                done += read;
                if (total > 0) {
                    int pct = (int) Math.min(99, done * 100 / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        sink.onPercent(pct);
                    }
                }
            }
        } catch (IOException failure) {
            dest.delete();
            throw failure;
        }
        StringBuilder hex = new StringBuilder("sha256:");
        for (byte b : md.digest()) {
            hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        if (digest == null || !MessageDigest.isEqual(
                digest.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                hex.toString().getBytes(StandardCharsets.UTF_8))) {
            dest.delete();
            throw new IOException("下载包的 sha256 不对，可能被截断了");
        }
        sink.onPercent(100);
        return dest;
    }

    private static void emit(Object sink, int pct) {
        if (sink == null) return;
        try {
            if (sink instanceof UpdateManager.Progress) {
                ((UpdateManager.Progress) sink).onPercent(pct);
                return;
            }
            java.lang.reflect.Method method = sink.getClass().getMethod("onPercent", int.class);
            method.invoke(sink, Integer.valueOf(pct));
        } catch (Exception error) {
            Log.d("AIIvideo", "[update] 进度通知失败：" + brief(error));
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
