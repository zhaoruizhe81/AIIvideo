package com.huangguo.mobile;

import android.content.SharedPreferences;
import android.util.Log;

import com.huangguo.mobile.LibraryDatabase.Entry;
import com.huangguo.mobile.LibraryDatabase.MigrationFlag;
import com.huangguo.mobile.LibraryDatabase.Records;
import com.huangguo.mobile.LibraryDatabase.Search;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 备份只包含所有来源的可用记录。历史由逐集进度派生，缓存、偏好、账号和迁移标记不出库。 */
final class LibraryData {
    private static final int VERSION = 1;
    private static final String[] KINDS = {"bookmarks", "likes", "progress"};
    private final List<Entry> entries = new ArrayList<>();
    private final List<Search> searches = new ArrayList<>();

    static String sourceOf(JSONObject item, String fallback) {
        String source = item.optString("source", "");
        return source.startsWith("hgsrc:") && source.length() > 6 ? source : fallback;
    }

    static Entry entry(JSONObject item, String kind, String source) {
        Entry entry = new Entry();
        entry.source = source;
        entry.kind = kind;
        Object id = item.opt("id");
        if (!(id instanceof String || id instanceof Number) || id.toString().trim().isEmpty()) {
            throw new IllegalArgumentException("无效视频 ID");
        }
        entry.id = id.toString();
        entry.title = item.optString("title", "");
        entry.cover = item.optString("cover", "");
        if (kind.equals("progress")) {
            entry.episode = item.optInt("episode", 1);
            entry.episodeCount = Math.max(0, item.optInt("episodeCount"));
            entry.duration = item.optLong("duration");
            if (entry.episode < 1 || entry.duration <= 0) throw new IllegalArgumentException("无效播放进度");
            entry.position = Math.max(0, Math.min(item.optLong("position"), entry.duration));
            entry.completed = item.optBoolean("completed");
        }
        entry.at = item.optLong(timeKey(kind));
        return entry;
    }

    private static String timeKey(String kind) {
        return "progress".equals(kind) ? "updatedAt" : "addedAt";
    }

    static Search search(String source, String word, long at) {
        Search search = new Search();
        search.source = source;
        search.word = word.trim();
        search.normalized = search.word.toLowerCase(Locale.ROOT);
        search.at = at;
        return search;
    }

    static JSONObject json(Entry entry) throws Exception {
        if (entry == null) return null;
        JSONObject result = new JSONObject().put("source", entry.source).put("id", entry.id)
                .put("title", entry.title).put("cover", entry.cover).put(timeKey(entry.kind), entry.at);
        if (entry.kind.equals("progress")) {
            result.put("episode", entry.episode).put("episodeCount", entry.episodeCount)
                    .put("position", entry.position).put("duration", entry.duration).put("completed", entry.completed);
        }
        return result;
    }

    static JSONArray array(List<Entry> entries) throws Exception {
        JSONArray result = new JSONArray();
        for (Entry entry : entries) result.put(json(entry));
        return result;
    }

    static JSONObject exportData(Records records) throws Exception {
        JSONObject result = new JSONObject().put("version", VERSION);
        for (String kind : KINDS) result.put(kind, new JSONArray());
        for (Entry entry : records.allEntries()) result.getJSONArray(entry.kind).put(json(entry));
        JSONArray history = new JSONArray();
        for (Search search : records.allSearches()) {
            history.put(new JSONObject().put("source", search.source).put("word", search.word).put("updatedAt", search.at));
        }
        return result.put("searchHistory", history);
    }

    private static void require(boolean valid, String field) {
        if (!valid) throw new IllegalArgumentException("备份数据无效：" + field);
    }

    private static long number(JSONObject row, String field, long min, long max) {
        Object raw = row.opt(field);
        require(raw instanceof Integer || raw instanceof Long, field);
        long value = ((Number) raw).longValue();
        require(value >= min && value <= max, field);
        return value;
    }

    private static String text(JSONObject row, String field) {
        Object raw = row.opt(field);
        require(raw instanceof String && !((String) raw).trim().isEmpty(), field);
        return (String) raw;
    }

    private static String source(JSONObject row) {
        String source = text(row, "source");
        require(source.equals("hongguo") || source.equals(sourceOf(row, "")), "source");
        return source;
    }

