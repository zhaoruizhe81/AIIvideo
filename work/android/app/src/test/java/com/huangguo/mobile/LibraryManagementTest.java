package com.huangguo.mobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class LibraryManagementTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private final AppStore store = new AppStore(context);
    private final BridgeQueue queue = new BridgeQueue(Runnable::run, () -> false);
    private final BridgeCommands bridge = new BridgeCommands(null, null, store, null, null);
    private final JSONObject video = new JSONObject();

    private void source(String name) throws Exception {
        SourceConfig.save(context, new JSONObject().put("name", "站点" + name)
                .put("web", new JSONObject().put("spider", name)));
    }

    @Before public void prepare() throws Exception {
        video.put("id", "001");
        FutureTask<Void> setup = new FutureTask<>(() -> {
            LibraryDatabase.get(context).clearAllTables();
            context.getSharedPreferences("dual-data-hongguo", 0).edit().clear().commit();
            source("a");
            JSONObject item = new JSONObject().put("duration", 60000).put("position", 20000);
            store.recordProgress(item.put("id", "001").put("episode", 8));
            store.recordProgress(item.put("episode", 2).put("position", 1000));
            store.recordProgress(item.put("id", "1").put("position", 12000));
            store.toggleBookmark(video);
            store.toggleLike(video);
            return null;
        });
        queue.execute("library", setup);
        setup.get(10, TimeUnit.SECONDS);
    }

    @After public void close() { queue.shutdown(); }

    private Object call(String action, JSONObject args) throws Exception {
        FutureTask<Object> result = new FutureTask<>(() -> bridge.dispatch(action, args));
        queue.execute(action, result);
        return result.get(10, TimeUnit.SECONDS);
    }

    private JSONObject selection(String kind) throws Exception {
        JSONObject snapshot = (JSONObject) call("library", new JSONObject());
        assertEquals("站点a", snapshot.getString("sourceName"));
        return new JSONObject().put("kind", kind).put("source", snapshot.getString("source"))
                .put("ids", new JSONArray().put("001"));
    }

    @Test public void 逐集查询保留短进度且按作品删除全部集() throws Exception {
        JSONArray rows = (JSONArray) call("episode-progress", video);
        assertEquals(2, rows.length());
        assertEquals(2, rows.getJSONObject(0).getInt("episode"));
        assertEquals(1000, rows.getJSONObject(0).getLong("position"));
        assertEquals(8, rows.getJSONObject(1).getInt("episode"));
        assertEquals(1, call("library-delete", selection("progress")));
        assertEquals(0, ((JSONArray) call("episode-progress", video)).length());
        assertNotNull(call("get-latest-progress", new JSONObject().put("id", "1")));
        assertEquals(true, call("bookmark-state", video));
        assertEquals(true, call("like-state", video));
    }

    @Test public void 批量删除按作品计数且收藏喜欢独立() throws Exception {
        call("bookmark", new JSONObject().put("id", "1"));
        JSONObject args = selection("bookmarks");
        args.getJSONArray("ids").put("001").put("1");
        assertEquals(2, call("library-delete", args));
        assertEquals(false, call("bookmark-state", video));
        assertEquals(true, call("like-state", video));
        assertEquals(1, call("library-delete", selection("likes")));
        assertEquals(false, call("like-state", video));
        assertNotNull(call("get-latest-progress", video));
    }

    @Test public void 桥接按确认的源迁入单集并拦截旧清空请求() throws Exception {
        JSONObject old = (JSONObject) call("library", new JSONObject());
        SourceConfig.save(context, new JSONObject().put("web", new JSONObject().put("spider", "a")
                .put("api", "https://a.test/vod").put("spiderArgs", new JSONArray().put("api"))));
        JSONObject snapshot = (JSONObject) call("library", new JSONObject());
        assertEquals(5, snapshot.getInt("legacyCount"));
        JSONObject args = new JSONObject().put("target", snapshot.getString("source")).put("source", "hongguo");
        JSONArray items = ((JSONObject) call("library-legacy", args)).getJSONArray("items");
        JSONArray keys = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.getJSONObject(i);
            if (row.optInt("episode") == 8) keys.put(row.getString("key"));
        }
        assertEquals(1, keys.length());
        assertEquals(1, ((JSONObject) call("library-claim", args.put("keys", keys))).getInt("moved"));
        JSONObject stale = new JSONObject().put("target", old.getString("source"));
        for (String action : new String[]{"clear-history", "clear-likes", "clear-bookmarks", "clear-search"}) {
            java.util.concurrent.ExecutionException failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> call(action, stale));
            assertTrue(failure.getCause() instanceof IllegalStateException);
        }
        assertEquals(8, ((JSONObject) call("get-latest-progress", video)).getInt("episode"));
        assertEquals(1, ((JSONArray) call("episode-progress", video)).length());
        assertEquals(true, call("clear-history", args));
        snapshot = (JSONObject) call("library", new JSONObject());
        assertEquals(0, snapshot.getInt("progressCount"));
        assertEquals(4, snapshot.getInt("legacyCount"));
    }

    @Test public void 无效批次回滚且切源后旧请求失效() throws Exception {
        JSONObject args = selection("likes");
        FutureTask<Void> task = new FutureTask<>(() -> {
            args.getJSONArray("ids").put(1);
            assertThrows(IllegalArgumentException.class, () -> store.deleteLibraryItems(args));
            assertTrue(store.hasLike("001"));
            args.put("ids", new JSONArray().put("001"));
            source("b");
            store.toggleLike(video);
            assertThrows(IllegalStateException.class, () -> store.deleteLibraryItems(args));
            assertTrue(store.hasLike("001"));
            assertEquals(0, store.episodeProgress("001").length());
            source("a");
            assertTrue(store.hasLike("001"));
            return null;
        });
        queue.execute("library", task);
        task.get(10, TimeUnit.SECONDS);
    }
}
