package com.huangguo.mobile;

import android.os.Handler;
import android.widget.ImageView;
import org.json.JSONObject;

/** 刷视频右栏。缓存和请求令牌只在主线程访问，工作线程只负责读取和解码。 */
final class VlcRail {
    private final VlcControlsView controls;
    private final Handler ui;
    private final VlcFeedCovers covers;
    private String currentId = "";
    private boolean closed;

    VlcRail(VlcControlsView controls, Handler ui, VlcPageBridge bridge) {
        this.controls = controls;
        this.ui = ui;
        covers = new VlcFeedCovers(ui, controls.dp(48), controls::setRailCover, id -> {
            // 同一次脚本读取数据及就绪状态，避免两次请求间图片刚好就绪却被判作无图。
            return bridge.askPageOnce("(function(id){try{var data=window.__hgFeedCoverData(id);"
                    + "if(data)return String(data);"
                    + "if(!window.__hgFeedCoverReady(id))return '?';}catch(e){}return '';})("
                    + JSONObject.quote(id) + ")");
        });
    }

    void close() {
        closed = true;
        railRequests.clear();
        covers.close();
    }

    void bind(String id) {
        if (closed) return;
        currentId = id;
        covers.avatar(id);
        for (RailMark mark : RailMark.values()) {
            controls.setRailMark(mark, false, false);
            requestMark(mark, false);
        }
    }

    /** 仅负责图片绑定，封面与首帧的显隐由分页器管理。空 ID 解绑。 */
    void cover(String id, ImageView target) { covers.bind(id, target); }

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
