package com.huangguo.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** 检查与缓存共用同一份已验证的候选，下载开始时固定目标。 */
final class UpdateManager {
    private static final long AUTO_INTERVAL_MS = 12 * 3600000L;
    private static final long AUTO_RETRY_MS = 30 * 60000L;
    private static final int MANUAL_LIMIT = 5;
    private static final long MANUAL_WINDOW_MS = 3600000L;
    private static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+");
    // 互斥与进度共用进程内任务，重建 Activity 后仍能读到本次下载的目标。
    private static final AtomicReference<Download> ACTIVE = new AtomicReference<>();
    private final Context context;
    private final SharedPreferences preferences;
    private volatile Candidate candidate;

    interface Progress {
        void onPercent(int percent);
    }

    private static final class Download {
        final Candidate target;
        volatile int percent;

        Download(Candidate target) {
            this.target = target;
        }
    }

    interface DownloadTask {
        File run(Progress progress) throws Exception;
    }

    UpdateManager(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences("updates", 0);
        candidate = parseCandidate(preferences.getString("available_manifest", null));
    }

    public boolean isDownloading() {
        return ACTIVE.get() != null;
    }

    JSONObject downloadStatus() throws Exception {
        PackageInfo self = installed();
        return downloadStatus(candidate, installedVersionCode(self), self.versionName);
    }

    static JSONObject downloadStatus(Candidate cached, long code, String version) throws Exception {
        Download active = ACTIVE.get();
        if (active == null) return replayCached(cached, code, version).put("downloading", false);
        return active.target.available(version).put("downloading", true).put("progress", active.percent);
    }

    static File exclusiveDownload(Candidate target, Progress sink, DownloadTask task) throws Exception {
        Download active = new Download(target);
        if (!ACTIVE.compareAndSet(null, active)) {
            throw new IllegalStateException("已有更新在下载中");
        }
        try {
            return task.run(percent -> {
                active.percent = percent;
                // 旧页面失效不应触发换源，重载后的页面仍能查到进度。
                try {
                    if (sink != null) sink.onPercent(percent);
                } catch (RuntimeException error) {
                    Log.d("AIIvideo", "[update] 进度通知失败", error);
                }
            });
        } finally {
            ACTIVE.set(null);
        }
    }

    File download(Progress progress) throws Exception {
        Candidate target = candidate;
        if (target == null || target.code <= installedVersionCode(installed())) return null;
        return exclusiveDownload(target, progress, tracked -> {
            File dir = new File(context.getCacheDir(), "updates");
            dir.mkdirs();
            File apk = new File(dir, target.apk);
            File[] stale = dir.listFiles();
            if (stale != null) {
                for (File old : stale) {
                    if (!old.equals(apk) && !old.delete()) {
                        Log.d("AIIvideo", "[update] 旧安装包删除失败：" + old.getName());
                    }
                }
            }
            return UpdateMirror.download(target, apk, tracked, UpdateMirror::open);
        });
    }

    static final class Candidate {
        final long code, size;
        final String version, apk, digest, mirrors, notes;

        private Candidate(JSONObject manifest) {
            code = manifest.optLong("versionCode");
            size = manifest.optLong("size");
            version = manifest.optString("versionName");
            String tag = manifest.optString("tag");
            apk = manifest.optString("apk");
            String sha256 = manifest.optString("sha256");
            if (code <= 0 || size <= 0 || !VERSION.matcher(version).matches()
                    || !tag.equals("v" + version) || !apk.equals("AIIvideo-v" + version + "-release.apk")
                    || !sha256.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("发布信息格式有误");
            }
            JSONArray urls = manifest.optJSONArray("urls");
            if (urls == null || UpdateMirror.parse(urls.toString()).isEmpty()) {
                urls = new JSONArray(Endpoints.mirrorsOf(Endpoints.releaseUrl(tag, apk)));
            }
            mirrors = urls.toString();
            digest = "sha256:" + sha256;
            notes = manifest.optString("notes");
        }

        JSONObject available(String currentVersion) throws Exception {
            return status("available").put("version", version).put("currentVersion", currentVersion)
                    .put("notes", notes).put("size", size);
        }
    }

    static Candidate parseCandidate(String raw) {
        if (raw == null) return null;
        try {
            return new Candidate(new JSONObject(raw));
        } catch (Exception invalid) {
            return null;
        }
    }

    private PackageInfo installed() throws Exception {
        return context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
    }

    private static long installedVersionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    /** 本地桥线程只读快照，不与网络检查争锁，也不会把旧候选写回。 */
    JSONObject cached() throws Exception {
        PackageInfo self = installed();
        return replayCached(candidate, installedVersionCode(self), self.versionName);
    }

    static JSONObject replayCached(Candidate target, long code, String version) throws Exception {
        return target != null && target.code > code ? target.available(version) : status("none");
    }

    private boolean allowManual(long now) {
        ArrayList<Long> recent = new ArrayList<>();
        for (String raw : preferences.getString("manual_checks", "").split(",")) {
            try {
                long at = Long.parseLong(raw);
                if (at <= now && now - at < MANUAL_WINDOW_MS) recent.add(at);
            } catch (NumberFormatException ignored) {
                // 空记录或损坏的单项不计入限额。
            }
        }
        if (recent.size() >= MANUAL_LIMIT) return false;
        recent.add(now);
        StringBuilder joined = new StringBuilder();
        for (Long at : recent) {
            if (joined.length() > 0) joined.append(',');
            joined.append(at);
        }
        preferences.edit().putString("manual_checks", joined.toString()).apply();
        return true;
    }

    synchronized JSONObject check(boolean manual) throws Exception {
        long now = System.currentTimeMillis();
        long lastAuto = preferences.getLong("last_auto_check", 0L);
        if (manual) {
            if (!allowManual(now)) return status("throttled");
        } else if (lastAuto > 0 && now >= lastAuto && now - lastAuto < AUTO_INTERVAL_MS) {
            return cached();
        }

        String raw = UpdateMirror.fetch(Endpoints.UPDATE_MANIFEST, 15);
        Candidate latest = parseCandidate(raw);
        if (latest == null) {
            Log.d("AIIvideo", "[update] 所有镜像均未返回有效清单");
            return failedCheck(manual, now, cached(),
                    at -> preferences.edit().putLong("last_auto_check", at).apply());
        }

        PackageInfo self = installed();
        SharedPreferences.Editor editor = preferences.edit().putLong("last_auto_check", now);
        if (latest.code <= installedVersionCode(self)) {
            candidate = null;
            editor.remove("available_manifest").apply();
            return status("current").put("version", self.versionName);
        }
        candidate = latest;
        editor.putString("available_manifest", raw).apply();
        return latest.available(self.versionName);
    }

    static JSONObject failedCheck(boolean manual, long now, JSONObject cached, LongConsumer saveAutoTime)
            throws Exception {
        // 手动失败不改变自动计划。自动失败沿用旧时间戳格式，半小时后可重试。
        if (!manual) saveAutoTime.accept(now - AUTO_INTERVAL_MS + AUTO_RETRY_MS);
        if (!"available".equals(cached.optString("status"))) return status("unpublished");
        return manual ? status("unpublished").put("available_manifest", cached) : cached;
    }

    private static JSONObject status(String state) throws Exception {
        return new JSONObject().put("status", state);
    }
}
