package com.huangguo.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * AIIvideo —— 本地存储层：收藏、观看历史、页面缓存，以及云同步用的快照。
 *
 * ── 数据放哪 ────────────────────────────────────────────────────────
 * 全在 SharedPreferences 的 dual-data-hongguo 文件里。每个键存一份 JSON 字符串，键名是
 * bookmarks / progress / bookmarkDeleted / historyDeleted / cache:&lt;key&gt;。
 * 没上数据库：量级就几十条记录，键值够用，也省得上来就碰 SQLite 迁移。
 *
 * ── 登录前后的键空间 ────────────────────────────────────────────────
 * 未登录时键是裸名（bookmarks、progress）；login 写进 activeUserId 之后，
 * 所有读写都过 scoped()，变成 user:&lt;objectId&gt;:bookmarks。
 * 匿名时期攒下的东西在 activateUser() 里按 addedAt / updatedAt 合并到用户名下，
 * 同一个 id 谁新用谁 —— 「先看后登」的进度和收藏不该凭空消失。
 *
 * ── 删除墓碑 ────────────────────────────────────────────────────────
 * 删收藏、删历史都不真删：id 连同时刻写进 bookmarkDeleted / historyDeleted。
 * 云同步是双向的，没有墓碑的话，本地删掉的条目会被服务端那份原样推回来。
 * 合并时只比墓碑时间和记录自身的 updatedAt，谁晚听谁的。
 *
 * ── 容量 ────────────────────────────────────────────────────────────
 * 首页缓存留 80 条，其它类别留 79 条（算上刚写进来的这条正好 80）；
 * 观看历史按剧集去重后留 50 条，被裁掉的剧集同样进墓碑，否则下次同步又回来。
 *
 * 调用方：MainActivity 的 api 桥（读写缓存和库）、AccountService（Parse 云同步）、
 * UserSource（播放器回写进度）。多个 Activity 实例共享片单锁，内部直接改
 * SharedPreferences，返回的 JSONObject 是新对象，改它不会反向污染存储。
 */
final class AppStore {
    private static final String PROGRESS = "progress";
    private static final String UPDATED_AT = "updatedAt";
    /** 首页缓存的条数上限。其它类别是 79，加上当前这条凑成同一个 80。 */
    private static final int CONTENT_CACHE_LIMIT = 80;
    private static final Object LIBRARY_LOCK = new Object();
    /** 按剧去重后的历史上限。 */
    private static final int HISTORY_LIMIT = 50;

    private final SharedPreferences preferences;
    final String source;

    /**
     * 本地数据目录固定成一个。
     *
     * 原来按 ContentMode 分两个文件（私密态 "huangguo-data"、公开态
     * "dual-data-hongguo"）。2026-10-19 双态拆掉之后只剩一个内容源，
     * 再分文件只会让「换一次源，收藏和历史看起来没了」。这里固定用公开态那份
     * —— 私密态那个文件里的记录对应的是已经不存在的内容 id。
     */
    AppStore(Context context) {
        this(context.getSharedPreferences("dual-data-hongguo", 0));
    }

    AppStore(SharedPreferences preferences) {
        this.source = "hongguo";
        this.preferences = preferences;
    }

    /** 登录后把键名加上 user:&lt;objectId&gt;: 前缀，未登录原样返回。 */
    private String scoped(String key) {
        String userId = this.preferences.getString("activeUserId", "");
        if (userId.isEmpty()) {
            return key;
        }
        return "user:" + userId + ":" + key;
    }

    private JSONObject readObject(String key) {
        try {
            return new JSONObject(this.preferences.getString(key, "{}"));
        } catch (Exception unused) {
            // 落盘的 JSON 读不回来时按空处理 —— 静默的话「数据坏了」就无痕消失，
            // 这里至少留一句给 logcat 对账。
            Log.w("AIIvideo", "[store] 本地数据读不出来，按空处理 key=" + key);
            return new JSONObject();
        }
    }

    String libraryOwner() {
        return preferences.getString("activeUserId", "");
    }

    // 入队和执行之间可能切号。校验与本地写入共用切号锁，网络同步留在锁外。
    <T> T writeForUser(String owner, java.util.concurrent.Callable<T> write) throws Exception {
        synchronized (LIBRARY_LOCK) {
            if (!libraryOwner().equals(owner)) throw new IllegalStateException("账号已切换，请重试");
            return write.call();
        }
    }

