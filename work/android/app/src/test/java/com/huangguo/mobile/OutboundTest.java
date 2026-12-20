package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import okhttp3.Request;

public class OutboundTest {

    private static JSONObject config(String origin, JSONObject headers) throws Exception {
        JSONObject cover = new JSONObject()
                .put("mode", "plain")
                .put("transformation", "AES/CBC/PKCS5Padding")
                .put("allowedHosts", new JSONArray().put("example.com"));
        JSONObject config = new JSONObject()
                .put("origin", origin)
                .put("cover", cover);
        if (headers != null) config.put("headers", headers);
        return config;
    }

    private static SiteProfile profile(String origin, JSONObject headers) throws Exception {
        return new SiteProfile(new JSONObject(), config(origin, headers));
    }

    private static Request.Builder builder() {
        return new Request.Builder().url("https://cdn.example.net/a/b.ts");
    }

    @Test public void 旧源分流声明不影响源指纹和请求头() throws Exception {
        JSONObject config = config("https://site.example", new JSONObject().put("Referer", "{origin}/"));
        SiteProfile base = new SiteProfile(config, null);
        for (JSONArray hosts : new JSONArray[]{new JSONArray(), new JSONArray().put("cdn.example.net")}) {
            JSONObject old = new JSONObject().put("net", new JSONObject().put("proxy", hosts));
            SiteProfile loaded = new SiteProfile(config, old);
            assertEquals(base.fingerprint, loaded.fingerprint);
            Request.Builder b = builder();
            Outbound.applyHeaders(b, loaded, "https://cdn.example.net/a/b.ts");
            assertEquals("https://site.example/", b.build().header("Referer"));
        }
    }

    // ── 请求头模板 ─────────────────────────────────────────────────────

    /** {origin} 换成源自己声明的域名，不是目标 URL 的域名。 */
    @Test public void originTakesSiteNotTarget() throws Exception {
        JSONObject headers = new JSONObject().put("Referer", "{origin}/").put("User-Agent", "UA-1");
        Request.Builder b = builder();
        Outbound.applyHeaders(b, profile("https://site.example", headers), "https://cdn.example.net/a/b.ts");
        Request r = b.build();
        assertEquals("https://site.example/", r.header("Referer"));
        assertEquals("UA-1", r.header("User-Agent"));
    }

    /** 源没声明 origin（spider 源）时退回目标 URL 的 origin。 */
    @Test public void originFallsBackToTarget() throws Exception {
        JSONObject headers = new JSONObject().put("Referer", "{origin}/");
        Request.Builder b = builder();
        Outbound.applyHeaders(b, profile("", headers), "https://cdn.example.net/a/b.ts");
        assertEquals("https://cdn.example.net/", b.build().header("Referer"));
    }

    /**
     * 换完是空串或光一个 {@code /} 的头不发。
     * 缺 Referer 是 200，发个错的反而 403 —— 这条在 missav 的图床上量过。
     */
    @Test public void templateThatCollapsesIsDropped() throws Exception {
        JSONObject headers = new JSONObject().put("Referer", "/").put("X-Origin", "{origin}");
        Request.Builder b = builder();
        Outbound.applyHeaders(b, profile("", headers), "not-a-url");
        Request r = b.build();
        assertNull(r.header("Referer"));
        assertNull(r.header("X-Origin"));   // originOf 取不到 → 空串 → {origin} 也塌成空，不发
    }

    /** 没有源配置（首启还没装源）时什么都不做，不 NPE。 */
    @Test public void nullProfileIsNoop() {
        Request.Builder b = builder();
        Outbound.applyHeaders(b, null, "https://cdn.example.net/a/b.ts");
        assertNull(b.build().header("Referer"));
    }

    /** 调用方先设的头，被模板覆盖 —— 源写的才是权威。 */
    @Test public void templateOverridesCallerHeader() throws Exception {
        JSONObject headers = new JSONObject().put("User-Agent", "source-ua");
        Request.Builder b = builder().header("User-Agent", "VLC/3.0.21");
        Outbound.applyHeaders(b, profile("https://site.example", headers), "https://cdn.example.net/a/b.ts");
        assertEquals("source-ua", b.build().header("User-Agent"));
    }
}
