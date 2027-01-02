package com.huangguo.mobile;

import org.json.JSONObject;
import org.json.JSONArray;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.HashSet;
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
    private int nextPage, requestId = 1;
    private MoreRequest request;

    VlcPlaylist(JSONObject payload) {
        this.payload = payload;
        int shape = classifyShape(payload);
        feedMode = shape != SHAPE_SINGLE;
        feedListMode = shape == SHAPE_FEED_LIST;
        listToken = payload.optString("listToken", "");
        hasMore = feedListMode && payload.optBoolean("hasMore", false);
        nextPage = payload.optInt("nextPage", 0);
        if (feedListMode) append(feedList, payload.optJSONArray("feedList"));
        org.json.JSONArray raw = payload.optJSONArray("eps");
        eps = new int[shape == SHAPE_SERIES ? raw.length() : 0];
        for (int i = 0; i < eps.length; i++) eps[i] = raw.optInt(i, i + 1);
        initialPosition = clampIndex(payload.optInt("index", 0), pageCount());
    }

    boolean moreAvailable() { return hasMore; }

    boolean beginMore(int position) {
        if (!hasMore || pending || position < 0 || position >= pageCount() || position < pageCount() - 4) return false;
        // 桥超时后复用原请求号。只有明确失败或已确认的批次才能换号。
        if (request == null) request = new MoreRequest(listToken, payload.optString("feedGeneration", ""),
                requestId, pageCount(), nextPage);
        pending = true;
        return true;
    }

    MoreRequest moreRequest() { return request; }

    /** 工作线程只读本次请求，在确认前把整批转成原生条目，避免部分接收造成两端下标偏移。 */
    static final class MoreRequest {
        final String token, generation;
        final int id, from, page;

        MoreRequest(String token, String generation, int id, int from, int page) {
            this.token = token;
            this.generation = generation;
            this.id = id;
            this.from = from;
            this.page = page;
        }

        String arguments() {
            return JSONObject.quote(token) + "," + from + "," + JSONObject.quote(generation) + "," + id + "," + page;
        }

        MorePage read(String json) {
            if (json == null || json.isEmpty()) return null;
            try {
                JSONObject obj = new JSONObject(json);
                if (!token.equals(obj.opt("listToken")) || !generation.equals(obj.opt("generation"))
                        || obj.optInt("requestId", -1) != id || obj.optInt("fromIndex", -1) != from
                        || obj.optInt("page", -1) != page) return null;
                String status = obj.optString("status");
                if ("failed".equals(status)) return MorePage.FAILED;
                JSONArray items = obj.getJSONArray("items");
                boolean more = obj.getBoolean("hasMore");
                int next = more ? obj.getInt("nextPage") : 0;
                if (more && next <= page) return null;
                if (items.length() == 0) {
                    if (more || !"end".equals(status)) return null;
                } else if (!"added".equals(status)) return null;
                MorePage result = new MorePage(next);
                if (append(result.items, items) != items.length()) return null;
                return result;
            } catch (JSONException invalid) {
                return null;
            }
        }
    }

    static final class MorePage {
        static final MorePage FAILED = new MorePage(0);
        final int next;
        final List<FeedItem> items = new ArrayList<>();
        private MorePage(int next) { this.next = next; }
    }

    /** 只在主线程提交。null 表示桥未确认，同一批可重读，明确失败则从原页重新请求。 */
    int finishMore(MoreRequest current, MorePage result) {
        if (!pending || current != request) return -1;
        pending = false;
        if (result == null) return -1;
        request = null;
        requestId++;
        if (result == MorePage.FAILED) return -1;
        nextPage = result.next;
        hasMore = nextPage > 0;
        feedList.addAll(result.items);
        return result.items.size();
    }

    private static final class FeedItem {
        final String id;
        final String title;
        final String cover;
        final String source;
        final int episodeCount;
        FeedItem(String id, String title, String cover, String source, int episodeCount) {
            this.id = id; this.title = title; this.cover = cover; this.source = source;
            this.episodeCount = Math.max(0, episodeCount);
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
                if (one != null && !one.isNull("id") && !one.optString("id", "").trim().isEmpty()) return SHAPE_FEED_LIST;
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

    int pageEpisodeCount(int pos) {
        if (!feedListMode) return eps.length;
        return pos >= 0 && pos < feedList.size() ? feedList.get(pos).episodeCount : 0;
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
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            org.json.JSONObject one = items.optJSONObject(i);
            if (one == null) continue;
            String id = one.isNull("id") ? "" : one.optString("id", "").trim();
            if (id.length() == 0 || !seen.add(id)) continue;
            target.add(new FeedItem(id, one.optString("title", ""),
                    one.optString("cover", ""), one.optString("source", ""), one.optInt("episodeCount", 0)));
        }
        return target.size() - before;
    }
}
