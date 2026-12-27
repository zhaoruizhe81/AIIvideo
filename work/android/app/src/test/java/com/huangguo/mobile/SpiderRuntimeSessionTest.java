package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;

/** 所有请求都由会话回填或在参数检查时结束。 */
public class SpiderRuntimeSessionTest {
    private static final String URL = "https://unit.invalid/item";

    private static SpiderRuntime.Session session(JSONObject pages, CatalogBudget budget) {
        SpiderRuntime.Session s = new SpiderRuntime.Session("home", "", "{}", 15000, 1, pages, budget);
        s.hosts = new String[]{"unit.invalid"};
        return s;
    }

    @Test public void 宿主握手字段不进入脚本且原参数保留() throws Exception {
        JSONObject pages = new JSONObject().put(URL, "正文");
        JSONObject args = new JSONObject().put("id", "001").put("__internal", 1)
                .put(SpiderRuntime.ARG_SHIELD_PAGES, pages);
        JSONObject exposed = new JSONObject(SpiderRuntime.sanitizeArgs(args));
        assertEquals(1, exposed.length());
        assertEquals("001", exposed.getString("id"));
        assertSame(pages, args.getJSONObject(SpiderRuntime.ARG_SHIELD_PAGES));
    }

    @Test public void 回填按字符限长且路径前缀仅匹配同一主机的非根路径() throws Exception {
        String limit = "页".repeat(512 * 1024);
        JSONObject pages = new JSONObject().put(URL, limit).put("https://unit.invalid/big", limit + "页");
        JSONObject filtered = SpiderCannedPages.fromArgs(new JSONObject().put(SpiderRuntime.ARG_SHIELD_PAGES, pages));
        assertEquals(2, pages.length());
        assertEquals(1, filtered.length());
        assertEquals(limit, SpiderCannedPages.find(filtered, URL + "/1"));
        assertNull(SpiderCannedPages.find(filtered, "https://unit.invalid/"));
        assertNull(SpiderCannedPages.find(filtered, "https://other.invalid/item"));
    }

    @Test public void 请求解析保留表单分隔符且未知字符集报错() throws Exception {
        JSONObject input = new JSONObject().put("method", " post ").put("body", "q=中&n=2")
                .put("charset", "GBK").put("headers", new JSONObject().put("X-Test", "001"));
        SpiderNetRequest request = new SpiderNetRequest(input);
        assertEquals("POST", request.method);
        assertFalse(request.jsonFormat);
        assertEquals("001", request.headers.get("X-Test"));
        assertEquals("q=%D6%D0&n=2", SpiderNetRequest.encodeFormBody(request.body, request.charset()));
        input.put("charset", "not-a-charset");
        assertThrows(IOException.class, () -> new SpiderNetRequest(input).charset());
    }

    @Test public void 先检查协议和主机再查回填且命中后跳过发包参数解析() throws Exception {
        String http = "http://unit.invalid/item";
        String other = "https://sub.unit.invalid/item";
        JSONObject pages = new JSONObject().put(http, "A").put(other, "B").put(URL, "C");
        SpiderRuntime.Session s = session(pages, null);
        JSONObject req = new JSONObject().put("method", "INVALID");
        assertEquals("net 拒绝：只允许 https", assertThrows(IOException.class,
                () -> SpiderRuntime.net(s, req.put("url", http))).getMessage());
        assertEquals("net 拒绝：主机不在白名单", assertThrows(IOException.class,
                () -> SpiderRuntime.net(s, req.put("url", other))).getMessage());
        JSONObject hit = SpiderRuntime.net(s, req.put("url", URL));
        assertTrue(hit.getBoolean("ok"));
        assertEquals(200, hit.getInt("status"));
        assertEquals("C", hit.getString("body"));
        assertThrows(IllegalArgumentException.class,
                () -> SpiderRuntime.net(s, req.put("url", "https://unit.invalid/else")));
    }

