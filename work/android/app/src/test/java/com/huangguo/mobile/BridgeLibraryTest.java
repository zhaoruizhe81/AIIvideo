package com.huangguo.mobile;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class BridgeLibraryTest {
    private final BridgeQueue queue = new BridgeQueue(Runnable::run, () -> false);
    private final AppStore store = new AppStore(RuntimeEnvironment.getApplication());
    private final BridgeCommands commands = new BridgeCommands(null, null, store, null, null);

    @Before public void clearDatabase() throws Exception {
        FutureTask<Void> reset = new FutureTask<>(() -> {
            LibraryDatabase.get(RuntimeEnvironment.getApplication()).clearAllTables();
            return null;
        });
        queue.execute("library", reset);
        reset.get(10, TimeUnit.SECONDS);
    }

    @After public void close() {
        queue.shutdown();
    }

    private Object call(String action, JSONObject args) throws Exception {
        FutureTask<Object> result = new FutureTask<>(() -> commands.dispatch(action, args));
        queue.execute(action, result);
        return result.get(10, TimeUnit.SECONDS);
    }

    @Test public void latestProgressFollowsViewingOrderForRequestedVideo() throws Exception {
        JSONObject video = new JSONObject().put("id", "film");
        assertNull(call("get-latest-progress", video));
        FutureTask<Void> write = new FutureTask<>(() -> {
            JSONObject item = new JSONObject().put("id", "film").put("duration", 90000).put("position", 35000);
            store.recordProgress(item.put("episode", 5));
            store.recordProgress(item.put("episode", 2));
            store.recordProgress(item.put("id", "other").put("episode", 4));
            return null;
        });
        queue.execute("progress", write);
        JSONObject latest = (JSONObject) call("get-latest-progress", video);
        write.get(10, TimeUnit.SECONDS);
        assertEquals(2, latest.getInt("episode"));
        assertEquals(5, ((JSONObject) call("get-progress", video.put("episode", 5))).getInt("episode"));
        call("clear-history", new JSONObject());
        assertNull(call("get-latest-progress", video));
    }

    @Test public void likesAndSearchesRoundTripThroughBridge() throws Exception {
        JSONObject item = new JSONObject().put("id", "film");
        JSONObject empty = new JSONObject();
        assertEquals(true, call("like", item));
        assertEquals(true, call("like-state", item));
        assertEquals(false, call("bookmark-state", item));
        assertEquals(true, call("clear-likes", empty));
        assertEquals(false, call("like-state", item));
        JSONObject old = new JSONObject().put("items", new JSONArray().put("旧词"));
        assertEquals(true, call("migrate-search", old));
        assertEquals(true, call("save-search", new JSONObject().put("query", "新词")));
        JSONArray words = (JSONArray) call("search-history", empty);
        assertEquals("新词", words.getString(0));
        assertEquals("旧词", words.getString(1));
        assertEquals(true, call("clear-search", empty));
        call("migrate-search", old);
        assertEquals(0, ((JSONArray) call("search-history", empty)).length());
    }
}