    // 在打开写事务前验证整份备份。毫秒值限制在 JavaScript 能无损表示的范围内。
    static LibraryData parse(JSONObject data) {
        require(data != null, "version");
        number(data, "version", VERSION, VERSION);
        LibraryData backup = new LibraryData();
        for (String kind : KINDS) {
            JSONArray rows = data.optJSONArray(kind);
            require(rows != null, kind);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                require(row != null, kind);
                text(row, "id");
                require(row.opt("title") instanceof String && row.opt("cover") instanceof String, kind);
                number(row, timeKey(kind), 0, 9007199254740991L);
                if (kind.equals("progress")) {
                    number(row, "episode", 1, Integer.MAX_VALUE);
                    number(row, "episodeCount", 0, Integer.MAX_VALUE);
                    long duration = number(row, "duration", 1, 9007199254740991L);
                    number(row, "position", 0, duration);
                    require(row.opt("completed") instanceof Boolean, "completed");
                }
                backup.entries.add(entry(row, kind, source(row)));
            }
        }
        JSONArray history = data.optJSONArray("searchHistory");
        require(history != null, "searchHistory");
        for (int i = 0; i < history.length(); i++) {
            JSONObject row = history.optJSONObject(i);
            require(row != null, "searchHistory");
            backup.searches.add(search(source(row), text(row, "word"), number(row, "updatedAt", 1, 9007199254740991L)));
        }
        return backup;
    }

    /** 同一主键只接受较新记录，相同时间保留本地值。调用方负责整个事务。 */
    JSONObject merge(Records records) throws Exception {
        Set<String> progressSources = new HashSet<>();
        Set<String> searchSources = new HashSet<>();
        Map<String, Entry> written = new HashMap<>();
        Map<String, Search> words = new HashMap<>();
        Set<String> addedKeys = new HashSet<>();
        for (Entry entry : entries) {
            Entry old = records.find(entry.source, entry.kind, entry.id, entry.episode);
            if (old != null && old.at >= entry.at) continue;
            if (entry.source.startsWith("hgsrc:spider|") && records.migrated(claimKey(entry))) continue;
            records.put(entry);
            if (entry.kind.equals("progress")) progressSources.add(entry.source);
            String key = new JSONArray().put(entry.source).put(entry.kind).put(entry.id).put(entry.episode).toString();
            written.put(key, entry);
            if (old == null) addedKeys.add(key);
        }
        for (Search search : searches) {
            long previous = records.searchTime(search.source, search.normalized);
            if (previous >= search.at) continue;
            if (search.source.startsWith("hgsrc:spider|") && records.migrated(claimKey(search))) continue;
            records.put(search);
            searchSources.add(search.source);
            String key = new JSONArray().put(search.source).put(search.normalized).toString();
            words.put(key, search);
            if (previous == 0) addedKeys.add(key);
        }
        for (String source : progressSources) records.trimProgress(source);
        for (String source : searchSources) records.trimSearch(source);
        // 裁剪可能淘汰刚写入的整部作品。同一主键多次出现也只计最后留下的一条。
        int added = 0, updated = 0;
        for (Map.Entry<String, Entry> row : written.entrySet()) {
            Entry entry = row.getValue();
            if (entry.kind.equals("progress") && records.find(entry.source, entry.kind, entry.id, entry.episode) == null) continue;
            if (addedKeys.contains(row.getKey())) added++; else updated++;
        }
        for (Map.Entry<String, Search> row : words.entrySet()) {
            Search search = row.getValue();
            if (records.searchTime(search.source, search.normalized) == 0) continue;
            if (addedKeys.contains(row.getKey())) added++; else updated++;
        }
        return new JSONObject().put("version", VERSION).put("imported", added + updated)
                .put("added", added).put("updated", updated)
                .put("skipped", entries.size() + searches.size() - added - updated);
    }

    static LibraryData legacy(Records records, String source) {
        LibraryData data = new LibraryData();
        data.entries.addAll(records.entries(source));
        data.searches.addAll(records.searches(source));
        return data;
    }

    // 只标记用户确认过的具体版本。再导入旧备份时跳过该行，同 ID 的其他版本仍待确认。
    private static String claimKey(Entry row) throws Exception {
        JSONArray fields = new JSONArray().put(row.source).put(row.kind).put(row.id).put(row.episode)
                .put(row.title).put(row.cover).put(row.episodeCount).put(row.position).put(row.duration)
                .put(row.completed).put(row.at);
        return "claim-v1:" + SourcePackage.digest(fields.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String claimKey(Search row) throws Exception {
        JSONArray fields = new JSONArray().put(row.source).put(row.word).put(row.at);
        return "claim-v1:" + SourcePackage.digest(fields.toString().getBytes(StandardCharsets.UTF_8));
    }

    JSONObject preview() throws Exception {
        JSONArray items = new JSONArray();
        for (Entry row : entries) {
            items.put(new JSONObject().put("key", claimKey(row)).put("kind", row.kind).put("title", row.title)
                    .put("id", row.id).put("episode", row.episode).put("at", row.at));
        }
        for (Search row : searches) {
            items.put(new JSONObject().put("key", claimKey(row)).put("kind", "search").put("title", row.word).put("at", row.at));
        }
        return new JSONObject().put("items", items);
    }

    JSONObject claim(Records records, String previous, String target, JSONArray keys) throws Exception {
        Set<String> pending = new HashSet<>();
        for (int i = 0; i < keys.length(); i++) {
            Object key = keys.opt(i);
            if (!(key instanceof String)) throw new IllegalArgumentException("无效的旧记录");
            pending.add((String) key);
        }
        if (pending.isEmpty()) throw new IllegalArgumentException("请选择旧记录");
        LibraryData selected = new LibraryData();
        for (Entry row : entries) {
            if (pending.remove(claimKey(row))) selected.entries.add(row);
        }
        for (Search row : searches) {
            if (pending.remove(claimKey(row))) selected.searches.add(row);
        }
        if (!pending.isEmpty()) throw new IllegalStateException("旧记录已变化，请重新选择");
        for (Entry row : selected.entries) row.source = target;
        for (Search row : selected.searches) row.source = target;
        selected.merge(records);
        // 同刻冲突、已有更新记录或超出容量时保留旧件，绝不只因尝试了写入就移除。
        int moved = 0;
        for (Entry row : selected.entries) {
            Entry saved = records.find(target, row.kind, row.id, row.episode);
            if (saved == null || !claimKey(row).equals(claimKey(saved))) continue;
            row.source = previous;
            records.mark(new MigrationFlag(claimKey(row)));
            records.removeEntry(previous, row.kind, row.id, row.episode);
            moved++;
        }
        for (Search row : selected.searches) {
            Search saved = records.findSearch(target, row.normalized);
            if (saved == null || !claimKey(row).equals(claimKey(saved))) continue;
            row.source = previous;
            records.mark(new MigrationFlag(claimKey(row)));
            records.removeSearch(previous, row.normalized);
            moved++;
        }
        return new JSONObject().put("moved", moved);
    }

    private static JSONObject read(SharedPreferences prefs, String key) {
        try {
            return new JSONObject(prefs.getString(key, "{}"));
        } catch (Exception error) {
            Log.w("AIIvideo", "[store] 旧片单格式错误，保留原件", error);
            return new JSONObject();
        }
    }

    static void migrate(Records records, SharedPreferences prefs, String source) throws Exception {
        String active = prefs.getString("activeUserId", "");
        String[] prefixes = active.isEmpty() ? new String[]{""} : new String[]{"user:" + active + ":", ""};
        LibraryData legacy = new LibraryData();
        for (String kind : KINDS) {
            String deleted = kind.equals("progress") ? "historyDeleted" : kind.equals("likes") ? "likeDeleted" : "bookmarkDeleted";
            List<JSONObject> tombstones = new ArrayList<>();
            for (String prefix : prefixes) tombstones.add(read(prefs, prefix + deleted));
            for (String prefix : prefixes) {
                JSONObject items = read(prefs, prefix + kind);
                Iterator<String> keys = items.keys();
                while (keys.hasNext()) {
                    JSONObject item = items.optJSONObject(keys.next());
                    if (item == null) continue;
                    try {
                        Entry entry = entry(item, kind, sourceOf(item, source));
                        long removed = 0;
                        for (JSONObject marks : tombstones) removed = Math.max(removed, marks.optLong(entry.id));
                        if (removed == 0 || entry.at > removed) legacy.entries.add(entry);
                    } catch (IllegalArgumentException error) {
                        Log.w("AIIvideo", "[store] 跳过损坏的旧记录，保留原件", error);
                    }
                }
            }
        }
        legacy.merge(records);
    }
}
