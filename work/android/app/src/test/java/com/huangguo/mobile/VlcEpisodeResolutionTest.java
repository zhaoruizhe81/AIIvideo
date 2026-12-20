package com.huangguo.mobile;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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

    /** 新契约：对象解析出主地址与备选列表（非字符串/非 http(s)/主地址自身都被剔除）。 */
    @Test public void 解析对象结果并剔除主地址与无效备选() {
        VlcPlayerActivity.EpisodeResolution r = VlcPlayerActivity.parseEpisodeResolution(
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
        VlcPlayerActivity.EpisodeResolution r = VlcPlayerActivity.parseEpisodeResolution("https://cdn/legacy.m3u8");
        assertNotNull(r);
        assertEquals("https://cdn/legacy.m3u8", r.url);
        assertArrayEquals(new String[0], r.alts);
        assertNotNull(VlcPlayerActivity.parseEpisodeResolution("http://cdn/legacy.m3u8"));
    }

    /** 防御：JSON 字符串字面量包着的对象也能解开。 */
    @Test public void 解析带引号的对象文本() {
        String inner = "{\"url\":\"https://cdn/a.m3u8\",\"alts\":[\"https://cdn/b.m3u8\"]}";
        VlcPlayerActivity.EpisodeResolution r =
                VlcPlayerActivity.parseEpisodeResolution(org.json.JSONObject.quote(inner));
        assertNotNull(r);
        assertEquals("https://cdn/a.m3u8", r.url);
        assertArrayEquals(new String[] {"https://cdn/b.m3u8"}, r.alts);
    }

    /** 空串、空白、坏 JSON、非字符串/非 http(s) 地址都返回 null，让调用方继续轮询。 */
    @Test public void 无效结果返回null() {
        assertNull(VlcPlayerActivity.parseEpisodeResolution(null));
        assertNull(VlcPlayerActivity.parseEpisodeResolution(""));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("   "));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("not-json"));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("ftp://cdn/nope.m3u8"));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("{\"url\":\"\",\"alts\":[\"https://cdn/a\"]}"));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("{\"url\":123}"));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("{\"url\":[\"https://cdn/a\"]}"));
        assertNull(VlcPlayerActivity.parseEpisodeResolution("{bad json"));
    }

    /** 非首集没有 payload 备选时，解析回来的备选必须生效（本次 bug 的核心）。 */
    @Test public void 非首集解析备选优先且不回落初始表() {
        String[] fetched = new String[] {"https://cdn/ep2-a1", "https://cdn/ep2-a2"};
        String[] seed = new String[] {"https://cdn/ep1-only"};
        String[] chosen = VlcPlayerActivity.selectAlts(fetched, false, seed);
        assertArrayEquals(fetched, chosen);
        assertArrayEquals(new String[0], VlcPlayerActivity.selectAlts(null, false, seed));
    }

    /** 起播集没有解析结果时回落到 payload 初始备选；解析结果存在时以解析结果为准。 */
    @Test public void 首集回落初始备选但解析结果覆盖它() {
        String[] seed = new String[] {"https://cdn/ep1-a"};
        assertArrayEquals(seed, VlcPlayerActivity.selectAlts(null, true, seed));
        String[] fetched = new String[] {"https://cdn/ep1-new"};
        assertArrayEquals(fetched, VlcPlayerActivity.selectAlts(fetched, true, seed));
    }

    /** 端到端纯逻辑：第 2 集结果入库 → 取备选 → 换线游标推进 → 地址更新。 */
    @Test public void 第二集换线链路可复现() {
        VlcSession session = new VlcSession();
        int pos = 1;
        VlcPlayerActivity.EpisodeResolution r = VlcPlayerActivity.parseEpisodeResolution(
                "{\"url\":\"https://cdn/ep2-main\",\"alts\":[\"https://cdn/ep2-a1\"]}");
        assertNotNull(r);
        session.rememberUrl(pos, r.url);
        session.rememberAlts(pos, r.alts);

        String[] alts = VlcPlayerActivity.selectAlts(session.altsOf(pos), false, null);
        int next = session.takeNextAlt(pos, alts.length);
        assertEquals(0, next);
        session.rememberUrl(pos, alts[next]);

        assertEquals("https://cdn/ep2-a1", session.urlOf(pos));
        assertEquals(-1, session.takeNextAlt(pos, alts.length));
    }
}
