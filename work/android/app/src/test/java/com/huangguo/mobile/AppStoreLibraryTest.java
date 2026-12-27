package com.huangguo.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class AppStoreLibraryTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Context context;
    private AppStore store;
    private SharedPreferences prefs;

    private interface Scenario { void run() throws Exception; }

    private void background(Scenario scenario) throws Exception {
        worker.submit(() -> {
            scenario.run();
            return null;
        }).get();
    }

    @Before public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("dual-data-hongguo", 0);
        prefs.edit().clear().commit();
        store = new AppStore(context);
        background(() -> {
            LibraryDatabase.get(context).clearAllTables();
            source("a");
        });
    }

    @After public void tearDown() { worker.shutdownNow(); }

    private void source(String name) throws Exception {
        SourceConfig.save(context, new JSONObject().put("web", new JSONObject().put("spider", name)));
    }

    private static JSONObject item(String id) throws Exception {
        return new JSONObject().put("id", id).put("title", "标题").put("cover", "封面");
    }

    private static JSONObject progress(String id, int episode, long position) throws Exception {
        return item(id).put("episode", episode).put("position", position).put("duration", 20000);
    }

    private static JSONObject cms(String site) throws Exception {
        return new JSONObject().put("name", site).put("web", new JSONObject().put("spider", "cms")
                .put("spiderArgs", new JSONArray().put("api")).put("api", "https://" + site + ".test/vod"));
    }

    // 固定旧版键和版本，避免通过新版 identity/export 生成样本而掩盖兼容问题。
    private static JSONObject oldBackup() throws Exception {
        String old = "hgsrc:spider|cms";
        return new JSONObject().put("version", 1)
                .put("bookmarks", new JSONArray().put(item("001").put("source", old).put("addedAt", 10)))
                .put("likes", new JSONArray().put(item("002").put("source", old).put("addedAt", 11)))
                .put("progress", new JSONArray().put(progress("001", 2, 12000).put("source", old)
                        .put("episodeCount", 4).put("completed", false).put("updatedAt", 12)))
                .put("searchHistory", new JSONArray().put(new JSONObject().put("source", old)
                        .put("word", "旧词").put("updatedAt", 13)));
    }

    @Test public void 旧库按勾选归属且重复导入不复活() throws Exception {
        background(() -> {
            LibraryDatabase.Records records = LibraryDatabase.get(context).records();
            JSONObject old = oldBackup();
            for (String kind : new String[]{"bookmarks", "likes", "progress"}) {
                records.put(LibraryData.entry(old.getJSONArray(kind).getJSONObject(0), kind, "hgsrc:spider|cms"));
            }
            records.put(LibraryData.search("hgsrc:spider|cms", "旧词", 13));
            records.mark(new LibraryDatabase.MigrationFlag("preferences-v1"));
            SourceConfig.save(context, cms("a"));
            JSONObject snapshot = store.library();
            assertEquals(4, snapshot.getInt("legacyCount"));
            assertFalse(store.hasBookmark("001"));
            assertNull(store.latestProgress("001"));
            assertEquals(0, store.searchHistory().length());
            store.clearHistory();
            store.clearLikes();
            assertEquals(4, store.importData(old).getInt("skipped"));
            JSONObject request = new JSONObject().put("target", snapshot.getString("source"));
            JSONArray rows = store.legacyLibrary(request).getJSONArray("items");
            JSONArray keys = new JSONArray();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                if (!"likes".equals(row.getString("kind"))) keys.put(row.getString("key"));
            }
            assertEquals(3, keys.length());
            request.put("keys", keys);
            SourceConfig.save(context, cms("b"));
            assertThrows(IllegalStateException.class, () -> store.claimLibrary(request));
            SourceConfig.save(context, cms("a"));
            assertEquals(3, store.claimLibrary(request).getInt("moved"));
            assertThrows(IllegalStateException.class, () -> store.claimLibrary(request));
            AppStore fresh = new AppStore(context);
            assertTrue(fresh.hasBookmark("001"));
            assertEquals(12000, fresh.getProgress("001", 2).getLong("position"));
            assertEquals("旧词", fresh.searchHistory().getString(0));
            assertEquals(4, fresh.importData(old).getInt("skipped"));
            assertEquals(1, fresh.library().getInt("legacyCount"));
            SourceConfig.save(context, cms("b"));
            JSONObject second = new JSONObject().put("target", SourceConfig.identity(cms("b")));
            JSONObject remaining = fresh.legacyLibrary(second).getJSONArray("items").getJSONObject(0);
            assertEquals("likes", remaining.getString("kind"));
            second.put("keys", new JSONArray().put(remaining.getString("key")));
            assertEquals(1, fresh.claimLibrary(second).getInt("moved"));
            assertTrue(fresh.hasLike("002"));
            assertFalse(fresh.hasBookmark("001"));
            JSONObject exported = fresh.exportData();
            AppStore.resetAll(context);
            assertEquals(4, fresh.importData(exported).getInt("added"));
            assertTrue(fresh.hasLike("002"));
            assertEquals(0, fresh.library().getInt("legacyCount"));
            AppStore.resetAll(context);
            assertEquals(4, fresh.importData(old).getInt("added"));
            assertEquals(4, fresh.library().getInt("legacyCount"));
        });
    }

    @Test public void 参数顺序和空值不影响来源身份() throws Exception {
        JSONObject a = cms("a"), b = cms("a");
        String original = SourceConfig.identity(a);
        b.getJSONObject("web").remove("spiderArgs");
        assertEquals(original, SourceConfig.identity(b));
        a.getJSONObject("web").put("spiderArgs", new JSONArray().put("api").put("site"))
                .put("site", new JSONObject().put("lang", "中文").put("code", 1));
        b.getJSONObject("web").put("spiderArgs", new JSONArray().put("site").put("api").put("missing").put("api"))
                .put("site", new JSONObject().put("code", 1).put("lang", "中文"));
        assertEquals(SourceConfig.identity(a), SourceConfig.identity(b));
        assertNotEquals(original, SourceConfig.identity(b));
        b.getJSONObject("web").put("api", "").put("site", JSONObject.NULL);
        assertEquals("hgsrc:spider|cms", SourceConfig.identity(b));
    }

    @Test public void 旧偏好无归属先保留且已知来源直接可见() throws Exception {
        background(() -> {
            SourceConfig.save(context, cms("a"));
            String key = SourceConfig.identity(cms("a"));
            prefs.edit().putString("bookmarks", new JSONObject().put("unknown", item("unknown"))
                    .put("known", item("known").put("source", key)).toString()).commit();
            assertEquals(0, store.migrateSearch(new JSONArray().put("旧词")).length());
            assertTrue(store.hasBookmark("known"));
            assertFalse(store.hasBookmark("unknown"));
            assertEquals(2, store.library().getInt("legacyCount"));
            assertEquals(2, new AppStore(context).library().getInt("legacyCount"));
            JSONObject backup = store.exportData();
            assertEquals(2, backup.getJSONArray("bookmarks").length());
            assertEquals(1, backup.getJSONArray("searchHistory").length());
            assertEquals(3, store.importData(backup).getInt("skipped"));
        });
    }

    @Test public void 旧记录迁移失败全部回滚且冲突原件保留() throws Exception {
        background(() -> {
            SourceConfig.save(context, cms("a"));
            store.importData(oldBackup());
            JSONObject request = new JSONObject().put("target", SourceConfig.identity(cms("a")));
            JSONArray rows = store.legacyLibrary(request).getJSONArray("items");
            JSONArray keys = new JSONArray();
            for (int i = 0; i < rows.length(); i++) keys.put(rows.getJSONObject(i).getString("key"));
            request.put("keys", keys);
            store.recordProgress(progress("001", 2, 9000));
            store.saveSearch("旧词");
            androidx.sqlite.db.SupportSQLiteDatabase db = LibraryDatabase.get(context).getOpenHelper().getWritableDatabase();
            db.execSQL("CREATE TRIGGER fail_claim BEFORE DELETE ON entries WHEN OLD.kind='likes' BEGIN SELECT RAISE(ABORT, 'fail_claim'); END");
            try {
                assertThrows(android.database.sqlite.SQLiteException.class, () -> store.claimLibrary(request));
                assertFalse(store.hasBookmark("001"));
                assertFalse(store.hasLike("002"));
                assertEquals(4, store.library().getInt("legacyCount"));
            } finally {
                db.execSQL("DROP TRIGGER fail_claim");
            }
            assertEquals(2, store.claimLibrary(request).getInt("moved"));
            assertEquals(2, store.library().getInt("legacyCount"));
            assertEquals(9000, store.latestProgress("001").getLong("position"));
            assertEquals(4, store.importData(oldBackup()).getInt("skipped"));
        });
    }

    @Test public void 同脚本不同接口隔离且无参数身份不变() throws Exception {
        background(() -> {
            source("cms");
            assertEquals("hgsrc:spider|cms", store.library().getString("source"));
            JSONObject a = cms("a"), b = cms("b");
            String key = SourceConfig.identity(a);
            assertNotEquals("hgsrc:spider|cms", key);
            assertNotEquals(key, SourceConfig.identity(b));
            assertFalse(key.contains("a.test"));
            assertEquals(key, SourceConfig.identity(cms("a").put("name", "别名").put("__url", "other")));
            SourceConfig.save(context, a);
            store.toggleBookmark(item("001"));
            store.toggleLike(item("001"));
            store.recordProgress(progress("001", 1, 7000));
            store.recordProgress(progress("001", 2, 8000));
            store.saveSearch("甲");
            SourceConfig.save(context, b);
            assertFalse(store.hasBookmark("001"));
            assertFalse(store.hasLike("001"));
            assertNull(store.latestProgress("001"));
            assertEquals(0, store.searchHistory().length());
            store.toggleBookmark(item("001"));
            store.toggleLike(item("001"));
            store.recordProgress(progress("001", 1, 9000));
            store.saveSearch("乙");
            store.recordProgress(progress("001", 2, 10000).put("source", key));
            assertNull(store.getProgress("001", 2));
            assertThrows(IllegalStateException.class, () -> store.deleteLibraryItems(new JSONObject()
                    .put("source", key).put("kind", "likes").put("ids", new JSONArray().put("001"))));
            JSONObject stale = new JSONObject().put("target", key);
            assertThrows(IllegalStateException.class, () -> store.clearHistory(stale));
            assertThrows(IllegalStateException.class, () -> store.clearBookmarks(stale));
            assertThrows(IllegalStateException.class, () -> store.clearLikes(stale));
            assertThrows(IllegalStateException.class, () -> store.clearSearch(stale));
            assertTrue(store.hasBookmark("001"));
            assertTrue(store.hasLike("001"));
            assertEquals(9000, store.getProgress("001", 1).getLong("position"));
            assertEquals("乙", store.searchHistory().getString(0));
            store.clearHistory();
            store.clearBookmarks();
            store.clearLikes();
            store.clearSearch();
            SourceConfig.save(context, a);
            AppStore fresh = new AppStore(context);
            assertTrue(fresh.hasBookmark("001"));
            assertTrue(fresh.hasLike("001"));
            assertEquals(7000, fresh.getProgress("001", 1).getLong("position"));
            assertEquals(10000, fresh.getProgress("001", 2).getLong("position"));
            assertEquals("甲", fresh.searchHistory().getString(0));
        });
    }

    @Test public void 纯短进度可统计清空且不再导出() throws Exception {
        background(() -> {
            store.recordProgress(progress("短", 1, 4000));
            store.recordProgress(progress("短", 2, 5000));
            assertEquals(0, store.library().getJSONArray("progress").length());
            assertEquals(1, store.library().getInt("progressCount"));
            assertEquals(2, store.exportData().getJSONArray("progress").length());
            store.clearHistory();
            assertEquals(0, store.library().getInt("progressCount"));
            assertEquals(0, store.episodeProgress("短").length());
            assertEquals(0, store.exportData().getJSONArray("progress").length());
        });
    }

    @Test public void 满容量仅统计裁剪后保留的恢复记录() throws Exception {
        background(() -> {
            source("cms");
            for (int i = 0; i < 50; i++) store.recordProgress(progress("v" + i, 1, 6000));
            for (int i = 0; i < 20; i++) store.saveSearch("词" + i);
            JSONObject backup = oldBackup();
            backup.put("bookmarks", new JSONArray()).put("likes", new JSONArray());
            JSONObject result = store.importData(backup);
            assertEquals(0, result.getInt("added"));
            assertEquals(0, result.getInt("imported"));
            assertEquals(2, result.getInt("skipped"));
            assertNull(store.latestProgress("001"));
            assertFalse(store.searchHistory().toString().contains("旧词"));
            JSONArray rows = backup.getJSONArray("progress");
            rows.put(new JSONObject(rows.getJSONObject(0).toString()).put("updatedAt", System.currentTimeMillis() + 5000));
            result = store.importData(backup);
            assertEquals(1, result.getInt("added"));
            assertEquals(0, result.getInt("updated"));
            assertEquals(2, result.getInt("skipped"));
            assertEquals(3, store.importData(backup).getInt("skipped"));
        });
    }

    @Test public void 缓存独立且主线程禁止访问片单() throws Exception {
        store.saveCache("home", item("cache"));
        assertEquals("cache", store.cached("home").getJSONObject("data").getString("id"));
        assertThrows(IllegalStateException.class, store::library);
        store.clearCache();
        assertNull(store.cached("home"));
    }

    @Test public void 无源浏览不提前迁移旧记录() throws Exception {
        background(() -> {
            SourceConfig.clear(context);
            prefs.edit().putString("bookmarks", new JSONObject().put("old", item("old")).toString()).commit();
            assertEquals(0, store.library().getJSONArray("bookmarks").length());
            source("first");
            assertTrue(store.hasBookmark("old"));
            source("next");
            assertFalse(store.hasBookmark("old"));
        });
    }

    @Test public void 迁移只合并匿名和当前用户且同刻删除优先() throws Exception {
        background(() -> {
            String other = new JSONObject().put("other", item("other")).toString();
            prefs.edit().putString("activeUserId", "A")
                    .putString("bookmarks", new JSONObject().put("old", item("old").put("addedAt", 8))
                            .put("anon", item("anon").put("addedAt", 10)).toString())
                    .putString("user:A:bookmarkDeleted", "{\"old\":8}")
                    .putString("user:A:bookmarks", new JSONObject().put("active", item("active").put("addedAt", 9)).toString())
                    .putString("user:B:bookmarks", other)
                    .putString("historyDeleted", "{\"s\":12}")
                    .putString("user:A:progress", new JSONObject().put("s:1", progress("s", 1, 9999).put("updatedAt", 11))
                            .put("s:2", progress("s", 2, 8000).put("updatedAt", 13))
                            .put("b:1", progress("b", 1, 6000).put("source", "hgsrc:spider|b").put("updatedAt", 9)).toString())
                    .commit();
            assertEquals(2, store.library().getJSONArray("bookmarks").length());
            assertTrue(store.hasBookmark("anon"));
            assertTrue(store.hasBookmark("active"));
            assertFalse(store.hasBookmark("old"));
            assertFalse(store.hasBookmark("other"));
            assertEquals(other, prefs.getString("user:B:bookmarks", ""));
            assertNull(store.getProgress("s", 1));
            assertEquals(8000, store.getProgress("s", 2).getLong("position"));
            assertNull(store.latestProgress("b"));
            store.clearBookmarks();
            assertFalse(new AppStore(context).hasBookmark("anon"));
            source("b");
            assertEquals(6000, store.latestProgress("b").getLong("position"));
        });
    }

    @Test public void 换源隔离字符串编号并按集显示有效历史() throws Exception {
        background(() -> {
            String id = "00:剧-23";
            assertTrue(store.toggleBookmark(item(id)));
            assertTrue(store.toggleLike(item(id)));
            store.recordProgress(progress(id, 1, 25000));
            store.recordProgress(progress(id, 2, 5000));
            assertEquals(20000, store.getProgress(id, 1).getLong("position"));
            assertEquals(2, store.latestProgress(id).getInt("episode"));
            assertEquals(1, store.library().getJSONArray("progress").getJSONObject(0).getInt("episode"));
            source("b");
            assertFalse(store.hasBookmark(id));
            assertFalse(store.hasLike(id));
            assertNull(store.latestProgress(id));
            store.recordProgress(progress(id, 1, 0).put("completed", true));
            assertEquals(1, store.library().getJSONArray("progress").length());
            store.recordProgress(progress(id, 2, 6600).put("source", "hgsrc:spider|a"));
            store.clearHistory();
            store.clearLikes();
            source("a");
            assertEquals(6600, store.getProgress(id, 2).getLong("position"));
            assertEquals(id, store.library().getJSONArray("likes").getJSONObject(0).getString("id"));
            assertFalse(store.toggleLike(item(id)));
            assertTrue(store.hasBookmark(id));
            for (int i = 0; i < 50; i++) store.recordProgress(progress("v" + i, 1, 8000));
            assertEquals(50, store.library().getJSONArray("progress").length());
            assertNull(store.latestProgress(id));
        });
    }

    @Test public void 搜索迁移去重限量且重置不复活() throws Exception {
        background(() -> {
            JSONArray old = new JSONArray().put("  abc ").put("ABC").put("剧");
            assertEquals("[\"abc\",\"剧\"]", store.migrateSearch(old).toString());
            store.saveSearch("AbC");
            assertEquals("[\"AbC\",\"剧\"]", store.searchHistory().toString());
            store.clearSearch();
            assertEquals(0, store.migrateSearch(old).length());
            for (int i = 0; i < 22; i++) store.saveSearch("词" + i);
            assertEquals(20, store.searchHistory().length());
            assertEquals("词21", store.searchHistory().getString(0));
            store.toggleLike(item("a"));
            source("b");
            assertEquals(0, store.searchHistory().length());
            store.toggleBookmark(item("b"));
            prefs.edit().putString("user:B:bookmarks", "{}").commit();
            AppStore.resetAll(context);
            assertTrue(prefs.getAll().isEmpty());
            prefs.edit().putString("bookmarks", new JSONObject().put("ghost", item("ghost")).toString()).commit();
            AppStore fresh = new AppStore(context);
            assertEquals(0, fresh.migrateSearch(old).length());
            assertEquals(0, fresh.exportData().getJSONArray("bookmarks").length());
            assertEquals(0, fresh.exportData().getJSONArray("likes").length());
            assertEquals(0, fresh.exportData().getJSONArray("searchHistory").length());
        });
    }

    @Test public void 备份跨源逐集合并保留较新值并整批校验() throws Exception {
        background(() -> {
            store.toggleBookmark(item("a"));
            store.recordProgress(progress("x", 1, 100));
            store.recordProgress(progress("x", 2, 5500));
            source("b");
            store.toggleLike(item("a"));
            store.saveSearch("关键词");
            JSONObject backup = new JSONObject(store.exportData().toString());
            AppStore.resetAll(context);
            JSONObject invalid = new JSONObject(backup.toString());
            invalid.getJSONArray("searchHistory").getJSONObject(0).put("updatedAt", "1");
            assertThrows(IllegalArgumentException.class, () -> store.importData(invalid));
            assertEquals(0, store.exportData().getJSONArray("bookmarks").length());
            assertThrows(IllegalArgumentException.class, () -> store.importData(new JSONObject(backup.toString()).put("version", 2)));
            JSONObject result = store.importData(backup);
            assertEquals(5, result.getInt("imported"));
            assertEquals(5, result.getInt("added"));
            assertEquals(0, result.getInt("updated"));
            assertEquals(0, result.getInt("skipped"));
            assertTrue(store.hasLike("a"));
            assertEquals("关键词", store.searchHistory().getString(0));
            source("a");
            assertTrue(store.hasBookmark("a"));
            assertEquals(100, store.getProgress("x", 1).getLong("position"));
            store.recordProgress(progress("x", 2, 9000));
            assertEquals(5, store.importData(backup).getInt("skipped"));
            JSONObject search = backup.getJSONArray("searchHistory").getJSONObject(0);
            search.put("updatedAt", search.getLong("updatedAt") + 1);
            JSONObject newer = store.importData(backup);
            assertEquals(1, newer.getInt("updated"));
            assertEquals(4, newer.getInt("skipped"));
            assertEquals(9000, store.getProgress("x", 2).getLong("position"));
        });
    }

    @Test public void 事务中途写入失败后整批回滚并可重试() throws Exception {
        background(() -> {
            store.toggleBookmark(item("a"));
            store.saveSearch("最后写入");
            JSONObject backup = store.exportData();
            AppStore.resetAll(context);
            androidx.sqlite.db.SupportSQLiteDatabase db = LibraryDatabase.get(context).getOpenHelper().getWritableDatabase();
            db.execSQL("CREATE TRIGGER fail_search BEFORE INSERT ON searches BEGIN SELECT RAISE(ABORT, 'fail_search'); END");
            try {
                assertThrows(android.database.sqlite.SQLiteException.class, () -> store.importData(backup));
                assertFalse(store.hasBookmark("a"));
            } finally {
                db.execSQL("DROP TRIGGER fail_search");
            }
            assertEquals(2, store.importData(backup).getInt("imported"));
        });
    }
}
