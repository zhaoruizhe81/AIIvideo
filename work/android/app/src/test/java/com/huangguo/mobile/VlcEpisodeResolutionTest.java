package com.huangguo.mobile;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

/**
 * 单集解析结果与备选线路选择的纯逻辑回归。
 *
 * <p>真机问题：第 2 集的 VLC 日志只有 HTTP 403 → alts-exhausted，一条换线日志都没有。
 * 原因有两处：
 * 1. {@code __hgNativeEpisode(id, ep)} 以前只回 URL 字符串，fetch/prefetch 路径
 *    只缓存地址，不保留这一集的备选线路；
 * 2. {@code altsOf(pos)} 只读 payload 里初始 index 那一集的 alts。
 *
 * <p>这里钉住新契约 {@code {url, alts}} 与旧 URL 字符串的兼容解析，以及
 * 「解析回来的备选优先于初始 payload 备选」的选择规则。
 */
public class VlcEpisodeResolutionTest {
    @Test public void 空线路立即结束轮询且区别于超时() {
        assertNull(VlcPageBridge.parseEpisodeResolution(""));
        VlcPageBridge.EpisodeResolution failure = VlcPageBridge.parseEpisodeResolution("{\"error\":\"failed\"}");
        assertNotNull(failure);
        assertEquals("", failure.url);
        assertEquals("第 2 集取不到播放地址，滑到别的集再回来试试", VlcPageBridge.resolutionError(2, failure));
        VlcPageBridge.EpisodeResolution timeout = VlcPageBridge.parseEpisodeResolution("{\"error\":\"timeout\"}");
        assertEquals(true, VlcPageBridge.resolutionError(2, timeout).contains(CatalogBudget.PLAYBACK_TIMEOUT));
        assertEquals(15000, CatalogBudget.PLAYBACK_MS);
    }

    @Test public void proxyRejectionStopsPollingAndNeverBecomesAUrl() {
        VlcPageBridge.EpisodeResolution failure = VlcPageBridge.parseEpisodeResolution("{\"error\":\"proxy\"}");
        assertNotNull(failure);
        assertEquals("", failure.url);
        assertEquals("系统代理连接失败，请检查代理设置后重试。", VlcPageBridge.resolutionError(2, failure));
    }

    @Test public void 单集主线失败后按序换线且全部失败不回绕() throws Exception {
        JSONObject payload = new JSONObject("{\"eps\":[7],\"url\":\"https://cdn/main\",\"alts\":["
                + "\"https://cdn/main\",null,\"ftp://bad\",\"http:///bad\",\"https://cdn/a\","
                + "\"https://cdn/a\",\"https://cdn/b\",\"https://cdn/c\",\"https://cdn/d\",\"https://cdn/e\"]}");
        assertEquals(VlcPlaylist.SHAPE_SINGLE, VlcPlaylist.classifyShape(payload));
        VlcSession session = new VlcSession();
        VlcPageBridge.seedEpisode(session, 0, payload);
        assertEquals("https://cdn/main", session.urlOf(0));
        for (String line : new String[]{"a", "b", "c", "d"}) {
            assertEquals("https://cdn/" + line, session.failOver(0));
        }
        assertNull(session.failOver(0));
        assertNull(session.failOver(0));
    }

    @Test public void 单集替换多集不沿用旧备选也不启用过期表() throws Exception {
        VlcSession session = new VlcSession();
        JSONObject payload = new JSONObject("{\"url\":\"https://cdn/old\",\"alts\":[\"https://cdn/alt\"]}");
        VlcPageBridge.seedEpisode(session, 3, payload);
        assertEquals("https://cdn/old", session.urlOf(3));
        session.reset();
        payload.put("at", System.currentTimeMillis() - VlcSession.URL_TTL_MS);
        VlcPageBridge.seedEpisode(session, 0, payload);
        assertNull(session.failOver(0));
        assertNull(session.failOver(3));
    }

