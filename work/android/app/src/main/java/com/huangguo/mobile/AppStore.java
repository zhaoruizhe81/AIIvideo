package com.huangguo.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.huangguo.mobile.LibraryDatabase.Entry;
import com.huangguo.mobile.LibraryDatabase.MigrationFlag;
import com.huangguo.mobile.LibraryDatabase.Records;
import com.huangguo.mobile.LibraryDatabase.Search;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

/** 页面缓存沿用偏好文件。片单、进度和搜索的同步接口由桥队列或播放器工作线程调用。 */
final class AppStore {
    private static final String PREFS = "dual-data-hongguo";
    private static final String LEGACY = "preferences-v1";
    private static final String SEARCH = "web-search-v1";
    private final Context context;
    private final SharedPreferences preferences;

    AppStore(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    synchronized JSONObject cached(String key) {
        try {
            String raw = preferences.getString("cache:" + key, null);
            return raw == null ? null : new JSONObject(raw);
        } catch (Exception error) {
            Log.w("AIIvideo", "[store] 页面缓存损坏 key=cache:" + key, error);
            return null;
        }
    }

    synchronized void saveCache(String cacheKey, JSONObject data) throws Exception {
        String prefKey = "cache:" + cacheKey;
        SharedPreferences.Editor editor = preferences.edit().putString(prefKey,
                new JSONObject().put("at", System.currentTimeMillis()).put("data", data).toString());
        Map<String, Long> ages = new HashMap<>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("cache:") && !"cache:home".equals(key) && !key.equals(prefKey)) {
                try {
                    ages.put(key, new JSONObject(String.valueOf(entry.getValue())).optLong("at"));
                } catch (Exception error) {
                    editor.remove(key);
                }
            }
        }
        int limit = "home".equals(cacheKey) ? 80 : 79;
        if (ages.size() > limit) {
            ArrayList<String> oldest = new ArrayList<>(ages.keySet());
            oldest.sort(Comparator.comparingLong(ages::get));
            for (int i = 0; i < ages.size() - limit; i++) editor.remove(oldest.get(i));
        }
        editor.apply();
    }

    synchronized void clearCache() {
        SharedPreferences.Editor editor = preferences.edit();
        for (String key : preferences.getAll().keySet()) {
            if (key.startsWith("cache:")) editor.remove(key);
        }
        editor.apply();
    }

    private interface Work<T> {
        T run(Records records, String source) throws Exception;
    }

    private <T> T transaction(Work<T> work) {
        return transactionWithConfig((records, source, config) -> work.run(records, source));
    }

    private interface ConfigWork<T> {
        T run(Records records, String source, JSONObject config) throws Exception;
    }

    private <T> T transactionWithConfig(ConfigWork<T> work) {
        LibraryDatabase db = LibraryDatabase.get(context);
        return db.runInTransaction(() -> {
            Records records = db.records();
            JSONObject config = SourceConfig.read(context);
            String identity = SourceConfig.identity(config);
            String source = identity.isEmpty() ? "hongguo" : identity;
            // 首次启动可以直接浏览媒体库。等有真实来源后再归属旧版无来源的记录。
            if (!identity.isEmpty() && !records.migrated(LEGACY)) {
                LibraryData.migrate(records, preferences, SourceConfig.legacyIdentity(config, source));
                records.mark(new MigrationFlag(LEGACY));
            }
            return work.run(records, source, config);
        });
    }

    // 先提交两个迁移标记。即使清偏好之前进程退出，重启也不会再次读入旧记录。
    static void resetAll(Context context) {
        LibraryDatabase db = LibraryDatabase.get(context);
        db.runInTransaction(() -> {
            Records records = db.records();
            records.resetEntries();
            records.resetSearch();
            records.resetClaims();
            records.mark(new MigrationFlag(LEGACY));
            records.mark(new MigrationFlag(SEARCH));
        });
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()) {
            throw new IllegalStateException("旧片单清理失败");
        }
    }

    private static long nextTime(long previous) {
        return Math.max(System.currentTimeMillis(), previous + 1);
    }

    private boolean toggle(String kind, JSONObject item) {
        return transaction((records, source) -> {
            Entry entry = LibraryData.entry(item, kind, source);
            if (records.remove(source, kind, entry.id) > 0) return false;
            entry.at = nextTime(records.lastTime(source, kind));
            records.put(entry);
            return true;
        });
    }

    boolean toggleBookmark(JSONObject item) { return toggle("bookmarks", item); }
    boolean toggleLike(JSONObject item) { return toggle("likes", item); }

    boolean hasBookmark(String id) {
        return transaction((records, source) -> records.find(source, "bookmarks", id, 0) != null);
    }

    boolean hasLike(String id) {
        return transaction((records, source) -> records.find(source, "likes", id, 0) != null);
    }

    JSONObject getProgress(String id, int episode) {
        return transaction((records, source) -> LibraryData.json(records.find(source, "progress", id, episode)));
    }

    JSONObject latestProgress(String id) {
        return transaction((records, source) -> LibraryData.json(records.latest(source, id)));
    }

    JSONArray episodeProgress(String id) {
        return transaction((records, source) -> LibraryData.array(records.episodes(source, id)));
    }

    void recordProgress(JSONObject input) {
        if (input.optInt("episode", 1) < 1 || input.optLong("duration") <= 0 || input.optString("id").trim().isEmpty()) return;
        transaction((records, source) -> {
            // 播放器结束时可能已切源，以打开播放器时捕获的来源为准。
            Entry entry = LibraryData.entry(input, "progress", LibraryData.sourceOf(input, source));
            entry.at = nextTime(records.lastTime(entry.source, entry.kind));
            records.put(entry);
            records.trimProgress(entry.source);
            return null;
        });
    }

    private static String sourceName(JSONObject config) {
        if (config == null) return "";
        String name = config.optString("name", "").trim();
        return name.isEmpty() ? SourceConfig.label(config) : name;
    }

    JSONObject library() {
        return transactionWithConfig((records, source, config) -> {
            String legacy = SourceConfig.legacyIdentity(config, source);
            return new JSONObject()
                .put("source", source)
                .put("sourceName", sourceName(config))
                .put("legacyCount", legacy.equals(source) ? 0 : records.legacyCount(legacy))
                .put("progressCount", records.progressCount(source))
                .put("bookmarks", LibraryData.array(records.marks(source, "bookmarks")))
                .put("likes", LibraryData.array(records.marks(source, "likes")))
                .put("progress", LibraryData.array(records.history(source)));
        });
    }

    JSONObject legacyLibrary(JSONObject args) {
        return transactionWithConfig((records, source, config) ->
                LibraryData.legacy(records, legacySource(args, source, config)).preview());
    }

    JSONObject claimLibrary(JSONObject args) {
        return transactionWithConfig((records, source, config) -> {
            String legacy = legacySource(args, source, config);
            return LibraryData.legacy(records, legacy).claim(records, legacy, source, args.getJSONArray("keys"));
        });
    }

    private static String legacySource(JSONObject args, String source, JSONObject config) {
        String legacy = SourceConfig.legacyIdentity(config, source);
        if (source.equals(legacy) || !source.equals(args.opt("target"))) {
            throw new IllegalStateException("内容源已切换，请重新读取旧记录");
        }
        return legacy;
    }

    int deleteLibraryItems(JSONObject args) {
        String kind = args.optString("kind");
        JSONArray ids = args.optJSONArray("ids");
        if (!("progress".equals(kind) || "bookmarks".equals(kind) || "likes".equals(kind))
                || ids == null || ids.length() == 0) throw new IllegalArgumentException("请选择要删除的作品");
        return transaction((records, source) -> {
            if (!source.equals(args.opt("source"))) throw new IllegalStateException("内容源已切换，请重新加载片单");
            int removed = 0;
            for (int i = 0; i < ids.length(); i++) {
                Object id = ids.opt(i);
                if (!(id instanceof String) || ((String) id).trim().isEmpty()) {
                    throw new IllegalArgumentException("无效视频 ID");
                }
                // 同一作品的所有集一次删除，计数按作品去重。
                if (records.remove(source, kind, (String) id) > 0) removed++;
            }
            return removed;
        });
    }

    private static void checkClearSource(JSONObject args, String source) {
        if (args != null && args.has("target") && !source.equals(args.opt("target"))) {
            throw new IllegalStateException("内容源已切换，请重新确认清空范围");
        }
    }

    private void clear(String kind, JSONObject args) {
        transaction((records, source) -> {
            checkClearSource(args, source);
            records.clear(source, kind);
            return null;
        });
    }

    void clearHistory() { clearHistory(null); }
    void clearBookmarks() { clearBookmarks(null); }
    void clearLikes() { clearLikes(null); }
    void clearHistory(JSONObject args) { clear("progress", args); }
    void clearBookmarks(JSONObject args) { clear("bookmarks", args); }
    void clearLikes(JSONObject args) { clear("likes", args); }

    private static JSONArray words(Records records, String source) {
        JSONArray result = new JSONArray();
        for (Search search : records.searches(source)) result.put(search.word);
        return result;
    }

    JSONArray searchHistory() { return transaction(AppStore::words); }

    JSONArray saveSearch(String word) {
        return transaction((records, source) -> {
            if (word != null && !word.trim().isEmpty()) {
                records.put(LibraryData.search(source, word, nextTime(records.lastSearch(source))));
                records.trimSearch(source);
            }
            return words(records, source);
        });
    }

    JSONArray migrateSearch(JSONArray history) {
        return transactionWithConfig((records, source, config) -> {
            if (!records.migrated(SEARCH)) {
                String legacy = SourceConfig.legacyIdentity(config, source);
                // 旧数组新词在前，排在已写入 Room 的搜索之后。
                for (int i = 0; i < history.length() && i < 20; i++) {
                    Object value = history.opt(i);
                    if (!(value instanceof String) || ((String) value).trim().isEmpty()) continue;
                    Search search = LibraryData.search(legacy, (String) value, 20 - i);
                    if (records.searchTime(legacy, search.normalized) == 0) records.put(search);
                }
                records.trimSearch(legacy);
                records.mark(new MigrationFlag(SEARCH));
            }
            return words(records, source);
        });
    }

    JSONArray clearSearch() { return clearSearch(null); }

    JSONArray clearSearch(JSONObject args) {
        return transaction((records, source) -> {
            checkClearSource(args, source);
            records.clearSearch(source);
            records.mark(new MigrationFlag(SEARCH));
            return new JSONArray();
        });
    }

    JSONObject exportData() {
        return transaction((records, source) -> LibraryData.exportData(records));
    }

    JSONObject importData(JSONObject data) {
        LibraryData backup = LibraryData.parse(data);
        return transaction((records, source) -> backup.merge(records));
    }
}
