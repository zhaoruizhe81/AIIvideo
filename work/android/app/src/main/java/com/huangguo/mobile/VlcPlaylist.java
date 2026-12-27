package com.huangguo.mobile;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/** 一次启动对应一份列表。单集保留原始集号，多集使用实际集号，跨视频列表每条从第 1 集开始。 */
final class VlcPlaylist {
    private final JSONObject payload;
    private final List<FeedItem> feedList = new ArrayList<>();
    private final int[] eps;
    final boolean feedMode, feedListMode;
    final int initialPosition;
    final String listToken;
    private boolean hasMore;
    private boolean pending;

    VlcPlaylist(JSONObject payload) {
        this.payload = payload;
        int shape = classifyShape(payload);
        feedMode = shape != SHAPE_SINGLE;
        feedListMode = shape == SHAPE_FEED_LIST;
        listToken = payload.optString("listToken", "");
        hasMore = feedListMode && payload.optBoolean("hasMore", false);
        if (feedListMode) append(feedList, payload.optJSONArray("feedList"));
        org.json.JSONArray raw = payload.optJSONArray("eps");
        eps = new int[shape == SHAPE_SERIES ? raw.length() : 0];
        for (int i = 0; i < eps.length; i++) eps[i] = raw.optInt(i, i + 1);
        initialPosition = clampIndex(payload.optInt("index", 0), pageCount());
    }

    boolean beginMore(int position) {
        if (!hasMore || pending || position < pageCount() - 2) return false;
        pending = true;
        return true;
    }

    int finishMore(String json) {
        pending = false;
        if (json == null || json.isEmpty()) return 0;
        try {
            JSONObject obj = new JSONObject(json);
            hasMore = obj.optBoolean("hasMore", false);
            return append(feedList, obj.optJSONArray("items"));
        } catch (org.json.JSONException invalid) {
            hasMore = false;
            return 0;
        }
    }

    private static final class FeedItem {
        final String id;
        final String title;
        final String cover;
        final String source;
        FeedItem(String id, String title, String cover, String source) {
            this.id = id; this.title = title; this.cover = cover; this.source = source;
        }
    }

    static final int SHAPE_SINGLE = 0;
    static final int SHAPE_SERIES = 1;
    static final int SHAPE_FEED_LIST = 2;

    /**
     * 三形态判定（互斥）：feedList 非空 → FEED_LIST；否则 eps.length&gt;1 → SERIES；否则 SINGLE。
     *
     * <p>纯函数：只看 payload 里 feedList / eps 的形状，不碰任何状态，单测直接钉。
     */
    static int classifyShape(org.json.JSONObject payload) {
        if (payload == null) return SHAPE_SINGLE;
        org.json.JSONArray list = payload.optJSONArray("feedList");
        if (list != null) {
            // 至少要有一个带 id 的条目才算 FEED_LIST —— 全是脏数据的数组当没有。
            for (int i = 0; i < list.length(); i++) {
                org.json.JSONObject one = list.optJSONObject(i);
                if (one != null && one.optString("id", "").trim().length() > 0) return SHAPE_FEED_LIST;
            }
        }
        org.json.JSONArray epsRaw = payload.optJSONArray("eps");
        if (epsRaw != null && epsRaw.length() > 1) return SHAPE_SERIES;
        return SHAPE_SINGLE;
    }

    /** index 越界钳制到 [0, count-1]；count&lt;=0 返回 0。纯函数。 */
    static int clampIndex(int index, int count) {
        if (count <= 0) return 0;
        if (index < 0) return 0;
        if (index >= count) return count - 1;
        return index;
    }

    /** 总页数。 */
    int pageCount() {
        return feedListMode ? feedList.size() : eps.length;
    }

    /** 这一页对应的视频 id。 */
    String pageVideoId(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).id : "";
        }
        return payload.optString("id", "");
    }

    /** 这一页播放的集号。FEED_LIST 恒为第 1 集。 */
    int pageEpisode(int pos) {
        if (!feedMode) return payload.optInt("episode", 1);
        if (feedListMode) return 1;
        return (pos >= 0 && pos < eps.length) ? eps[pos] : 1;
    }

    /** 这一页标题。 */
    String pageTitle(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).title : "";
        }
        return payload.optString("title", "");
    }

    /** 这一页封面。 */
    String pageCover(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).cover : "";
        }
        return payload.optString("cover", "");
    }

    /** 这一页的源身份（观影历史按源隔离）。 */
    String pageSource(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).source : "";
        }
        return payload.optString("source", "");
    }

    /** 日志用的一页标签：FEED_LIST「视频 id=…」，SERIES「第N集」。 */
    String pageLabel(int pos) {
        if (feedListMode) return "视频 id=" + pageVideoId(pos);
        return "第 " + pageEpisode(pos) + " 集";
    }

    private static int append(List<FeedItem> target, org.json.JSONArray items) {
        if (target == null) return 0;
        if (items == null) return 0;
        int before = target.size();
        for (int i = 0; i < items.length(); i++) {
            org.json.JSONObject one = items.optJSONObject(i);
            if (one == null) continue;
            String id = one.optString("id", "").trim();
            if (id.length() == 0) continue;
            target.add(new FeedItem(id, one.optString("title", ""),
                    one.optString("cover", ""), one.optString("source", "")));
        }
        return target.size() - before;
    }
}
