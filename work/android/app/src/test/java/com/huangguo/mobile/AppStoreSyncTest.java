package com.huangguo.mobile;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class AppStoreSyncTest {
    // 只实现片单用到的操作，apply 前的修改对读取不可见。
    private static SharedPreferences preferences() {
        Map<String, String> data = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(AppStoreSyncTest.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (prefs, method, args) -> {
                    if (method.getName().equals("getString")) {
                        return data.getOrDefault((String) args[0], (String) args[1]);
                    }
                    if (!method.getName().equals("edit")) throw new AssertionError(method);
                    Map<String, String> changes = new HashMap<>();
                    return Proxy.newProxyInstance(AppStoreSyncTest.class.getClassLoader(),
                            new Class<?>[]{SharedPreferences.Editor.class}, (editor, op, values) -> {
                                switch (op.getName()) {
                                    case "putString": changes.put((String) values[0], (String) values[1]); return editor;
                                    case "remove": changes.put((String) values[0], null); return editor;
                                    case "apply":
                                        changes.forEach((key, value) -> {
                                            if (value == null) data.remove(key);
                                            else data.put(key, value);
                                        });
                                        return null;
                                    default: throw new AssertionError(op);
                                }
                            });
                });
    }

    private final SharedPreferences prefs = preferences();
    private final AppStore store = new AppStore(prefs);

    private static JSONObject item(String id) throws Exception {
        return new JSONObject().put("id", id).put("duration", 20000).put("position", 10000);
    }

    @Test public void 旧账号排队的清空不能影响新账号() throws Exception {
        store.activateUser("A");
        BridgeCommands commands = new BridgeCommands(null, null, store, null, null, null, null);
        String owner = commands.pendingWriteOwner("clear-bookmarks");
        assertEquals("A", commands.pendingWriteOwner("bookmark"));
        assertEquals("A", commands.pendingWriteOwner("clear-history"));
        assertNull(commands.pendingWriteOwner("library"));
        new AppStore(prefs).activateUser("B");
        store.toggleBookmark(item("1"));
        assertThrows(IllegalStateException.class, () -> commands.dispatchQueued("clear-bookmarks", new JSONObject(), owner));
        assertTrue(store.hasBookmark("1"));
    }

    @Test public void 查询期间取消收藏并新增另一项() throws Exception {
        store.activateUser("A");
        store.toggleBookmark(item("1"));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch response = new CountDownLatch(1);
        FutureTask<JSONObject> sync = new FutureTask<>(() -> {
            JSONObject delayed = store.cloudSnapshot();
            started.countDown();
            assertTrue(response.await(5, TimeUnit.SECONDS));
            return store.applyCloudSnapshot("A", delayed);
        });
        new Thread(sync).start();
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            AppStore other = new AppStore(prefs);
            other.toggleBookmark(item("1"));
            other.toggleBookmark(item("2"));
        } finally {
            response.countDown();
        }
        JSONObject upload = sync.get(5, TimeUnit.SECONDS);
        assertTrue(upload.getJSONObject("bookmarks").has("2"));
        assertTrue(upload.getJSONObject("bookmarkDeleted").has("1"));
        assertFalse(store.hasBookmark("1"));
        assertTrue(store.hasBookmark("2"));
        assertTrue(store.cloudSnapshot().getJSONObject("bookmarkDeleted").getLong("1") > 0);
    }

    @Test public void 上传期间本地清空不受已交付快照影响() throws Exception {
        store.activateUser("A");
        store.recordProgress(item("1"));
        store.recordProgress(item("1").put("episode", 2).put("position", 3000));
        JSONObject upload = store.applyCloudSnapshot("A", new JSONObject());
        assertEquals(1, upload.getJSONObject("history").getJSONObject("1").getInt("episode"));
        assertEquals(3000, store.getProgress("1", 2).getLong("position"));
        store.clearHistory();
        assertTrue(upload.getJSONObject("history").has("1"));
        JSONObject next = store.applyCloudSnapshot("A", upload);
        assertTrue(next.getJSONObject("historyDeleted").has("1"));
        assertEquals(0, store.library().getJSONArray("progress").length());
    }

    @Test public void 查询期间清收藏保留新旧墓碑() throws Exception {
        store.activateUser("A");
        store.toggleBookmark(item("1"));
        JSONObject delayed = store.cloudSnapshot();
        delayed.getJSONObject("bookmarkDeleted").put("3", 123);
        store.toggleBookmark(item("2"));
        store.clearBookmarks();
        JSONObject upload = store.applyCloudSnapshot("A", delayed);
        assertEquals(3, upload.getJSONObject("bookmarkDeleted").length());
        JSONObject saved = store.cloudSnapshot();
        assertEquals(0, saved.getJSONObject("bookmarks").length());
        assertEquals(3, saved.getJSONObject("bookmarkDeleted").length());
    }

    @Test public void 查询期间清历史不恢复任何一集() throws Exception {
        store.activateUser("A");
        store.recordProgress(item("1"));
        store.recordProgress(item("1").put("episode", 2));
        JSONObject delayed = store.cloudSnapshot();
        store.recordProgress(item("2"));
        store.clearHistory();
        JSONObject upload = store.applyCloudSnapshot("A", delayed);
        assertEquals(0, upload.getJSONObject("history").length());
        assertEquals(2, upload.getJSONObject("historyDeleted").length());
        assertNull(store.getProgress("1", 1));
        assertNull(store.getProgress("1", 2));
        assertEquals(2, store.cloudSnapshot().getJSONObject("historyDeleted").length());
    }

    @Test public void 另一实例切换账号或登出后丢弃旧响应() throws Exception {
        store.activateUser("A");
        store.toggleBookmark(item("1"));
        JSONObject delayed = store.cloudSnapshot();
        AppStore other = new AppStore(prefs);
        other.activateUser("B");
        other.toggleBookmark(item("2"));
        assertThrows(IllegalStateException.class, () -> store.applyCloudSnapshot("A", delayed));
        assertFalse(other.hasBookmark("1"));
        assertTrue(other.hasBookmark("2"));
        other.activateUser("");
        assertThrows(IllegalStateException.class, () -> store.applyCloudSnapshot("A", delayed));
        assertFalse(other.hasBookmark("1"));
    }

    @Test public void 同时刻删除优先重新收藏和重看胜过旧墓碑() throws Exception {
        store.activateUser("A");
        store.toggleBookmark(item("1"));
        store.recordProgress(item("1"));
        JSONObject initial = store.cloudSnapshot();
        JSONObject deleted = new JSONObject()
                .put("bookmarkDeleted", new JSONObject().put("1", initial.getJSONObject("bookmarks").getJSONObject("1").getLong("addedAt")))
                .put("historyDeleted", new JSONObject().put("1", initial.getJSONObject("history").getJSONObject("1").getLong("updatedAt")));
        store.applyCloudSnapshot("A", deleted);
        assertFalse(store.hasBookmark("1"));
        assertNull(store.getProgress("1", 1));
        store.toggleBookmark(item("1"));
        store.recordProgress(item("1").put("episode", 2));
        JSONObject upload = store.applyCloudSnapshot("A", deleted);
        assertTrue(store.hasBookmark("1"));
        assertNotNull(store.getProgress("1", 2));
        assertEquals(0, upload.getJSONObject("bookmarkDeleted").length());
        assertEquals(0, upload.getJSONObject("historyDeleted").length());
    }

    @Test public void 合并后按剧裁剪且再次同步不复活() throws Exception {
        store.activateUser("A");
        JSONObject history = new JSONObject();
        long future = System.currentTimeMillis() + 60000;
        for (int i = 1; i <= 51; i++) {
            String id = String.valueOf(i);
            history.put(id, item(id).put("updatedAt", future + i));
        }
        JSONObject delayed = new JSONObject().put("history", history);
        JSONObject upload = store.applyCloudSnapshot("A", delayed);
        assertTrue(upload.getJSONObject("historyDeleted").getLong("1") > future + 1);
        assertEquals(50, upload.getJSONObject("history").length());
        store.applyCloudSnapshot("A", delayed);
        assertNull(store.getProgress("1", 1));
        assertEquals(51, history.length());
    }
}
