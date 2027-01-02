package com.huangguo.mobile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 一次播放会话的线路、换线游标和续播现场。
 *
 * ── 为什么从 Activity 里拿出来 ──────────────────────────────────────
 * 2026-10-18 之前这些全挂在 {@code VlcPlayerActivity} 的字段里，和 UI、
 * libVLC、RecyclerView 的翻页逻辑搅在一起。后果有两个：
 *
 *   ① 没有一个地方能回答「这一集现在是什么状态」—— 得同时看五个集合，
 *      而它们的生命周期规则不同（urlCache 跨页保留，failed 滑回来要清，
 *      playingUrl 跟着 player 实例走）。
 *   ② 完全没法测。播放器是 App 里最难测的一块，而这些规则**恰恰是纯逻辑**：
 *      「滑回失败过的页要重新给机会」「换过线的页要记住试到第几条」。
 *
 * ── 边界 ────────────────────────────────────────────────────────────
 * 这里只管状态，不碰 Android 视图、不碰 MediaPlayer 的方法调用
 * （{@link #playingUrlOf} 的 key 在运行时是 MediaPlayer 实例，但这里只当
 * 不透明对象用，所以单元测试可以用任意对象钉住它）。
 */
final class VlcSession {

    /** 一集最多换几条备选。再多是浪费用户时间，不如让他自己换源。 */
    static final int MAX_ALT_TRIES = 4;
    static final long URL_TTL_MS = 120_000L;

    private static final class Episode {
        long at;
        long position = -1; // 尚无进度时才允许使用启动参数里的续播点。
        boolean finished;
        boolean refreshed;
        final Set<String> broken = new HashSet<>();
    }
    private final Map<Integer, Episode> episodes = new HashMap<>();

    private Episode episode(int pos) { return episodes.computeIfAbsent(pos, key -> new Episode()); }

    void progress(int pos, long time) {
        if (time > 0 && !isFinished(pos)) episode(pos).position = time;
    }

    long resume(int pos, long fallback) {
        Episode entry = episodes.get(pos);
        return entry != null && entry.position >= 0 ? entry.position : fallback;
    }

    void finished(int pos) {
        Episode entry = episode(pos);
        entry.finished = true;
        entry.position = 0;
    }

    boolean isFinished(int pos) {
        Episode entry = episodes.get(pos);
        return entry != null && entry.finished;
    }

    /** 只在正片起播时清除完播标记。预热和滑到别的页都不算重播。 */
    void beginPlayback(int pos) { episode(pos).finished = false; }

    boolean accept(int pos, String url, String[] alts, long at) {
        // 下载编号不受临时线路时限约束。每次装载都由下载仓库重新核对文件。
        if (OfflinePlayback.isUrl(url)) {
            invalidate(pos);
            rememberUrl(pos, url);
            return true;
        }
        Episode entry = episode(pos);
        if (expired(at, System.currentTimeMillis())) return false;
        ArrayList<String> usable = new ArrayList<>();
        if (!entry.broken.contains(url)) usable.add(url);
        for (String alt : alts) {
            if (!entry.broken.contains(alt) && !usable.contains(alt)) usable.add(alt);
            if (usable.size() == MAX_ALT_TRIES + 1) break;
        }
        if (usable.isEmpty()) return false;
        entry.at = at;
        rememberUrl(pos, usable.remove(0));
        rememberAlts(pos, usable.toArray(new String[0]));
        resetAlt(pos);
        return true;
    }

    static boolean expired(long at, long now) {
        return at <= 0 || at > now || now - at >= URL_TTL_MS;
    }

    private void invalidate(int pos) {
        urlCache.remove(pos);
        altCache.remove(pos);
        resetAlt(pos);
    }

    // 只在重新装载时检查，正常播放超过两分钟不会中断。
    String reusableUrl(int pos) {
        Episode entry = episodes.get(pos);
        if (entry != null && hasUrl(pos) && !OfflinePlayback.isUrl(urlOf(pos))
                && expired(entry.at, System.currentTimeMillis())) {
            invalidate(pos);
            entry.broken.clear();
            entry.refreshed = false;
        }
        return urlOf(pos);
    }

    String failOver(int pos) {
        Episode entry = episode(pos);
        String current = urlOf(pos);
        if (current == null || OfflinePlayback.isUrl(current)) return null;
        entry.broken.add(current);
        String[] alts = altCache.get(pos);
        int next = alts == null || expired(entry.at, System.currentTimeMillis())
                ? -1 : takeNextAlt(pos, alts.length);
        if (next < 0) {
            invalidate(pos);
            return null;
        }
        rememberUrl(pos, alts[next]);
        return alts[next];
    }

    boolean requestRefresh(int pos) {
        if (OfflinePlayback.isUrl(urlOf(pos))) return false;
        Episode entry = episode(pos);
        if (entry.refreshed) return false;
        entry.refreshed = true;
        return true;
    }

    /** player 实例 → 它当前挂着哪个地址。判「这条已经在这个 player 上了，别重设」。 */
    private final Map<Object, String> playingUrl = new HashMap<Object, String>();

    /** 页码 → 已解析到的播放地址。跨页保留，滑回来直接用。 */
    private final Map<Integer, String> urlCache = new HashMap<Integer, String>();

    /** 页码 → 那一集解析时拿到的备选线路（固定顺序，供换线游标使用）。 */
    private final Map<Integer, String[]> altCache = new HashMap<Integer, String[]>();

    /** 正在解析地址的页码。防止同一页被并发解析两次。 */
    private final Set<Integer> resolving = new HashSet<Integer>();

    /**
     * 解析失败的页码。
     *
     * <b>不是黑名单</b>：用户滑走再回来要重新给机会（上一次可能只是网络抖）。
     * 所以 {@link #activate} 每次都清这一页。真正的去重交给 {@link #resolving}。
     */
    private final Set<Integer> failed = new HashSet<Integer>();

    /** 页码 → 已经试到第几条备选线路。换线重试的游标。 */
    private final Map<Integer, Integer> altTried = new HashMap<Integer, Integer>();

    /** payload 会话代际；reset 递增，后台解析回包用来丢弃上一场的迟到结果。 */
    private int generation;

    // ── 地址 ──────────────────────────────────────────────────────────

    /** 这一页已经解析出的地址，没有返回 null。 */
    String urlOf(int pos) { return urlCache.get(pos); }

    boolean hasUrl(int pos) { return urlCache.containsKey(pos); }

    void rememberUrl(int pos, String url) {
        if (url == null || url.length() == 0) return;
        urlCache.put(pos, url);
    }

    /** 这一页当前保存的备选线路；未解析过/无备选返回 null。 */
    String[] altsOf(int pos) {
        String[] cached = altCache.get(pos);
        return cached == null ? null : cached.clone();
    }

    /**
     * 保存某一集解析回来的备选线路。
     *
     * <p>覆盖而不是追加：同一页重新解析后旧线路可能已经失效。空表视为清除缓存，
     * 让调用方回落（例如起播那一集回落到 payload.alts）。保存时复制并过滤空串，
     * 数组长度在本次解析生命周期内保持不变 —— 换线游标依赖这一点。
     */
    void rememberAlts(int pos, String[] alts) {
        if (alts == null || alts.length == 0) {
            altCache.remove(pos);
            return;
        }
        ArrayList<String> kept = new ArrayList<String>();
        for (int i = 0; i < alts.length; i++) {
            String line = alts[i];
            if (line != null && line.length() > 0) kept.add(line);
        }
        if (kept.isEmpty()) altCache.remove(pos);
        else altCache.put(pos, kept.toArray(new String[0]));
    }

    // ── 解析中 ────────────────────────────────────────────────────────

    /**
     * 抢一个「我来解析」的令牌。已经有别人在解析这一页时返回 false。
     *
     * 用法：{@code if (!session.beginResolve(pos)) return;}
     */
    boolean beginResolve(int pos) { return resolving.add(pos); }

    void endResolve(int pos) { resolving.remove(pos); }

    boolean isResolving(int pos) { return resolving.contains(pos); }

    // ── 失败 ──────────────────────────────────────────────────────────

    void markFailed(int pos) { failed.add(pos); }

    void clearFailed(int pos) {
        if (failed.remove(pos)) {
            Episode entry = episode(pos);
            entry.broken.clear();
            entry.refreshed = false;
        }
    }

    boolean hasFailed(int pos) { return failed.contains(pos); }

    /** 点击的起始项留下重试入口。自动跳过一次后，下一条再失败就停下。 */
    boolean maySkip(int pos, int initial, int previous, int next) {
        return pos != initial && next > pos && !hasFailed(previous) && !hasFailed(next) && !isFinished(next);
    }

    /** 自动跳页只选未失败的邻居。手动滑入和点击重试仍可清除该页的失败记录。 */
    int skipTarget(int pos, int count) {
        if (pos + 1 < count) return hasFailed(pos + 1) ? -1 : pos + 1;
        if (pos > 0 && !hasFailed(pos - 1) && !isFinished(pos - 1)) return pos - 1;
        return -1;
    }

    // ── player ↔ 地址 ─────────────────────────────────────────────────

    String playingUrlOf(Object player) { return playingUrl.get(player); }

    void setPlayingUrl(Object player, String url) {
        if (player == null) return;
        playingUrl.put(player, url);
    }

    void clearPlayingUrl(Object player) { playingUrl.remove(player); }

    /**
     * 换掉一对 player 时清掉「谁挂着哪条地址」。
     *
     * 只清这一张表，不动 {@link #urlCache}：地址是**页码**的属性，和哪个
     * MediaPlayer 实例在放无关。释放 player 之后重建一对新的，同一个页码
     * 应该还能直接用同一个地址，不必再问站点要一次。
     */
    void forgetPlayers() { playingUrl.clear(); }

    // ── 换线 ──────────────────────────────────────────────────────────

    /**
     * 取这一页的下一条备选下标。用完了（或超过 {@link #MAX_ALT_TRIES}）返回 -1。
     *
     * 每调用一次游标前进一格 —— 调用方只管「给我下一条」，
     * 不用自己维护「试到第几条了」。
     */
    int takeNextAlt(int pos, int available) {
        int tried = altTried.containsKey(pos) ? altTried.get(pos) : 0;
        if (tried >= MAX_ALT_TRIES || tried >= available) return -1;
        altTried.put(pos, tried + 1);
        return tried;
    }

    int altCursor(int pos) {
        Integer v = altTried.get(pos);
        return v == null ? 0 : v;
    }

    void resetAlt(int pos) { altTried.remove(pos); }

    // ── 整体 ──────────────────────────────────────────────────────────

    /** 当前会话代际，只在主线程读写。 */
    int generation() { return generation; }

    /**
     * 换一集（换 payload）时整体清空。
     *
     * 以前这段是五句 {@code clear()} 平铺在 Activity 里 —— 加第六个集合时
     * 很容易漏一句，而漏掉的表现是「上一部的地址被当成这一部的」，
     * 排查要对着日志猜很久。
     */
    void reset() {
        generation++;
        episodes.clear();
        playingUrl.clear();
        urlCache.clear();
        altCache.clear();
        resolving.clear();
        failed.clear();
        altTried.clear();
    }
}