    @Test public void 单集换线早期时钟不覆盖续播点且允许用户回退() {
        long start = 63_000;
        long saved = VlcProgress.singlePosition(start, start, 220);
        assertEquals(start, saved);
        assertEquals(start, VlcProgress.singlePosition(start, saved, -1));
        saved = VlcProgress.singlePosition(0, saved, 81_200);
        assertEquals(81_200, VlcProgress.singlePosition(0, saved, 0));
        assertEquals(81_200, VlcProgress.singlePosition(saved, saved, 100));
        assertEquals(12_000, VlcProgress.singlePosition(0, saved, 12_000));
    }

    /** 新契约：对象解析出主地址与备选列表（非字符串/非 http(s)/主地址自身都被剔除）。 */
    @Test public void 解析对象结果并剔除主地址与无效备选() {
        VlcPageBridge.EpisodeResolution r = VlcPageBridge.parseEpisodeResolution(
                "{\"url\":\"https://cdn/ep2-main.m3u8\",\"alts\":["
                        + "\"https://cdn/ep2-main.m3u8\","
                        + "\"ftp://cdn/bad.m3u8\","
                        + "\"https://cdn/ep2-a1.m3u8\","
                        + "\"\","
                        + "123,"
                        + "{\"url\":\"https://cdn/nested\"},"
                        + "\"https://cdn/ep2-a2.m3u8\"]}");
        assertNotNull(r);
        assertEquals("https://cdn/ep2-main.m3u8", r.url);
        assertArrayEquals(new String[] {"https://cdn/ep2-a1.m3u8", "https://cdn/ep2-a2.m3u8"}, r.alts);
    }

    /** 旧契约：裸 http(s) URL 字符串照样可用，备选为空表。 */
    @Test public void 兼容旧URL字符串() {
        VlcPageBridge.EpisodeResolution r = VlcPageBridge.parseEpisodeResolution("https://cdn/legacy.m3u8");
        assertNotNull(r);
        assertEquals("https://cdn/legacy.m3u8", r.url);
        assertArrayEquals(new String[0], r.alts);
        assertNotNull(VlcPageBridge.parseEpisodeResolution("http://cdn/legacy.m3u8"));
    }

    /** 防御：JSON 字符串字面量包着的对象也能解开。 */
    @Test public void 解析带引号的对象文本() {
        String inner = "{\"url\":\"https://cdn/a.m3u8\",\"alts\":[\"https://cdn/b.m3u8\"]}";
        VlcPageBridge.EpisodeResolution r =
                VlcPageBridge.parseEpisodeResolution(org.json.JSONObject.quote(inner));
        assertNotNull(r);
        assertEquals("https://cdn/a.m3u8", r.url);
        assertArrayEquals(new String[] {"https://cdn/b.m3u8"}, r.alts);
    }

    /** 空串、空白、坏 JSON、非字符串/非 http(s) 地址都返回 null，让调用方继续轮询。 */
    @Test public void 无效结果返回null() {
        assertNull(VlcPageBridge.parseEpisodeResolution(null));
        assertNull(VlcPageBridge.parseEpisodeResolution(""));
        assertNull(VlcPageBridge.parseEpisodeResolution("   "));
        assertNull(VlcPageBridge.parseEpisodeResolution("not-json"));
        assertNull(VlcPageBridge.parseEpisodeResolution("ftp://cdn/nope.m3u8"));
        assertNull(VlcPageBridge.parseEpisodeResolution("{\"url\":\"\",\"alts\":[\"https://cdn/a\"]}"));
        assertNull(VlcPageBridge.parseEpisodeResolution("{\"url\":123}"));
        assertNull(VlcPageBridge.parseEpisodeResolution("{\"url\":[\"https://cdn/a\"]}"));
        assertNull(VlcPageBridge.parseEpisodeResolution("{bad json"));
    }

