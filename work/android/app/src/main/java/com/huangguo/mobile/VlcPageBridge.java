package com.huangguo.mobile;

import android.os.Handler;
import com.huangguo.mobile.VlcPlaylist.MorePage;
import com.huangguo.mobile.VlcPlaylist.MoreRequest;
import java.util.ArrayList;
import java.util.function.BiFunction;
import org.json.JSONObject;

/** 当前播放会话与主页面之间的异步交接。等待 WebView 回包只能在工作线程进行。 */
final class VlcPageBridge {
    private final Handler ui;
    private volatile boolean closed;
    VlcPageBridge(Handler ui) { this.ui = ui; }
    void close() { closed = true; }

    private static final String[] NO_ALTS = new String[0];
    /** 单集和多集起播共用一次线路装载。换线时只推进游标，避免再次读入坏地址。 */
    static void seedEpisode(VlcSession session, int pos, JSONObject payload) {
        String seed = payload.optString("url", "");
        if (OfflinePlayback.isUrl(seed)) session.accept(pos, seed, NO_ALTS, 0);
        else if (isHttpUrl(seed)) session.accept(pos, seed, payloadAlts(payload),
                payload.optLong("at", System.currentTimeMillis()));
    }
    private static String[] payloadAlts(JSONObject payload) {
        org.json.JSONArray raw = payload.optJSONArray("alts");
        if (raw == null || raw.length() == 0) return NO_ALTS;
        ArrayList<String> out = new ArrayList<String>();
        for (int i = 0; i < raw.length(); i++) {
            String line = raw.optString(i, "");
            if (isHttpUrl(line)) out.add(line);
        }
        return out.isEmpty() ? NO_ALTS : out.toArray(new String[0]);
    }

