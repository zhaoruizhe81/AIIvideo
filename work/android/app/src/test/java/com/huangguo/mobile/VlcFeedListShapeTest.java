package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.huangguo.mobile.VlcPlaylist.MorePage;
import com.huangguo.mobile.VlcPlaylist.MoreRequest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * 刷视频模式（FEED_LIST 形态）纯逻辑回归 —— 形态判定 / index 钳制 / 续页追加解析。
 *
 * <p>这些逻辑一旦写错症状是「刷视频里混进整部剧的集」「滑到底续页串到别的列表」
 * 或「index 越界开播第 0 条」——都是真机上难二分的问题。抽成纯函数在这里钉死。
 */
public class VlcFeedListShapeTest {

    // ── classifyShape：三形态互斥 ──────────────────────────────────

    /** feedList 非空（含带 id 条目）→ FEED_LIST，即便同时带了 eps。 */
    @Test public void 形态_feedList非空即FEED_LIST() throws Exception {
        JSONObject p = new JSONObject();
        p.put("feedList", new org.json.JSONArray("[{\"id\":\"1\"},{\"id\":\"2\"}]"));
        p.put("eps", new org.json.JSONArray("[1,2,3]"));   // 故意也带 eps
        assertEquals(VlcPlaylist.SHAPE_FEED_LIST, VlcPlaylist.classifyShape(p));
    }

    /** 没有 feedList、eps 长度>1 → SERIES。 */
    @Test public void 形态_eps多集即SERIES() throws Exception {
        JSONObject p = new JSONObject();
        p.put("eps", new org.json.JSONArray("[1,2,3]"));
        assertEquals(VlcPlaylist.SHAPE_SERIES, VlcPlaylist.classifyShape(p));
    }

    /** 没有 feedList、eps 长度<=1 → SINGLE。 */
    @Test public void 形态_单集即SINGLE() throws Exception {
        JSONObject p = new JSONObject();
        p.put("eps", new org.json.JSONArray("[1]"));
        assertEquals(VlcPlaylist.SHAPE_SINGLE, VlcPlaylist.classifyShape(p));
        JSONObject empty = new JSONObject();
        assertEquals(VlcPlaylist.SHAPE_SINGLE, VlcPlaylist.classifyShape(empty));
        assertEquals(VlcPlaylist.SHAPE_SINGLE, VlcPlaylist.classifyShape(null));
    }

    /** feedList 全是脏数据（无 id）→ 不算 FEED_LIST，退回按 eps 判定。 */
    @Test public void 形态_feedList全脏退回其他形态() throws Exception {
        JSONObject p = new JSONObject();
        p.put("feedList", new org.json.JSONArray("[{\"title\":\"x\"},{},{\"id\":null}]"));
        p.put("eps", new org.json.JSONArray("[1,2]"));
        assertEquals(VlcPlaylist.SHAPE_SERIES, VlcPlaylist.classifyShape(p));
    }

    // ── clampIndex：越界钳制 ───────────────────────────────────────

    @Test public void 钳制_正常与越界() {
        assertEquals(0, VlcPlaylist.clampIndex(0, 5));
        assertEquals(2, VlcPlaylist.clampIndex(2, 5));
        assertEquals(4, VlcPlaylist.clampIndex(9, 5));    // 上越界 → count-1
        assertEquals(0, VlcPlaylist.clampIndex(-3, 5));   // 下越界 → 0
        assertEquals(0, VlcPlaylist.clampIndex(3, 0));    // 空列表 → 0
    }

    private VlcPlaylist feed() throws Exception {
        return new VlcPlaylist(new JSONObject("{\"feedList\":[{\"id\":\"a\",\"source\":\"s\",\"episodeCount\":8}],"
                + "\"listToken\":\"token\",\"feedGeneration\":\"g\",\"nextPage\":2,\"hasMore\":true}"));
    }

    private JSONObject response(MoreRequest request, String status, String items, int next) throws Exception {
        return new JSONObject().put("listToken", request.token).put("generation", request.generation)
                .put("requestId", request.id).put("fromIndex", request.from).put("page", request.page)
                .put("status", status).put("items", new JSONArray(items)).put("hasMore", next > 0)
                .put("nextPage", next > 0 ? next : JSONObject.NULL);
    }

    @Test public void 续页_提前三条请求且只提交一次() throws Exception {
        VlcPlaylist list = feed();
        assertEquals(8, list.pageEpisodeCount(0));
        assertTrue(list.beginMore(0));
        assertTrue(list.moreAvailable());
        assertFalse(list.beginMore(0));
        MoreRequest request = list.moreRequest();
        assertEquals("\"token\",1,\"g\",1,2", request.arguments());
        String items = "[{\"id\":\"001\"},{\"id\":\"1\",\"episodeCount\":5,\"cover\":\"u\"},{\"id\":\"abc-002\"},{\"id\":\"d\"}]";
        MorePage page = request.read(response(request, "added", items, 5).toString());
        assertEquals(1, list.pageCount());
        assertEquals(4, list.finishMore(request, page));
        assertEquals(-1, list.finishMore(request, page));
        assertEquals(5, list.pageCount());
        assertEquals("001", list.pageVideoId(1));
        assertEquals("1", list.pageVideoId(2));
        assertEquals("abc-002", list.pageVideoId(3));
        assertEquals(0, list.pageEpisodeCount(1));
        assertEquals(5, list.pageEpisodeCount(2));
        assertEquals("u", list.pageCover(2));
        assertFalse(list.beginMore(0));
        assertTrue(list.beginMore(1));
        MoreRequest end = list.moreRequest();
        assertEquals("\"token\",5,\"g\",2,5", end.arguments());
        assertEquals(-1, list.finishMore(request, page));
        assertFalse(list.beginMore(4));
        assertEquals(0, list.finishMore(end, end.read(response(end, "end", "[]", 0).toString())));
        assertFalse(list.moreAvailable());
        assertFalse(list.beginMore(4));
    }