    void activateUser(String userId) throws Exception {
        synchronized (LIBRARY_LOCK) {
            String currentUserId = this.preferences.getString("activeUserId", "");
            if (currentUserId.equals(userId)) {
                return;
            }
            SharedPreferences.Editor editor = this.preferences.edit();
            if (currentUserId.isEmpty() && !userId.isEmpty()) {
                // 匿名期 -> 登录：把裸键下的收藏和进度按时间戳并进用户键空间，然后清掉裸键。
                String userPrefix = "user:" + userId + ":";
                editor.putString(userPrefix + "bookmarks", mergeRecords(readObject("bookmarks"), readObject(userPrefix + "bookmarks"), "addedAt").toString());
                editor.putString(userPrefix + PROGRESS, mergeRecords(readObject(PROGRESS), readObject(userPrefix + PROGRESS), UPDATED_AT).toString());
                // 匿名期的墓碑必须一并带走：不带走的话云同步查不到「删过」的记录，
                // 匿名期删掉的收藏/历史会被云端那份原样复活。
                editor.putString(userPrefix + "bookmarkDeleted", mergeTombstones(readObject("bookmarkDeleted"), readObject(userPrefix + "bookmarkDeleted")).toString());
                editor.putString(userPrefix + "historyDeleted", mergeTombstones(readObject("historyDeleted"), readObject(userPrefix + "historyDeleted")).toString());
                editor.remove("bookmarks").remove(PROGRESS).remove("bookmarkDeleted").remove("historyDeleted");
            }
            editor.putString("activeUserId", userId).apply();
        }
    }

    /**
     * 墓碑合并：形状是 { id: 删除时刻 }，值本身就是时间戳（没有记录体、没有额外
     * 的时间戳字段），按 id 取两边较大者 —— 删除只认最新的那一次。
     */
    private static JSONObject mergeTombstones(JSONObject local, JSONObject remote) throws Exception {
        JSONObject merged = new JSONObject(remote.toString());
        Iterator<String> idIterator = local.keys();
        while (idIterator.hasNext()) {
            String id = idIterator.next();
            long localAt = local.optLong(id);
            if (localAt > merged.optLong(id)) {
                merged.put(id, localAt);
            }
        }
        return merged;
    }

    /**
     * 按 timestampKey 做一次「谁新用谁」的合并，返回合并结果的新对象。
     * 只按 local 的 id 走：local 是当前设备的动作来源，为 null 的槽位说明对面没有。
     */
    private static JSONObject mergeRecords(JSONObject local, JSONObject remote, String timestampKey) throws Exception {
        JSONObject merged = new JSONObject(remote.toString());
        Iterator<String> idIterator = local.keys();
        while (idIterator.hasNext()) {
            String id = idIterator.next();
            JSONObject localRecord = local.optJSONObject(id);
            JSONObject remoteRecord = merged.optJSONObject(id);
            if (localRecord != null && (remoteRecord == null || localRecord.optLong(timestampKey) > remoteRecord.optLong(timestampKey))) {
                merged.put(id, localRecord);
            }
        }
        return merged;
    }

    synchronized JSONObject cached(String key) {
        JSONObject cached = null;
        try {
            String raw = this.preferences.getString("cache:" + key, null);
            if (raw != null) {
                cached = new JSONObject(raw);
            }
        } catch (Exception unused) {
            Log.w("AIIvideo", "[store] 页面缓存读不出来，按未命中处理 key=cache:" + key);
            return null;
        }
        return cached;
    }

    synchronized void saveCache(String cacheKey, JSONObject data) throws Exception {
        String prefKey = "cache:" + cacheKey;
        SharedPreferences.Editor editor = this.preferences.edit()
                .putString(prefKey, new JSONObject().put("at", System.currentTimeMillis()).put("data", data).toString());
        // 顺手给所有 cache 键记一次写入时间，超量时从最旧的开始淘汰。
        final HashMap ages = new HashMap();
        for (Map.Entry<String, ?> entry : this.preferences.getAll().entrySet()) {
            String existingKey = entry.getKey();
            if (existingKey.startsWith("cache:") && !"cache:home".equals(existingKey) && !existingKey.equals(prefKey)) {
                try {
                    ages.put(existingKey, Long.valueOf(new JSONObject(String.valueOf(entry.getValue())).optLong("at")));
                } catch (Exception unused) {
                    // 这条缓存本身已经坏了，直接清掉，不参与淘汰排序。
                    editor.remove(existingKey);
                }
            }
        }
        int limit = "home".equals(cacheKey) ? CONTENT_CACHE_LIMIT : 79;
        if (ages.size() > limit) {
            ArrayList oldestFirst = new ArrayList(ages.keySet());
            oldestFirst.sort(Comparator.comparingLong(new ToLongFunction() {
                @Override
                public final long applyAsLong(Object prefName) {
                    return ((Long) ages.get((String) prefName)).longValue();
                }
            }));
            int excess = ages.size() - limit;
            for (int n = 0; n < excess; n++) {
                editor.remove((String) oldestFirst.get(n));
            }
        }
        editor.apply();
    }

