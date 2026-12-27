package com.huangguo.mobile;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

/** 后台线程读文档。投递后才在主线程取当前 WebView，避免持有已销毁的实例。 */
interface SiteFetchDocument {
    void load(String url);
    String eval(String js) throws Exception;
    default void pause(long millis) throws Exception { Thread.sleep(millis); }

    static SiteFetchDocument forWebView(SiteFetchView channel, long timeoutSeconds, String timeoutError) {
        return new SiteFetchDocument() {
            @Override public void pause(long millis) throws Exception { channel.pause(millis); }

            @Override public void load(String url) {
                if (channel.isClosed()) return;
                onMain(() -> {
                    WebView view = channel.current();
                    if (view != null) view.loadUrl(url);
                });
            }

            @Override public String eval(String js) throws Exception {
                String value = channel.awaitMain(timeoutSeconds, result -> {
                    WebView view = channel.current();
                    if (view == null) throw new IllegalStateException("站点 WebView 不可用。");
                    view.evaluateJavascript(js, raw -> {
                        if (channel.current() == view) result.complete(raw == null ? "" : raw);
                    });
                });
                if (value != null) return unquote(value);
                if (timeoutError != null) throw new IllegalStateException(timeoutError);
                return "";
            }
        };
    }

    static void onMain(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }

    /**
     * 把 {@code evaluateJavascript} 的返回值还原成 JS 里那个字符串。
     *
     * <p>2026-10-19 深夜真机查到的真凶：这个回调给的**不是裸字符串，是 JSON 序列化
     * 过的字符串**。原来只把最外层的一对引号剥掉（`"1"` → `1` 那种小返回够用），
     * 但 `outerHTML` 走同一条路就全毁了 —— HTML 里的 `<` 被写成 `\u003C`、引号写成
     * `\"`，于是「抓到的页面」里一个 `<div class="thumbnail"` 都不存在，
     * 症状是：日志写「抓到页面 184959 字节」，spider 报「没解析到卡片」，
     * 而卡片计数是 0、链接计数也是 0（真实页面有几十个 <a href>）。
     * 用 JSONTokener 整体解一遍，转义、\\u 序列、换行都跟着还原。
     */
    static String unquote(String v) {
        if (v == null) return "";
        final String t = v.trim();
        if (t.length() == 0) return "";
        try {
            final Object o = new org.json.JSONTokener(t).nextValue();
            if (o instanceof String) return (String) o;
            if (o == null || o == org.json.JSONObject.NULL) return "";
            return String.valueOf(o);          // 数字/布尔（rare，但别丢）
        } catch (Throwable ignored) {
            // 解不出来就原样返回：至少不比原来更差。
            if (t.length() >= 2 && t.charAt(0) == '"' && t.charAt(t.length() - 1) == '"') {
                return t.substring(1, t.length() - 1);
            }
            return t;
        }
    }

    /** JS 字符串字面量。id 和 base64 都只含安全字符，但仍然统一走这里。 */
    static String quote(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
