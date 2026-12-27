package com.huangguo.mobile;

import android.util.Log;

import org.json.JSONObject;

import java.util.Iterator;

/** 宿主回填的页面只对当前调用可见。 */
final class SpiderCannedPages {
    private SpiderCannedPages() {}

    private static final String TAG = "HG.Spider";

    static JSONObject fromArgs(JSONObject args) {
        JSONObject cannedPages = args == null ? null : args.optJSONObject(SpiderRuntime.ARG_SHIELD_PAGES);
        if (cannedPages != null) {
            // 单页超限的不缓存：Session.cannedPages 里的正文会被当成那份地址的
            // 真实响应喂给解析器。主进程 SpiderClient 已按上限瘦身过一次，这里
            // 再拦一道，挡住绕过 SpiderClient 直接进运行时的调用。
            cannedPages = filterCannedPages(cannedPages);
        }
        if (cannedPages != null && cannedPages.length() > 0) {
            Log.i(TAG, "本次调用带过盾回填：" + cannedPages.length() + " 页，共 "
                    + describeCanned(cannedPages));
        }
        return cannedPages;
    }

    /**
     * 在会话的回填表里找这份地址对应的正文，找到就返回，找不到给 null。
     *
     * <p>严格相等最安全，但源不一定逐字复用同一个地址：主进程过盾用的是被挡的那次
     * 请求地址，spider 回填后再请求时可能带上/去掉尾斜杠、换成别的路径参数。所以
     * 同一主机下再放宽一档「路径前缀一致」，其余一律不吃 —— 把别的页面的正文
     * 当成本页喂给解析器，比超时更难查。
     */
    static String find(JSONObject pages, String url) {
        if (pages == null || pages.length() == 0) return null;
        final String exact = pages.optString(url, "");
        if (exact.length() > 0) return exact;
        final String host = SpiderNetRequest.hostOf(url);
        final String path = pathOf(url);
        final Iterator<String> it = pages.keys();
        while (it.hasNext()) {
            final String canned = it.next();
            if (!host.equals(SpiderNetRequest.hostOf(canned))) continue;
            final String a = pathOf(canned);
            if (a.length() > 1 && path.length() > 1 && (a.startsWith(path) || path.startsWith(a))) {
                final String body = pages.optString(canned, "");
                if (body.length() > 0) return body;
            }
        }
        return null;
    }

    /** 日志用：把回填表压成「地址(字节数), …」。 */
    private static String describeCanned(JSONObject pages) {
        final StringBuilder sb = new StringBuilder();
        final Iterator<String> it = pages.keys();
        while (it.hasNext()) {
            final String url = it.next();
            if (sb.length() > 0) sb.append(", ");
            sb.append(SpiderNetRequest.hostOf(url)).append('(').append(pages.optString(url, "").length()).append(')');
        }
        return sb.toString();
    }

    /** 回填表的单页上限（字符数）。与 SpiderClient 的请求侧同值：进会话前最后一道闸。 */
    private static final int MAX_CANNED_PAGE_CHARS = 512 * 1024;

    /** 把超限的页从回填表里剔掉，返回一张新表；原表不动。 */
    private static JSONObject filterCannedPages(JSONObject pages) {
        final JSONObject out = new JSONObject();
        final Iterator<String> it = pages.keys();
        while (it.hasNext()) {
            final String url = it.next();
            final String body = pages.optString(url, "");
            if (body.length() > MAX_CANNED_PAGE_CHARS) {
                Log.w(TAG, "过盾回填页太大，不缓存（" + body.length() + " > "
                        + MAX_CANNED_PAGE_CHARS + " 字符）");
                continue;
            }
            try {
                out.put(url, body);
            } catch (Throwable ignored) {
                // put 只在 key 为 null 时抛，url 来自 keys() 不可能；真抛了少缓存一页而已。
            }
        }
        return out;
    }

    /** 只取 path，取不到给 "/"（回填比对用，见 {@link #find}）。 */
    private static String pathOf(String url) {
        try {
            String p = new java.net.URI(url).getRawPath();
            return p == null || p.length() == 0 ? "/" : p;
        } catch (Throwable e) {
            return "/";
        }
    }
}
