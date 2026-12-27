package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
        p.put("feedList", new org.json.JSONArray("[{\"title\":\"x\"},{}]"));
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
        return new VlcPlaylist(new JSONObject("{\"feedList\":[{\"id\":\"a\",\"source\":\"s\"}],\"hasMore\":true}"));
    }

    @Test public void 续页_正常追加返回条数() throws Exception {
        VlcPlaylist list = feed();
        assertTrue(list.beginMore(0));
        assertFalse(list.beginMore(0));
        String json = "{\"items\":[{\"id\":\"b\",\"title\":\"B\"},{\"id\":\"c\",\"cover\":\"u\"}],\"hasMore\":true}";
        int added = list.finishMore(json);
        assertEquals(2, added);
        assertEquals(3, list.pageCount());
        assertEquals("b", list.pageVideoId(1));
        assertEquals("c", list.pageVideoId(2));
        assertFalse(list.beginMore(0));
        assertTrue(list.beginMore(1));
        list.finishMore("{\"hasMore\":false}");
        assertFalse(list.beginMore(2));
    }

    /** 空 id 的条目被丢弃，不占位。 */
    @Test public void 续页_空id条目被丢弃() throws Exception {
        VlcPlaylist list = feed();
        String json = "{\"items\":[{\"id\":\"\"},{\"id\":\"x\"},{}]}";
        assertEquals(1, list.finishMore(json));
        assertEquals(2, list.pageCount());
        assertEquals("x", list.pageVideoId(1));
    }

    /** 脏 JSON / 空串 / 缺 items 都不炸、返回 0。 */
    @Test public void 续页_脏输入返回0() throws Exception {
        VlcPlaylist list = feed();
        assertEquals(0, list.finishMore(""));
        assertEquals(0, list.finishMore(null));
        assertEquals(0, list.finishMore("not-json"));
        assertEquals(0, list.finishMore("{\"hasMore\":true}"));
        assertEquals(1, list.pageCount());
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