    @Test public void 续页_失败立即交回且换号重试原页() throws Exception {
        VlcPlaylist list = feed();
        assertTrue(list.beginMore(0));
        MoreRequest request = list.moreRequest();
        String failed = response(request, "failed", "[]", 2).toString();
        int[] calls = {0};
        MorePage page = VlcPageBridge.pollMore(request, (script, wait) -> {
            assertTrue(script.contains("__hgNativeFeedMore(" + request.arguments() + ")"));
            calls[0]++;
            return failed;
        });
        assertSame(MorePage.FAILED, page);
        assertEquals(1, calls[0]);
        assertEquals(-1, list.finishMore(request, page));
        assertTrue(list.moreAvailable());
        assertTrue(list.beginMore(0));
        assertEquals("\"token\",1,\"g\",2,2", list.moreRequest().arguments());
        assertNull(list.moreRequest().read(failed));
    }

    @Test public void 续页_确认丢失后重读原批并重发确认() throws Exception {
        VlcPlaylist list = feed();
        assertTrue(list.beginMore(0));
        MoreRequest request = list.moreRequest();
        String json = response(request, "added", "[{\"id\":\"x\"}]", 0).toString();
        MorePage lost = VlcPageBridge.pollMore(request, (script, wait) -> script.contains("FeedAck") ? "" : json);
        assertNull(lost);
        assertEquals(-1, list.finishMore(request, lost));
        assertEquals(1, list.pageCount());
        assertTrue(list.beginMore(0));
        assertSame(request, list.moreRequest());
        int[] acks = {0};
        MorePage accepted = VlcPageBridge.pollMore(request, (script, wait) -> {
            if (script.contains("FeedMore")) return json;
            assertTrue(script.contains("__hgNativeFeedAck(" + request.arguments() + ")"));
            return ++acks[0] == 1 ? "" : "ok";
        });
        assertEquals(2, acks[0]);
        assertEquals(1, list.finishMore(request, accepted));
        assertEquals(2, list.pageCount());
        assertFalse(list.moreAvailable());
    }

    @Test public void 续页_身份不符或脏数据不确认不丢游标() throws Exception {
        VlcPlaylist list = feed();
        assertTrue(list.beginMore(0));
        MoreRequest request = list.moreRequest();
        String items = "[{\"id\":\"x\"}]";
        for (String field : new String[]{"listToken", "generation", "requestId", "fromIndex", "page"}) {
            String stale = response(request, "added", items, 3).put(field, 99).toString();
            assertNull(field, request.read(stale));
        }
        for (String raw : new String[]{null, "", "not-json", "{}", response(request, "added", items, 2).toString(),
                response(request, "added", "[]", 3).toString(), response(request, "end", items, 0).toString(),
                response(request, "added", "[{\"id\":\"x\"},{}]", 3).toString(),
                response(request, "added", "[{\"id\":\"x\"},{\"id\":\"x\"}]", 3).toString()}) {
            assertNull(raw, request.read(raw));
        }
        assertEquals(-1, list.finishMore(request, null));
        assertTrue(list.moreAvailable());
        assertEquals(1, list.pageCount());
    }

    @Test public void 续页_取消后不再轮询且保留中断标记() throws Exception {
        VlcPlaylist list = feed();
        assertTrue(list.beginMore(0));
        int[] reads = {0};
        try {
            assertNull(VlcPageBridge.pollMore(list.moreRequest(), (script, wait) -> {
                reads[0]++;
                Thread.currentThread().interrupt();
                return "pending";
            }));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, reads[0]);
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void 进度_保留真实集号和分条来源() throws Exception {
        VlcPlaylist series = new VlcPlaylist(new JSONObject("{\"eps\":[2,7,11],\"index\":99,\"id\":\"001\"}"));
        JSONObject record = VlcProgress.record(series, series.initialPosition, "", 300, 400, false, "");
        assertEquals(11, record.getInt("episode"));
        assertEquals("001", record.getString("id"));
        assertEquals("feed", record.getString("mode"));
        VlcPlaylist single = new VlcPlaylist(new JSONObject("{\"episode\":7}"));
        assertEquals(7, single.pageEpisode(0));
        JSONObject clip = VlcProgress.record(feed(), 0, "", 100, 200, true, "");
        assertEquals(1, clip.getInt("episode"));
        assertEquals("s", clip.getString("source"));
        assertEquals("feedList", clip.getString("mode"));
    }
}
