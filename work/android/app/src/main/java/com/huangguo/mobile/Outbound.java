package com.huangguo.mobile;

import java.util.Iterator;
import java.net.URL;
import org.json.JSONObject;
import okhttp3.Request;

/** 接口、封面和播放中继共用源请求头模板。 */
final class Outbound {

    private Outbound() {
    }

    /**
     * 把源声明的 headers 模板落到请求上。
     *
     * <p>规则（逐条都有真机代价，别简化）：
     *
     * <ul>
     *   <li>{@code {origin}} 换成<b>源自己</b>的域名，不是目标 URL 的域名 ——
     *       取封面时目标是图床，发图床的 Referer 会被防盗链 403；</li>
     *   <li>源没声明 origin（spider 源就是这样，站点域写在 js 里）时退回目标 URL 的 origin；</li>
     *   <li>换完是空串、或者光一个 {@code /} 的头<b>不发</b> —— 缺 Referer 是 200，
     *       发个错的反而 403。</li>
     * </ul>
     *
     * <p>调用方先设自己的头、再调这里：同名会被模板覆盖。源写的才是权威 ——
     * VLC 那个 {@code VLC/3.0.x} 的 UA 递到 CDN 面前一眼就被拒。
     *
     * @param profile 当前源；null 什么都不做（首启还没配源时就是 null）
     * @param url     目标地址，只用于 origin 缺失时的兜底
     */
    static void applyHeaders(Request.Builder builder, SiteProfile profile, String url) {
        if (builder == null || profile == null) return;
        try {
            JSONObject template = profile.object("headers");
            if (template == null) return;
            String siteOrigin = profile.origin == null ? "" : profile.origin.trim();
            String origin = siteOrigin.length() > 0 ? siteOrigin : originOf(url);
            Iterator<String> keys = template.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = template.optString(key, "");
                if (value == null || value.length() == 0) continue;
                String filled = value.replace("{origin}", origin);
                if (filled.length() == 0 || filled.equals("/")) continue;
                builder.header(key, filled);
            }
        } catch (Throwable e) {
            log("源请求头模板读取失败，按空头发送：" + e);
        }
    }

    /** 按请求实际使用的解析器提取主机名，解析失败返回空串。 */
    static String hostOf(String url) {
        if (url == null || url.length() == 0) return "";
        okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(url);
        if (parsed != null) return parsed.host();
        try {
            String host = new java.net.URI(url.trim()).getHost();
            return host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 协议 + 主机 + 端口，不带路径。
     *
     * <p>取不出返回<b>空串</b>，不是原样返回 —— 原样返回会让 {@code {origin}/}
     * 拼成一个垃圾 Referer 发出去，而 CDN 对错的 Referer 是直接 403 的；
     * 空串会走到「换完是空串就不发」那条，缺 Referer 反而放行。
     */
    static String originOf(String url) {
        try {
            URL parsed = new URL(url);
            String port = parsed.getPort() > 0 ? (":" + parsed.getPort()) : "";
            return parsed.getProtocol() + "://" + parsed.getHost() + port;
        } catch (Exception e) {
            return "";
        }
    }

    private static void log(String message) {
        android.util.Log.d("AIIvideo", "[outbound] " + message);
    }
}
