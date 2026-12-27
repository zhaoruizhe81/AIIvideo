package com.huangguo.mobile;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.util.Log;
import com.huangguo.mobile.OfflineDatabase.Item;
import com.huangguo.mobile.OfflineDatabase.Records;
import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import org.json.JSONArray;
import org.json.JSONObject;

/** 桥、服务及重置共用一把锁。只串行本地状态变更，网络传输始终在锁外。 */
final class OfflineStore {
    private static final Pattern KEY = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    private static final ExecutorService LOCAL = Executors.newSingleThreadExecutor();
    private static boolean permissionAsked;
    private static boolean checked;

    static File root(Context context) { return new File(context.getFilesDir(), "offline"); }

    static String key(String url) {
        if (url == null || !url.startsWith("offline:")) return null;
        String token = url.substring(8);
        return KEY.matcher(token).matches() ? token : null;
    }

    // 播放器线程无需查库。末个文件写完后才创建标志，删除时先撤销标志。
    static File media(Context context, String url) {
        String token = key(url);
        return token == null ? null : ready(new File(root(context), token));
    }

    static File ready(File dir) {
        if (!new File(dir, ".ready").isFile()) return null;
        File mp4 = new File(dir, "video.mp4");
        File media = mp4.isFile() ? mp4 : new File(dir, "index.m3u8");
        return media.isFile() && media.length() > 0 ? media : null;
    }

    static void saveProgress(Context context, String url, long position, long duration, boolean completed) {
        String token = key(url);
        if (token == null || duration <= 0) return;
        Context app = context.getApplicationContext();
        LOCAL.execute(() -> OfflineDatabase.records(app).progress(token,
                Math.min(duration, Math.max(0, position)), duration, completed));
    }

    static void recover(Activity activity) {
        Context app = activity.getApplicationContext();
        LOCAL.execute(() -> {
            synchronized (OfflineStore.class) {
                if (!root(app).exists()) return;
                Records records = OfflineDatabase.records(app);
                if (!checked) {
                    checked = true;
                    File[] dirs = root(app).listFiles();
                    if (dirs != null) for (File dir : dirs) {
                        if (KEY.matcher(dir.getName()).matches() && records.find(dir.getName()) == null) {
                            removeFiles(dir);
                        }
                    }
                }
                if (records.pending()) OfflineService.start(app);
            }
        });
    }

    static synchronized JSONObject list(Context context) throws Exception {
        Records records = OfflineDatabase.records(context);
        JSONArray data = new JSONArray();
        for (Item item : records.all()) {
            if ("done".equals(item.status) && media(context, "offline:" + item.token) == null) {
                item.status = "failed";
                item.error = "文件缺失，请切回原内容源重新下载";
                records.update(item);
            }
            data.put(item.json());
        }
        return new JSONObject().put("items", data).put("free", context.getFilesDir().getUsableSpace());
    }

    static String address(JSONObject args) throws Exception {
        String raw = args.getString("url");
        HttpUrl url = raw.length() > 32768 ? null : HttpUrl.parse(raw);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()) {
            throw new IOException("下载地址无效");
        }
        return url.toString();
    }

    static JSONObject source(Context context, JSONObject args) throws Exception {
        JSONObject config = SourceConfig.read(context);
        if (config == null || !SourceConfig.identity(config).equals(args.optString("source"))) {
            throw new IOException("内容源已切换，请重新选择剧集");
        }
        return config;
    }

    static synchronized boolean add(Activity activity, JSONObject args) throws Exception {
        JSONObject config = source(activity, args);
        String source = SourceConfig.identity(config);
        String id = args.getString("id");
        int ep = args.getInt("episode");
        int height = args.optInt("height");
        if (id.trim().isEmpty() || id.length() > 2048 || ep <= 0 || height < 0 || height > 16384) {
            throw new IOException("剧集信息无效");
        }
        String url = address(args);
        Records records = OfflineDatabase.records(activity);
        Item item = records.episode(source, id, ep);
        boolean fresh = item == null;
        if (fresh) {
            item = new Item();
            item.token = UUID.randomUUID().toString();
            item.id = id;
            item.source = source;
            item.sourceName = SourceConfig.label(config);
            item.title = args.optString("title").trim();
            if (item.title.length() > 512) item.title = item.title.substring(0, 512);
            item.episode = ep;
        } else if (item.pending() || "done".equals(item.status)) return false;
        File base = root(activity);
        if (!base.isDirectory() && !base.mkdirs()) throw new IOException("下载目录不可用");
        if (base.getUsableSpace() < 32L * 1024 * 1024) throw new IOException("手机存储空间不足");
        item.url = url;
        item.profile = new JSONObject().put("headers", config.optJSONObject("headers"))
                .put("origin", config.optString("origin")).toString();
        item.wifi = args.optBoolean("wifi", true);
        item.height = height;
        item.status = "queued";
        item.error = "";
        if (fresh) records.insert(item); else records.update(item);
        OfflineService.start(activity);
        if (!permissionAsked && Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permissionAsked = true;
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.requestPermissions(
                        new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 932);
            });
        }
        return true;
    }

    static boolean transition(Item item, String op) {
        if (op.equals("pause") && item.pending()) item.status = "paused";
        else if (op.equals("resume") && (item.status.equals("paused") || item.status.equals("failed"))
                && !item.url.isEmpty()) item.status = "queued";
        else return false;
        item.error = "";
        return true;
    }

    static synchronized boolean action(Context context, JSONObject args) throws Exception {
        Records records = OfflineDatabase.records(context);
        String op = args.getString("op");
        JSONArray keys = args.getJSONArray("keys");
        boolean failed = false;
        boolean missingSource = false;
        for (int i = 0; i < keys.length(); i++) {
            Item item = records.find(keys.getString(i));
            if (item == null) continue;
            if (op.equals("delete")) {
                OfflineService.cancel(item.token);
                records.delete(item.token);
                if (!removeFiles(new File(root(context), item.token))) failed = true;
            } else if (transition(item, op)) {
                if (op.equals("pause")) OfflineService.cancel(item.token);
                records.update(item);
            } else if (op.equals("resume") && item.status.equals("failed") && item.url.isEmpty()) {
                missingSource = true;
            }
        }
        if (op.equals("resume") && records.pending()) OfflineService.start(context);
        else OfflineService.wake();
        if (failed) throw new IOException("部分文件清理失败，请重启应用后再检查");
        if (missingSource) throw new IOException("部分文件缺失，请切回原内容源重新下载");
        return true;
    }

    static synchronized void reset(Context context, StringBuilder failed) {
        Records records = OfflineDatabase.records(context);
        for (Item item : records.all()) {
            OfflineService.cancel(item.token);
            records.delete(item.token);
        }
        OfflineService.wake();
        if (!removeFiles(root(context))) failed.append("offline ");
    }

    static boolean removeFiles(File dir) {
        if (!dir.exists()) return true;
        File marker = new File(dir, ".ready");
        if (marker.isFile() && !marker.delete()) Log.w("HG.Offline", "清理完成标记失败");
        File[] files = dir.listFiles();
        if (files != null) for (File child : files) {
            if (child.isDirectory()) removeFiles(child);
            else if (!child.delete() && child.exists()) Log.w("HG.Offline", "清理离线文件失败");
        }
        return dir.delete() || !dir.exists();
    }
}