    synchronized void clearCache() {
        SharedPreferences.Editor editor = this.preferences.edit();
        for (String key : this.preferences.getAll().keySet()) {
            if (key.startsWith("cache:")) {
                editor.remove(key);
            }
        }
        editor.apply();
    }

    private JSONObject object(String name) {
        synchronized (LIBRARY_LOCK) {
            return readObject(scoped(name));
        }
    }

    boolean toggleBookmark(JSONObject item) throws Exception {
        synchronized (LIBRARY_LOCK) {
            String id = item.optString(Text.ATTR_ID);
            if (!id.matches("\\d+")) {
                throw new IllegalArgumentException("无效剧集");
            }
            JSONObject bookmarks = object("bookmarks");
            JSONObject deleted = object("bookmarkDeleted");
            if (bookmarks.has(id)) {
                long itemTime = bookmarks.getJSONObject(id).optLong("addedAt");
                bookmarks.remove(id);
                deleted.put(id, Math.max(deleted.optLong(id), Math.max(System.currentTimeMillis(), itemTime)));
                this.preferences.edit().putString(scoped("bookmarks"), bookmarks.toString()).putString(scoped("bookmarkDeleted"), deleted.toString()).apply();
                return false;
            }
            JSONObject record = new JSONObject();
            record.put(Text.ATTR_ID, id);
            record.put(Json.TITLE, item.optString(Json.TITLE));
            record.put("cover", item.optString("cover"));
            record.put("addedAt", nextTime(deleted.optLong(id)));
            bookmarks.put(id, record);
            deleted.remove(id);
            this.preferences.edit().putString(scoped("bookmarks"), bookmarks.toString()).putString(scoped("bookmarkDeleted"), deleted.toString()).apply();
            return true;
        }
    }

    boolean hasBookmark(String id) {
        return object("bookmarks").has(id);
    }

    JSONObject getProgress(String id, int episode) {
        return object(PROGRESS).optJSONObject(id + ":" + episode);
    }

    /** 取某部剧最新的一条进度：同一部剧每集各一条记录，按 updatedAt 比。 */
    JSONObject latestProgress(String seriesId) {
        JSONObject latest = null;
        JSONObject progress = object(PROGRESS);
        Iterator<String> keys = progress.keys();
        while (keys.hasNext()) {
            JSONObject entry = progress.optJSONObject(keys.next());
            if (entry != null && seriesId.equals(entry.optString(Text.ATTR_ID)) && (latest == null || entry.optLong(UPDATED_AT) > latest.optLong(UPDATED_AT))) {
                latest = entry;
            }
        }
        return latest;
    }

    void recordProgress(JSONObject input) throws Exception {
        synchronized (LIBRARY_LOCK) {
            String id = input.optString(Text.ATTR_ID);
            int episode = input.optInt("episode", 1);
            long position = input.optLong("position");
            long duration = input.optLong("duration");
            if (id.matches("\\d+") && episode >= 1 && duration > 0) {
                JSONObject progress = object(PROGRESS);
                JSONObject entry = new JSONObject();
                entry.put(Text.ATTR_ID, id);
                entry.put("episode", episode);
                entry.put("episodeCount", input.optInt("episodeCount"));
                entry.put(Json.TITLE, input.optString(Json.TITLE));
                entry.put("cover", input.optString("cover"));
                entry.put("source", input.optString("source"));
                // 进度超出片长（换集、切源、时长取错）会把播放器卡在结尾，这里夹一下。
                entry.put("position", Math.max(0L, Math.min(position, duration)));
                entry.put("duration", duration);
                entry.put("completed", input.optBoolean("completed"));
                JSONObject deleted = object("historyDeleted");
                entry.put(UPDATED_AT, nextTime(deleted.optLong(id)));
                progress.put(id + ":" + episode, entry);
                // 重新看了就撤销墓碑，否则这条记录下次同步会被当成「已删」。
                deleted.remove(id);
                deleted = trimProgress(progress, deleted);
                this.preferences.edit().putString(scoped(PROGRESS), progress.toString()).putString(scoped("historyDeleted"), deleted.toString()).apply();
            }
        }
    }

