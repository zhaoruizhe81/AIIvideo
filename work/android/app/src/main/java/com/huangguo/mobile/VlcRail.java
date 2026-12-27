package com.huangguo.mobile;

import android.os.Handler;
import java.util.Map;
import org.json.JSONObject;

/** 刷视频右栏。缓存和请求令牌只在主线程访问，工作线程只负责读取和解码。 */
final class VlcRail {
    private final VlcControlsView controls;
    private final Handler ui;
    private final VlcPageBridge bridge;
    private String currentId = "";
    private boolean closed;

    VlcRail(VlcControlsView controls, Handler ui, VlcPageBridge bridge) {
        this.controls = controls;
        this.ui = ui;
        this.bridge = bridge;
    }

    void close() {
        closed = true;
        railRequests.clear();
        coverCache.clear();
    }

    void bind(String id) {
        currentId = id;
        for (RailMark mark : RailMark.values()) {
            controls.setRailMark(mark, false, false);
            requestMark(mark, false);
        }
        refreshRailCover();
    }

    private final java.util.LinkedHashMap<String, android.graphics.Bitmap> coverCache =
            new java.util.LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, android.graphics.Bitmap> e) {
                    return size() > 120;
                }
            };
    /** 某条封面正在后台取：去重，避免连续 activate 同条重复反射。 */
    private final java.util.Set<String> coverLoading = new java.util.HashSet<String>();
    enum RailMark {
        LIKE("Like"), BOOKMARK("Bookmark");

        final String name;
        RailMark(String name) { this.name = name; }

        String script(String id, boolean toggle) {
            String action = toggle ? "Toggle" + name : name + "State";
            return "(function(id){var on=window.__hgFeed" + action + "(id);"
                    + "return [!!on,!!window.__hgFeed" + name + "Ready(id)];})(" + JSONObject.quote(id) + ")";
        }
    }

    // 主线程按操作分别淘汰旧请求，点赞不会中断收藏的回读。换片再刷回来也要丢弃旧回调。
    private final java.util.EnumMap<RailMark, Object> railRequests = new java.util.EnumMap<>(RailMark.class);

    void requestMark(RailMark mark, boolean toggle) {
        Object token = new Object();
        railRequests.put(mark, token);
        requestMark(mark, toggle, token, currentId, 0);
    }

    private boolean currentMark(RailMark mark, Object token, String id) {
        return railRequests.get(mark) == token && !closed
                && id != null && !id.isEmpty() && id.equals(currentId);
    }

    private void requestMark(RailMark mark, boolean toggle, Object token, String id, int attempt) {
        MainActivity host = MainActivity.host;
        if (host == null || !currentMark(mark, token, id)) return;
        host.evaluatePlayerScript(mark.script(id, toggle), raw -> {
            if (!currentMark(mark, token, id) || raw == null || "null".equals(raw)) return;
            try {
                org.json.JSONArray result = new org.json.JSONArray(raw);
                controls.setRailMark(mark, result.getBoolean(0), toggle);
                if (markNeedsReread(result.getBoolean(1), attempt)) {
                    // 仅复读，绝不重复触发写入。等待覆盖默认的 45 秒桥超时。
                    ui.postDelayed(() -> requestMark(mark, false, token, id, attempt + 1),
                            Math.min(2000, 100 << Math.min(attempt, 5)));
                }
            } catch (org.json.JSONException e) {
                android.util.Log.w("HG.Vlc", mark + " 回调格式错误", e);
            }
        });
    }

    private void refreshRailCover() {
        String id = currentId;
        android.graphics.Bitmap cached = coverCache.get(id);
        if (cached != null && !cached.isRecycled()) {
            controls.setRailCover(cached);
            return;
        }
        controls.setRailCover(null);
        if (id.isEmpty() || !coverLoading.add(id)) return;
        new Thread(() -> {
            android.graphics.Bitmap bmp = readCover(id);
            ui.post(() -> {
                if (closed) return;
                coverLoading.remove(id);
                if (bmp != null) coverCache.put(id, bmp);
                if (id.equals(currentId)) controls.setRailCover(bmp);
            });
        }, "vlc-feed-cover").start();
    }

    private android.graphics.Bitmap readCover(String id) {
        android.graphics.Bitmap bmp = decodeCoverData(readCoverData(id));
        if (bmp != null) return bmp;
        String ready = bridge.askPageOnce("(function(){try{var f=window.__hgFeedCoverReady;"
                + "return (typeof f==='function')?String(!!f(" + JSONObject.quote(id) + ")):'true';"
                + "}catch(e){return 'true';}})()");
        if (parseBool(ready, true)) return null;
        try { Thread.sleep(300); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return decodeCoverData(readCoverData(id));
    }

    /** 读取 window.__hgFeedCoverData(id)，失败时返回空字符串。 */
    private String readCoverData(String id) {
        return bridge.askPageOnce("(function(){try{var f=window.__hgFeedCoverData;"
                + "return (typeof f==='function')?(String(f(" + JSONObject.quote(id) + ")||'')):'';"
                + "}catch(e){return '';}})()");
    }

    /**
     * 把前端给的 data URL / 裸 base64 解成 Bitmap。空串/解不出返回 null（调用方兜纯色圆）。
     * 包内可见：单测可直接喂脏数据验证不崩、以及 base64 载荷截取。
     */
    static android.graphics.Bitmap decodeCoverData(String data) {
        try {
            String b64 = base64PayloadOf(data);
            if (b64 == null || b64.length() == 0) return null;
            byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return null;
            return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 从 'data:image/jpeg;base64,XXXX' 里截出 base64 载荷；也兼容裸 base64（无逗号前缀）。
     * 纯函数，单测钉。空/无载荷返回 null。
     */
    static String base64PayloadOf(String data) {
        if (data == null) return null;
        String s = data.trim();
        if (s.length() == 0) return null;
        int comma = s.indexOf(',');
        if (s.regionMatches(true, 0, "data:", 0, 5)) {
            // data URL：取第一个逗号之后的载荷；没有逗号视为无效。
            if (comma < 0) return null;
            return s.substring(comma + 1);
        }
        return s;   // 裸 base64
    }

    /**
     * 解析前端返回的布尔字符串：'true'/'false'（原始 true/false 也行），其余取 fallback。
     * 纯函数，单测直接钉。
     */
    static boolean parseBool(String raw, boolean fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if ("true".equalsIgnoreCase(s)) return true;
        if ("false".equalsIgnoreCase(s)) return false;
        return fallback;
    }

    static boolean markNeedsReread(boolean ready, int attempt) {
        return !ready && attempt < 27;
    }
}