    @Test public void 批量限制条数并按原位置保留单项错误() throws Exception {
        JSONObject pages = new JSONObject();
        JSONArray requests = new JSONArray();
        for (int i = 0; i < 31; i++) {
            String url = URL + "?id=" + i;
            pages.put(url, "page" + i);
            requests.put(i == 2 ? JSONObject.NULL : new JSONObject().put("url", url));
        }
        SpiderRuntime.Session s = session(pages, CatalogBudget.start(8000));
        JSONObject args = new JSONObject().put("requests", requests).put("concurrency", 2);
        JSONArray results = SpiderRuntime.netAll(s, args).getJSONArray("results");
        assertEquals(30, results.length());
        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.getJSONObject(i);
            if (i == 2) {
                assertFalse(item.getBoolean("ok"));
                assertEquals("net 拒绝：只允许 https", item.getString("error"));
            } else {
                assertEquals("page" + i, item.getString("body"));
            }
        }
        assertThrows(IOException.class, () -> SpiderRuntime.netAll(s, new JSONObject()));
    }

    @Test public void 单项请求继承会话预算并恢复外层上下文() throws Exception {
        CatalogBudget outer = CatalogBudget.start(8000);
        CatalogBudget inner = CatalogBudget.playback(15000);
        JSONObject req = new JSONObject().put("url", URL);
        SpiderRuntime.Session s = session(new JSONObject().put(URL, "ok"), inner);
        outer.run(() -> {
            assertEquals("ok", SpiderRuntime.net(s, req).getString("body"));
            assertSame(outer, CatalogBudget.current());
            inner.close();
            assertEquals(0, s.waitMs(15000));
            assertEquals(CatalogBudget.PLAYBACK_TIMEOUT, assertThrows(SocketTimeoutException.class,
                    () -> SpiderRuntime.net(s, req)).getMessage());
            assertSame(outer, CatalogBudget.current());
            return null;
        });
        assertNull(CatalogBudget.current());
    }

    @Test public void 批量工作线程读请求时已绑定会话预算() throws Exception {
        CatalogBudget budget = CatalogBudget.start(8000);
        SpiderRuntime.Session s = session(new JSONObject().put(URL, "bound"), budget);
        Thread caller = Thread.currentThread();
        // 仅在工作线程拿到同一预算时才给出回填地址，否则走空地址错误。
        JSONObject probe = new JSONObject() {
            @Override public String optString(String key, String fallback) {
                if ("url".equals(key) && Thread.currentThread() != caller && CatalogBudget.current() == budget) {
                    return URL;
                }
                return fallback;
            }
        };
        JSONObject args = new JSONObject().put("requests", new JSONArray().put(probe));
        JSONObject result = SpiderRuntime.netAll(s, args).getJSONArray("results").getJSONObject(0);
        assertEquals("bound", result.getString("body"));
        assertNull(CatalogBudget.current());
    }

    @Test public void 看门狗区分播放超时并忽略已完成的调用() {
        SpiderRuntime.Session play = session(null, CatalogBudget.playback(15000));
        play.watchdog.run();
        assertTrue(play.timedOut);
        assertEquals(0, play.done.getCount());
        assertEquals(CatalogBudget.PLAYBACK_TIMEOUT, play.error);
        SpiderRuntime.Session normal = session(null, null);
        normal.watchdog.run();
        assertEquals("spider 超时（15s）", normal.error);
        SpiderRuntime.Session done = session(null, null);
        SpiderRuntime.finish(done, true, null, null);
        done.watchdog.run();
        assertFalse(done.timedOut);
        assertNull(done.error);
    }

    @Test public void 仅第一次完成有效且拒收非对象结果() throws Exception {
        SpiderRuntime.Session first = session(null, null);
        JSONObject payload = new JSONObject().put("answer", 42);
        SpiderRuntime.finish(first, true, payload, null);
        SpiderRuntime.finish(first, false, null, "迟到的错误");
        assertTrue(first.finished);
        assertEquals(0, first.done.getCount());
        assertSame(payload, first.result);
        assertNull(first.error);

        SpiderRuntime.Session invalid = session(null, null);
        SpiderRuntime.finish(invalid, true, new JSONArray(), null);
        SpiderRuntime.finish(invalid, true, payload, null);
        assertNull(invalid.result);
        assertTrue(invalid.error.contains("payload 不是 JSON 对象"));
    }
}