    private static long nextTime(long previous) {
        return previous == Long.MAX_VALUE ? previous : Math.max(System.currentTimeMillis(), previous + 1);
    }

    /** 按每部剧最新一集排序，裁掉整部剧并保留足以压过旧进度的墓碑。 */
    private static JSONObject trimProgress(JSONObject progress, JSONObject deleted) throws Exception {
        Map<String, Long> latest = new HashMap<>();
        Iterator<String> keys = progress.keys();
        while (keys.hasNext()) {
            JSONObject entry = progress.optJSONObject(keys.next());
            if (entry != null) latest.merge(entry.optString(Text.ATTR_ID), entry.optLong(UPDATED_AT), Math::max);
        }
        if (latest.size() <= HISTORY_LIMIT) return deleted;
        ArrayList<String> ids = new ArrayList<>(latest.keySet());
        ids.sort(Comparator.<String>comparingLong(latest::get).reversed().thenComparing(id -> id));
        Set<String> trimmed = new HashSet<>(ids.subList(HISTORY_LIMIT, ids.size()));
        JSONObject result = mergeTrimmedIntoDeleted(deleted, trimmed, System.currentTimeMillis());
        for (String id : trimmed) result.put(id, Math.max(result.optLong(id), nextTime(latest.get(id))));
        keys = progress.keys();
        while (keys.hasNext()) {
            JSONObject entry = progress.optJSONObject(keys.next());
            if (entry != null && trimmed.contains(entry.optString(Text.ATTR_ID))) keys.remove();
        }
        return result;
    }

    /** 「我的」页要的库：收藏按 addedAt 倒序，历史按 updatedAt 倒序，各取一份。 */
    JSONObject library() throws Exception {
        JSONObject snapshot = cloudSnapshot();
        return new JSONObject().put("bookmarks", newestFirst(snapshot.getJSONObject("bookmarks"), "addedAt"))
                .put(PROGRESS, newestFirst(snapshot.getJSONObject("history"), UPDATED_AT));
    }

    JSONObject cloudSnapshot() throws Exception {
        synchronized (LIBRARY_LOCK) {
            JSONObject progress = object(PROGRESS);
            int before = progress.length();
            JSONObject deleted = trimProgress(progress, object("historyDeleted"));
            if (before != progress.length()) {
                this.preferences.edit().putString(scoped(PROGRESS), progress.toString()).putString(scoped("historyDeleted"), deleted.toString()).apply();
            }
            return snapshot(object("bookmarks"), progress, object("bookmarkDeleted"), deleted);
        }
    }

    private static JSONObject snapshot(JSONObject bookmarks, JSONObject progress,
                                       JSONObject bookmarkDeleted, JSONObject historyDeleted) throws Exception {
        return new JSONObject().put("bookmarks", bookmarks).put("history", visibleHistory(progress))
                .put("bookmarkDeleted", bookmarkDeleted).put("historyDeleted", historyDeleted);
    }

    private static JSONArray newestFirst(JSONObject records, String timeKey) {
        ArrayList<JSONObject> list = new ArrayList<>();
        Iterator<String> keys = records.keys();
        while (keys.hasNext()) {
            JSONObject entry = records.optJSONObject(keys.next());
            if (entry != null) list.add(entry);
        }
        list.sort(Comparator.comparingLong((JSONObject entry) -> entry.optLong(timeKey)).reversed());
        return new JSONArray(list);
    }

    /** 界面和云端只展示每部剧已看完或超过 5 秒的最新一集，本地保留逐集进度。 */
    private static JSONObject visibleHistory(JSONObject progress) throws Exception {
        JSONObject history = new JSONObject();
        Iterator<String> keys = progress.keys();
        while (keys.hasNext()) {
            JSONObject entry = progress.optJSONObject(keys.next());
            if (entry == null || (!entry.optBoolean("completed") && entry.optLong("position") <= 5000)) continue;
            String id = entry.optString(Text.ATTR_ID);
            JSONObject previous = history.optJSONObject(id);
            if (previous == null || entry.optLong(UPDATED_AT) > previous.optLong(UPDATED_AT)) history.put(id, entry);
        }
        return history;
    }