    EpisodeResolution resolveViaJs(String videoId, int ep) {
        // 页面那个口子是同步的：有缓存当场给，没有就回去发起解析、返回空串。
        // 所以这里轮询——当前集一般第一击就中（网页播放器刚播过它），
        // 预取的邻集要等页面解析完，AGE 那条 wasm 线路最慢十几秒。
        // 等待页面回调的时间也计入解析总时限。
        //
        // 页面钩子本身负责缓存/TTL，这里不再维护第二份 id:ep 表或 Promise 垫片，
        // 每次直接问它：拿到对象就 JSON.stringify 成字符串交给 Java 解析器；
        // 旧版直接返回 URL 字符串的也原样透传。
        final String idLit = JSONObject.quote(videoId == null ? "" : videoId);
        final String script =
                "(function(){"
                + "try{"
                + "var v = window.__hgNativeEpisode && window.__hgNativeEpisode(" + idLit + "," + ep + ");"
                + "if (!v) return '';"
                + "return typeof v === 'string' ? v : JSON.stringify(v);"
                + "}catch(e){return '';}"
                + "})()";
        long until = android.os.SystemClock.elapsedRealtime() + CatalogBudget.PLAYBACK_MS;
        long left;
        while (!closed && !Thread.currentThread().isInterrupted()
                && (left = until - android.os.SystemClock.elapsedRealtime()) > 0) {
            EpisodeResolution parsed = parseEpisodeResolution(askPageOnce(script, Math.min(left, 5000)));
            if (parsed != null) return parsed;
            left = until - android.os.SystemClock.elapsedRealtime();
            if (left <= 0) break;
            try { Thread.sleep(Math.min(500, left)); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return closed || Thread.currentThread().isInterrupted() ? null : PARSE_TIMEOUT;
    }

    private static final EpisodeResolution PARSE_TIMEOUT = new EpisodeResolution("", null, 0);
    private static final EpisodeResolution PARSE_PROXY = new EpisodeResolution("", null, 0);
    private static final EpisodeResolution PARSE_FAILED = new EpisodeResolution("", null, 0);

    static String resolutionError(int number, EpisodeResolution result) {
        if (result == PARSE_PROXY) return "系统代理连接失败，请检查代理设置后重试。";
        return "第 " + number + " 集" + (result == PARSE_TIMEOUT ? CatalogBudget.PLAYBACK_TIMEOUT : "取不到播放地址")
                + "，滑到别的集再回来试试";
    }

    /** 一集解析结果：主地址 + 备选线路（可能为空表）。包内可见供单测直接构造/断言。 */
    static final class EpisodeResolution {
        final String url;
        final String[] alts;
        final long at;

        EpisodeResolution(String url, String[] alts, long at) {
            this.at = at;
            this.url = url == null ? "" : url;
            this.alts = alts == null ? NO_ALTS : alts;
        }
    }

    /**
     * 解析 {@link #resolveViaJs} 从页面拿回来的字符串。
     *
     * <p>新契约是 {@code {"url":"...","alts":["..."]}} 的 JSON 文本；旧契约是裸 URL
     * 字符串，照样收下（备选为空表）。离线编号只作主地址，不和网络线路混用。
     * 空串/坏 JSON/缺 url 一律返回 null，交给轮询继续等。
     */
    static EpisodeResolution parseEpisodeResolution(String raw) {
        if (raw == null) return null;
        if (OfflinePlayback.isUrl(raw)) return new EpisodeResolution(raw, NO_ALTS, 0);
        String text = raw.trim();
        if (text.length() == 0) return null;
        if (text.charAt(0) == '"') {
            // 防御：若调用方没先解开 JSON 字符串字面量，这里补解一层。
            try {
                Object value = new org.json.JSONTokener(text).nextValue();
                if (!(value instanceof String)) return null;
                if (OfflinePlayback.isUrl((String) value)) return new EpisodeResolution((String) value, NO_ALTS, 0);
                text = ((String) value).trim();
                if (text.length() == 0) return null;
            } catch (org.json.JSONException e) {
                return null;
            }
        }
        if (text.charAt(0) == '{') {
            try {
                JSONObject obj = new JSONObject(text);
                if ("timeout".equals(obj.optString("error"))) return PARSE_TIMEOUT;
                if ("proxy".equals(obj.optString("error"))) return PARSE_PROXY;
                if ("failed".equals(obj.optString("error"))) return PARSE_FAILED;
                Object urlValue = obj.opt("url");
                if (!(urlValue instanceof String)) return null;
                String url = (String) urlValue;
                if (OfflinePlayback.isUrl(url)) return new EpisodeResolution(url, NO_ALTS, 0);
                if (!isHttpUrl(url)) return null;
                ArrayList<String> alts = new ArrayList<String>();
                Object altsValue = obj.opt("alts");
                if (altsValue instanceof org.json.JSONArray) {
                    org.json.JSONArray arr = (org.json.JSONArray) altsValue;
                    for (int i = 0; i < arr.length(); i++) {
                        Object lineValue = arr.opt(i);
                        if (!(lineValue instanceof String)) continue;
                        String line = (String) lineValue;
                        // 备选在保存前就剔掉主地址与非法项；数组此后固定不变，
                        // 换线游标不会因筛选而错位。
                        if (!isHttpUrl(line) || line.equals(url)) continue;
                        alts.add(line);
                    }
                }
                return new EpisodeResolution(url, alts.toArray(new String[0]), obj.optLong("at", System.currentTimeMillis()));
            } catch (org.json.JSONException e) {
                return null;
            }
        }
        // 旧契约：裸 http(s) URL 字符串。
        if (!isHttpUrl(text)) return null;
        return new EpisodeResolution(text, NO_ALTS, System.currentTimeMillis());
    }

    /** 只接受 http(s) 绝对地址；纯函数，包内可见供单测。 */
    static boolean isHttpUrl(String url) {
        if (url == null || url.indexOf('\\') >= 0) return false;
        int start = url.regionMatches(true, 0, "https://", 0, 8) ? 8
                : url.regionMatches(true, 0, "http://", 0, 7) ? 7 : -1;
        if (start < 0 || start >= url.length() || "/\\?#".indexOf(url.charAt(start)) >= 0) return false;
        for (int i = start; i < url.length(); i++) {
            if (Character.isWhitespace(url.charAt(i)) || Character.isISOControl(url.charAt(i))) return false;
        }
        return okhttp3.HttpUrl.parse(url) != null;
    }

    /** 在页面里跑一段同步脚本，拿回字符串（没有/失败都是空串）。 */
    String askPageOnce(final String script) {
        return askPageOnce(script, 5000);
    }

    private String askPageOnce(final String script, long waitMs) {
        try {
            MainActivity host = MainActivity.host;
            if (closed || host == null) return "";
            // 等待方可能已超时。迟到的回调也必须立即释放主线程。
            java.util.concurrent.CompletableFuture<String> reply = new java.util.concurrent.CompletableFuture<>();
            ui.post(() -> {
                try {
                    if (closed) reply.complete("");
                    else host.evaluatePlayerScript(script, reply::complete);
                } catch (RuntimeException e) {
                    reply.completeExceptionally(e);
                }
            });
            String raw = reply.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (raw == null || raw.length() < 2) return "";
            Object value = new org.json.JSONTokener(raw.trim()).nextValue();
            return value instanceof String ? (String) value : "";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Throwable e) {
            android.util.Log.w("HG.Vlc", "读取页面数据失败", e);
            return "";
        }
    }
    void requestMore(VlcPlaylist list, int pos, java.util.function.BiConsumer<Integer,Integer> inserted) {
        if (closed || !list.beginMore(pos)) return;
        MoreRequest request = list.moreRequest();
        new Thread(() -> {
            MorePage result = pollMore(request, (script, wait) -> closed ? "stale" : askPageOnce(script, wait));
            ui.post(() -> {
                if (closed || list.moreRequest() != request) return;
                inserted.accept(request.from, list.finishMore(request, result));
            });
        }, "vlc-feed-more").start();
    }

    static MorePage pollMore(MoreRequest request, BiFunction<String, Long, String> ask) {
        String args = request.arguments();
        String read = "(function(){try{var v=window.__hgNativeFeedMore(" + args + ");"
                + "return v===''?'pending':JSON.stringify(v);}catch(e){return 'stale';}})()";
        String ack = "(function(){try{return window.__hgNativeFeedAck(" + args + ")===true?'ok':'stale';}"
                + "catch(e){return 'stale';}})()";
        // 最多三次目录请求，桥调用耗时也计入等待上限。页面明确失败时无需等到超时。
        long until = System.nanoTime() / 1_000_000 + 3L * CatalogBudget.TOTAL_MS + 1000;
        long left;
        int misses = 0;
        while (!Thread.currentThread().isInterrupted() && (left = until - System.nanoTime() / 1_000_000) > 0) {
            String raw = ask.apply(read, Math.min(1500L, left));
            if (raw.isEmpty()) {
                if (++misses >= 3) return null;
            } else if ("pending".equals(raw)) {
                misses = 0;
            } else {
                MorePage page = request.read(raw);
                if (page == null || page == MorePage.FAILED) return page;
                // 确认丢失时重复确认，只有页面提交成功才让适配器看到已接收的条目。
                for (int i = 0; i < 3 && !Thread.currentThread().isInterrupted(); i++) {
                    String result = ask.apply(ack, 1500L);
                    if (!result.isEmpty()) return "ok".equals(result) ? page : null;
                }
                return null;
            }
            try { Thread.sleep(250); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }

    void openDetail(String id, int episode, long position, boolean paused, String generation, Runnable leave) {
        if (id == null || id.isEmpty()) return;
        new Thread(() -> {
            String result = askPageOnce("(function(){try{var f=window.hgFeedOpenDetail;"
                    + "if(typeof f==='function' && f(" + JSONObject.quote(id) + "," + episode + ","
                    + position + "," + paused + "," + JSONObject.quote(generation)
                    + ")===true)return 'ok';}catch(e){}return '';})()");
            if ("ok".equals(result)) ui.post(() -> { if (!closed) leave.run(); });
        }, "vlc-open-detail").start();
    }

    void forgetEpisode(String id, int episode) {
        MainActivity host = MainActivity.host;
        if (host != null) host.evaluatePlayerScript("window.__hgForgetEpisode && window.__hgForgetEpisode("
                + JSONObject.quote(id) + "," + episode + ")", ignored -> {});
    }
}
