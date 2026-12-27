package com.huangguo.mobile;

import android.content.Context;
import org.json.JSONObject;

/** 页面取走一次返回现场并写入片单。下载进度独立按下载编号保存。 */
final class VlcProgress {
    private static final String PREFS = "hg_player";
    private static final String KEY_LAST = "last";
    private VlcProgress() {}

    /** 页面回到前台时读走一次，读完就清 —— 同一条记录不能被算了两次。 */
    static JSONObject takeLastSession(Context context) {
        try {
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_LAST, "");
            if (raw == null || raw.length() == 0) return null;
            prefs.edit().remove(KEY_LAST).apply();
            return new JSONObject(raw);
        } catch (Throwable e) {
            return null;
        }
    }
    static long singlePosition(long pending, long saved, long live) {
        if (pending > 2000) return pending;
        return live > 0 ? live : saved;
    }
    static boolean shouldSeek(String url, long start, long duration) {
        // 下载页已按完播状态处理重播，保留所有有效的毫秒续播点。
        if (OfflinePlayback.isUrl(url)) return start > 0 && start < duration;
        return start > 2000 && start < duration - 3000;
    }
    static JSONObject feedRecord(VlcPlaylist list, VlcSession session, int pos, String url,
                                 long position, long duration) throws org.json.JSONException {
        return record(list, pos, url, position, duration, session.isFinished(pos), "");
    }
    static String progressMode(boolean feedMode) {
        return progressMode(feedMode, false);
    }
    static String progressMode(boolean feedMode, boolean feedListMode) {
        if (!feedMode) return "single";
        return feedListMode ? "feedList" : "feed";
    }

    static JSONObject record(VlcPlaylist list, int pos, String url, long position, long duration,
                             boolean finished, String errorText) throws org.json.JSONException {
        JSONObject record = new JSONObject();
        record.put("url", url);
        record.put("id", list.pageVideoId(pos));
        record.put("episode", list.pageEpisode(pos));
        record.put("title", list.pageTitle(pos));
        record.put("cover", list.pageCover(pos));
        record.put("source", list.pageSource(pos));
        record.put("position", position);
        record.put("duration", duration);
        record.put("finished", finished);
        record.put("mode", progressMode(list.feedMode, list.feedListMode));
        record.put("error", errorText);
        record.put("at", System.currentTimeMillis());
        return record;
    }

    static void save(Context context, JSONObject record) {
        String url = record.optString("url", "");
        if (OfflinePlayback.isUrl(url) && !"feedList".equals(record.optString("mode"))) {
            long position = record.optLong("position");
            long duration = record.optLong("duration");
            boolean completed = record.optBoolean("finished");
            if (duration > 0 && (completed || position > 0)) {
                OfflineStore.saveProgress(context, url, position, duration, completed);
            }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST, record.toString()).apply();
    }
}