    private static JSONObject group(JSONObject snapshot, String key) {
        JSONObject value = snapshot.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    /** 同一部剧可能有多集本地进度。全部判完再移除已被新记录取代的墓碑。 */
    private static void applyDeletions(JSONObject records, JSONObject deleted, String timeKey) {
        Set<String> restored = new HashSet<>();
        Iterator<String> keys = records.keys();
        while (keys.hasNext()) {
            JSONObject entry = records.optJSONObject(keys.next());
            if (entry == null) continue;
            String id = entry.optString(Text.ATTR_ID);
            long at = deleted.optLong(id);
            if (at <= 0) continue;
            if (at >= entry.optLong(timeKey)) keys.remove();
            else restored.add(id);
        }
        for (String id : restored) deleted.remove(id);
    }

    /** 查询完成后才读取本地片单。账号检查、合并、落盘和生成上传内容共用一次锁。 */
    JSONObject applyCloudSnapshot(String userId, JSONObject remote) throws Exception {
        synchronized (LIBRARY_LOCK) {
            if (userId == null || userId.isEmpty() || !userId.equals(preferences.getString("activeUserId", ""))) {
                throw new IllegalStateException("账号已切换，请重新同步");
            }
            JSONObject bookmarks = mergeRecords(object("bookmarks"), group(remote, "bookmarks"), "addedAt");
            JSONObject bookmarkDeleted = mergeTombstones(object("bookmarkDeleted"), group(remote, "bookmarkDeleted"));
            applyDeletions(bookmarks, bookmarkDeleted, "addedAt");

            JSONObject history = group(remote, "history");
            JSONObject localProgress = object(PROGRESS);
            JSONObject localHistory = visibleHistory(localProgress);
            JSONObject episodes = new JSONObject();
            Iterator<String> ids = history.keys();
            while (ids.hasNext()) {
                String id = ids.next();
                JSONObject entry = history.optJSONObject(id);
                JSONObject local = localHistory.optJSONObject(id);
                if (entry != null && (local == null || entry.optLong(UPDATED_AT) >= local.optLong(UPDATED_AT))) {
                    episodes.put(id + ":" + entry.optInt("episode", 1), entry);
                }
            }
            JSONObject progress = mergeRecords(localProgress, episodes, UPDATED_AT);
            JSONObject historyDeleted = mergeTombstones(object("historyDeleted"), group(remote, "historyDeleted"));
            applyDeletions(progress, historyDeleted, UPDATED_AT);
            historyDeleted = trimProgress(progress, historyDeleted);
            preferences.edit().putString(scoped("bookmarks"), bookmarks.toString())
                    .putString(scoped(PROGRESS), progress.toString())
                    .putString(scoped("bookmarkDeleted"), bookmarkDeleted.toString())
                    .putString(scoped("historyDeleted"), historyDeleted.toString()).apply();
            return snapshot(bookmarks, progress, bookmarkDeleted, historyDeleted);
        }
    }

    /**
     * 把裁剪裁掉的历史剧集 id 并入墓碑集合（返回新对象，不改入参）。
     *
     * <p>云端快照应用后本地 progress 会再 trim 一次到 50 部；这些被裁掉的 id 必须
     * 记进 historyDeleted，否则云端仍有它们、下次同步又合并回来（云同步复活）。
     * 与 {@link #library()} 的墓碑口径一致：每个 id 记当时的删除时刻。
     * 包可见 + 纯 JSON 逻辑，单测直接盯。
     */
    static JSONObject mergeTrimmedIntoDeleted(JSONObject deleted, Set<String> trimmedIds, long now) throws Exception {
        JSONObject merged = deleted == null ? new JSONObject() : new JSONObject(deleted.toString());
        if (trimmedIds != null) {
            Iterator<String> trimmed = trimmedIds.iterator();
            while (trimmed.hasNext()) {
                String id = trimmed.next();
                merged.put(id, Math.max(now, merged.optLong(id)));
            }
        }
        return merged;
    }

    void clearHistory() throws Exception {
        clearRecords(PROGRESS, "historyDeleted", UPDATED_AT);
    }

    void clearBookmarks() throws Exception {
        clearRecords("bookmarks", "bookmarkDeleted", "addedAt");
    }

    private void clearRecords(String name, String deletedKey, String timeKey) throws Exception {
        synchronized (LIBRARY_LOCK) {
            JSONObject records = object(name);
            JSONObject deleted = object(deletedKey);
            long now = System.currentTimeMillis();
            Iterator<String> keys = records.keys();
            while (keys.hasNext()) {
                JSONObject entry = records.optJSONObject(keys.next());
                if (entry == null) continue;
                String id = entry.optString(Text.ATTR_ID);
                deleted.put(id, Math.max(deleted.optLong(id), Math.max(now, entry.optLong(timeKey))));
            }
            preferences.edit().remove(scoped(name)).putString(scoped(deletedKey), deleted.toString()).apply();
        }
    }
}