    /** 非首集没有 payload 备选时，解析回来的备选必须生效（本次 bug 的核心）。 */
    @Test public void 非首集解析备选优先且不回落初始表() {
        String[] fetched = new String[] {"https://cdn/ep2-a1", "https://cdn/ep2-a2"};
        String[] seed = new String[] {"https://cdn/ep1-only"};
        VlcSession session = new VlcSession();
        session.accept(0, "https://cdn/first", seed, System.currentTimeMillis());
        session.accept(1, "https://cdn/second", fetched, System.currentTimeMillis());
        assertArrayEquals(fetched, session.altsOf(1));
        assertNull(session.altsOf(2));
    }

    /** 起播集没有解析结果时回落到 payload 初始备选；解析结果存在时以解析结果为准。 */
    @Test public void 首集回落初始备选但解析结果覆盖它() {
        String[] seed = new String[] {"https://cdn/ep1-a"};
        VlcSession session = new VlcSession();
        session.accept(0, "https://cdn/first", seed, System.currentTimeMillis());
        assertArrayEquals(seed, session.altsOf(0));
        String[] fetched = new String[] {"https://cdn/ep1-new"};
        session.accept(0, "https://cdn/new", fetched, System.currentTimeMillis());
        assertArrayEquals(fetched, session.altsOf(0));
    }

    /** 端到端纯逻辑：第 2 集结果入库 → 取备选 → 换线游标推进 → 地址更新。 */
    @Test public void 第二集换线链路可复现() {
        VlcSession session = new VlcSession();
        int pos = 1;
        VlcPageBridge.EpisodeResolution r = VlcPageBridge.parseEpisodeResolution(
                "{\"url\":\"https://cdn/ep2-main\",\"alts\":[\"https://cdn/ep2-a1\"]}");
        assertNotNull(r);
        session.accept(pos, r.url, r.alts, r.at);
        assertEquals("https://cdn/ep2-a1", session.failOver(pos));

        assertEquals("https://cdn/ep2-a1", session.urlOf(pos));
        assertNull(session.failOver(pos));
    }

    @Test public void 拒绝空主机与非法端口() {
        for (String bad : new String[]{"https://", "http:///abc", "https://?q=a", "http://:8888/x",
                "https://a:99999/b", "http://a b/c", "http://\\a"}) {
            assertNull(bad, VlcPageBridge.parseEpisodeResolution(bad));
        }
        assertNotNull(VlcPageBridge.parseEpisodeResolution("https://[::1]:443/a?b=1"));
    }

    @Test public void 换线保留进度且刷新不能重复尝试坏线路() {
        VlcSession s = new VlcSession();
        long now = System.currentTimeMillis();
        String[] lines = {"main", "a", "a", "b"};
        s.accept(2, "main", lines, now);
        s.progress(2, 1080000);
        assertEquals("a", s.failOver(2));
        s.progress(2, -1);
        assertEquals("b", s.failOver(2));
        assertNull(s.failOver(2));
        assertEquals(true, s.requestRefresh(2));
        assertEquals(false, s.accept(2, "main", lines, now));
        assertEquals(true, s.accept(2, "a", new String[]{"b", "fresh"}, now));
        assertEquals("fresh", s.urlOf(2));
        assertEquals(1080000, s.resume(2, 0));
        assertEquals(0, s.resume(3, 0));
        assertNull(s.failOver(2));
        assertEquals(false, s.requestRefresh(2));
        s.reset();
        assertEquals(0, s.resume(2, 0));
        assertEquals(true, s.accept(2, "main", lines, now));
    }

    @Test public void 过期地址不可回灌() {
        assertEquals(false, VlcSession.expired(1, 120000));
        assertEquals(true, VlcSession.expired(1, 120001));
        assertEquals(true, VlcSession.expired(100, 99));
        VlcSession s = new VlcSession();
        assertEquals(false, s.accept(1, "stale", new String[0], System.currentTimeMillis() - 120000));
        assertNull(s.reusableUrl(1));
    }
}
