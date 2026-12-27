package com.huangguo.mobile;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Spider 运行时：一个隐藏 WebView 装一段 spider 源码，调一个能力，把结果的 payload 带回来。
 *
 * <p>══ 为什么是隐藏 WebView，不是 JS 引擎 ══
 * 见 {@code docs/history/2026-10-19-spider运行时设计.md} §二：TVBox 生态的 spider 全部是按「有 DOM、
 * 有 Promise、有真实内核」写的，换 Rhino/QuickJS 得先补一层假 DOM，补出来的行为差异
 * 比换语言的收益大。宿主页那条 CSP（设计 §三）把它的能力削到只剩一个 bridge 调用，
 * 安全性由「不暴露」而不是「不执行」来保证。
 *
 * <p>══ 线程模型（和 SiteFetchWebView 同一套，理由也一样）══
 * <ul>
 *   <li>{@link #call} 在<b>后台线程</b>上阻塞执行；主线程只做 WebView 操作
 *       （{@link android.os.Handler#post} + {@link CountDownLatch}）。</li>
 *   <li>永不反向阻塞主线程：主线程正忙着跑那个 WebView，堵它等于自己等自己。</li>
 *   <li>bridge 的调用发生在 WebView 的 Java 桥线程上，那条线程可以被安全阻塞 ——
 *       页面里的 {@code ctx.call('net')} 本来就是同步语义，它就在等这份结果。</li>
 * </ul>
 *
 * <p>每次调用使用独立文档，WebView 的复用与销毁由 {@link SpiderHostPage} 管理。
 */
final class SpiderRuntime {

    /** 阶段 0 的 ABI 号。壳把它和 spider 的 requires 比对。 */
    static final int ABI = 1;

    private static final String TAG = "HG.Spider";

    /**
     * 看门狗之外，调用线程自己再等的一点余量。
     *
     * <p>看门狗在主线程上跑到点才会 {@code countDown}，主线程偶尔被别的事占住，
     * 那一下会晚个几十毫秒。等得比看门狗久一点，让超时的措辞永远出自看门狗
     * （用户看到的必须是「spider 超时（15s）」这一句，不能因为主线程抖一下
     * 就变成另一种说法）。
     */
    private static final long AWAIT_GRACE_MS = 2_000L;

    /**
     * 探测能力集用的伪 cap。它不是 spider 的一个能力，是一次「读一遍 __spiderSite」
     * 的请求：不跑驱动脚本、不等 done，注入完源码直接求值。
     *
     * <p>为什么不用安装时解析文件头的正则：{@code caps} 是运行时的事实（源里定义了
     * 哪个函数），正则只能猜字面量。而猜错的代价是「源明明实现了，前端说没有」——
     * 这正是这一轮在修的 bug。求值一次几百毫秒，按 id 缓存在前端，一次会话一次。
     */
    static final String META_CAP = "__meta";

    /**
     * 串行化整次调用。
     *
     * <p>WebView 一个进程只有一套渲染宿主，页面状态也只有一份；两个 spider 同时
     * 往同一个页面上注入源码，{@code __spiderSite} 会互相覆盖，症状是「A 源返回了
     * B 源的卡片」，这种 bug 基本查不出来。排队比并发便宜得多。
     */
    private static final Semaphore CALL_LOCK = new Semaphore(1, true);

    /**
     * 调用世代。每次 {@link #call} 领一个号，号最大的那次才算数。
     *
     * <p>为什么需要它：{@link #CALL_LOCK} 是串行的，而用户会在 1 秒内连点三个分类。
     * 于是队列里排着三次调用、每次 1.4~1.6 秒 —— 用户点第三下之后要等前两次跑完才
     * 轮到他真正想看的那一屏，体感就是「快速切换特别卡」。
     *
     * <p>而前端那边 {@code routeToken} 早就把前两次的结果丢掉了（它只认最后一次导航）。
     * 也就是说那些排队的时间是**纯粹白等的**：跑出来的数据没人要。
     *
     * <p>所以：排队等锁的那几次，拿到锁第一件事是看自己的号还在不在最新 —— 不在就
     * 立刻让出，不跑。
     */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

    /** 当前这一次调用的会话。bridge 从这里取，见 {@link #currentSession()}。 */
    private static volatile Session session;

    private SpiderRuntime() {
    }

    /**
     * 一次能力调用的全部状态。<b>跨线程</b>，所以字段该 volatile 的 volatile、
     * 该加锁的加锁。
     *
     * <p>状态放在这里而不是 {@code SpiderBridge} 里：bridge 会被 WebView 在多条
     * 线程上调，让它持状态等于让协议层持状态，出问题时分不清是「页面还活着」还是
     * 「Java 侧没清」。
     */
    static final class Session {
        final String cap;
        final String spiderSource;
        final String argsJson;
        /** 领到的世代号。见 {@link #GENERATION}。 */
        final long gen;
        final long timeoutMs;
        final CatalogBudget catalog;

        long waitMs(long fallback) {
            return catalog == null ? fallback : Math.min(fallback, catalog.remainingMs());
        }

        long awaitMs() {
            return waitMs(timeoutMs + AWAIT_GRACE_MS);
        }

        final long beganAt = System.currentTimeMillis();
        final CountDownLatch done = new CountDownLatch(1);
        final Runnable watchdog;

        /** 注入后从 {@code __spiderSite.hosts} 读出来的一份快照，net 只认这份。 */
        volatile String[] hosts = SpiderNetRequest.EMPTY_HOSTS;

        /** 调用开始时的源配置，用于请求头和 DNS。 */
        volatile SiteProfile profile;

        /** onPageFinished 可能对同一页触发多次（子框架、重定向），注入只做一次。 */
        volatile boolean injected;

        /** 这次只探测元信息，不跑能力。见 {@link #META_CAP}。 */
        final boolean metaOnly;

        /** done 回来（或超时/关闭）之后置位，之后 bridge 的一切 op 都丢弃。 */
        volatile boolean finished;

        volatile boolean timedOut;

        /**
         * 盾后站点 headless 兜底也过不去时，被挡的原始地址（方案 1：过盾外包）。
         * net 在 bridge 线程上抛 ShieldSignal 时类型信息会被 SpiderBridge 压平成
         * error 字符串，url 靠这个字段随会话走，call() 收尾时重建信号抛给服务层。
         */
        volatile String shieldUrl;

        /**
         * 主进程过盾取回的各页正文：{@code url → html}（方案 1 的回填）。
         *
         * <p>2026-10-19 修：原来只有单条，且被塞进「重试调用的 args」，然后在 net 里
         * 从 {@code args.optString("__shieldBody")} 读 —— 读不到，因为 net 的 args
         * 是 spider JS 自己拼的（url/method/headers），宿主塞进去的键根本不经那条路。
         * 真机日志的形态就是：主进程「抓到页面 199139 字节」，紧接着重试调用又是
         * 15 秒 headless 超时，`op=net 命中过盾回填` 一次都没打出来。
         *
         * <p>现在改名 {@code __shieldPages}（url→html 表），call() 在入口摘走挂到会话上
         * （args 照样 sanitize，不给 spider JS 看见），net 直接查会话。做成表而不是
         * 单条，是因为一次重试里 home 和详情页可能先后撞盾 —— 只带最新一张的话，
         * 第二张一撞就把第一张挤掉，重试永远追不上。
         */
        volatile JSONObject cannedPages;

        /** 成功时的 payload；失败时留在 {@link #error}。 */
        JSONObject result;
        String error;
        volatile int proxyStatus;

        // 有些脚本会捕获线路异常并返回二阶段解析标记。保留本次代理诊断，等所有候选失败再提示。
        static void annotatePlay(JSONObject result, int status) throws org.json.JSONException {
            result.remove("__proxyStatus");
            if (status != 0) result.put("__proxyStatus", status);
        }

        Session(String cap, String spiderSource, String argsJson, long timeoutMs, long gen,
                JSONObject cannedPages, CatalogBudget catalog) {
            this.catalog = catalog;
            this.cap = cap;
            this.metaOnly = META_CAP.equals(cap);
            this.spiderSource = spiderSource;
            this.argsJson = argsJson;
            this.timeoutMs = timeoutMs;
            this.gen = gen;
            this.cannedPages = cannedPages;
            this.watchdog = SpiderHostPage.watchdog(this);
        }
    }

    // ── 对外入口 ──────────────────────────────────────────────────────

    /**
     * 剥掉宿主握手键（{@code __} 开头，如 {@code __shieldBody} / {@code __shieldUrl}）
     * 后序列化成 argsJson。这些键是主进程和运行时之间的信使，绝不能漏进 spider JS
     * 的 args —— 源拿到不认识的键只会原样拼进请求，等于把内部协议泄露给站点。
     */
    static String sanitizeArgs(JSONObject args) {
        if (args == null) return "{}";
        JSONObject out = new JSONObject();
        Iterator<String> it = args.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.startsWith("__")) continue;
            try {
                out.put(k, args.opt(k));
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    /**
     * 把 {@code url → html} 表塞进调用 args 用的键名。
     *
     * <p>宿主和运行时之间的握手键统一以 {@code __} 开头，{@link #sanitizeArgs}
     * 会把它们全部剥掉，不落到 spider JS 手里。
     */
    static final String ARG_SHIELD_PAGES = "__shieldPages";

    /**
     * 把一个 spider 源码字符串装进宿主页并调用一次能力。<b>后台线程调用。</b>
     *
     * <p>调用线程被阻塞到 {@code done} 回来、或者看门狗把页面杀掉为止。
     *
     * @return spider 返回的 payload 原样（阶段 0 里 {@code home} 是
     *         {@code {"items":[...]}}）
     * @throws Exception message 就是给用户/日志看的那一句，例如
     *         {@code "spider 超时（15s）"}、{@code "spider 没有实现 home"}
     */
    static JSONObject call(Context ctx, String spiderSource, String cap,
                           JSONObject args, int timeoutMs, CatalogBudget catalog) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 主线程等闩锁 = 等自己把 WebView 跑完，必死锁。这条在开发期就该炸出来。
            throw new IllegalStateException("SpiderRuntime.call 必须在后台线程调用。");
        }
        if (spiderSource == null || spiderSource.length() == 0) {
            throw new IllegalArgumentException("spider 源码是空的。");
        }
        if (cap == null || cap.length() == 0) {
            throw new IllegalArgumentException("spider 调用缺少 cap。");
        }
        final long budget = timeoutMs > 0 ? timeoutMs : SpiderNet.NET_TIMEOUT_S * 1000L;

        // 2026-10-19：宿主搬进 :spider 独立进程（SpiderService），这边不再有
        // Activity 可挂 —— WebView 改成免窗口 headless 跑（见 startPage）。
        // 应用上下文全程够用：assets 供给、cookie、JS 执行都不依赖 window。
        final Context app = ctx.getApplicationContext();
        if (app == null) {
            throw new IOException("spider 跑不了：拿不到应用上下文。");
        }

        // 领号要尽早：越早领，前面那次越早知道自己已经过期。
        final long gen = GENERATION.incrementAndGet();
        // 方案 1 的回填：主进程过盾成功后，把 url→html 表挂在「重试调用」的 args 上
        // 塞回来。必须在这里摘走 —— net 的 args 是 spider JS 自己拼的，看不见调用 args。
        JSONObject cannedPages = SpiderCannedPages.fromArgs(args);
        // 只作废「还在排队」的，不动「正在跑」的那一次。
        //
        // 试过连正在跑的也杀掉（省掉它剩下的那一两秒），但 session 字段是在拿到锁
        // 之后才赋值的，于是「新请求检查 session」和「旧请求赋值 session」之间有窗口：
        // 实测四连点时，最后生效的反而是第三次，第四次被自己误杀了。
        // 结果比慢更糟 —— 用户看到的不是他最后点的那一屏。
        //
        // 现在的语义：正在跑的一定跑完（它顶多多花一次往返），排队的一个都不跑。
        // 四连点的总耗时 = 第一次剩余 + 最后一次，两段网络时间封顶。

        // 排队也算在预算里：等锁等掉的钱不该再从看门狗里另算一份，
        // 否则用户点一下要等 30 秒才看到「超时」。
        final long lockBeganAt = System.currentTimeMillis();
        if (!CALL_LOCK.tryAcquire(catalog == null ? budget : catalog.requireMs(), TimeUnit.MILLISECONDS)) {
            throw new IOException("spider 排队超时（另一个调用还占着宿主）。");
        }
        Session s = null;
        try {
            // 拿到锁的第一件事：还是不是最新那次？不是就立刻让出去 ——
            // 抢在 startPage 之前判断，省掉的正是用户最不耐烦的那一两秒。
            if (gen != GENERATION.get()) {
                throw new IOException("被更新的请求取代");
            }
            // 等锁实际耗掉的时间从预算里扣掉（保底 1 秒），看门狗和 await 用的
            // 都是这份已扣减的值 —— Session 挪到拿到锁之后才建就是为此。
            // 不然「排队满预算 + 再跑满预算」最坏等 2×timeout，和上面承诺相反。
            final long waitedMs = System.currentTimeMillis() - lockBeganAt;
            s = new Session(cap, spiderSource,
                    sanitizeArgs(args), catalog == null ? Math.max(1_000L, budget - waitedMs)
                            : catalog.requireMs(), gen, cannedPages, catalog);
            try {
                s.profile = SiteProfile.current(app);
            } catch (Throwable e) {
                UserSource.log("spider 拿不到当前源配置：" + e);
            }
            // 不兜底构造：currentSite() 是「当前生效配置」的唯一入口，它给了 null 说明
            // 配置本身有问题，那时候再拼一份出来只会掩盖真正的错。日志里说清楚就够。
            session = s;
            SpiderHostPage.startPage(app, s);
            if (!s.done.await(s.awaitMs(), TimeUnit.MILLISECONDS)) {
                // 走不到这里正常情况：看门狗到点会自己 countDown。只有主线程长时间
                // 被占住才会落到这条兜底上 —— 那也仍然是「超时」，处置一样：杀页。
                s.timedOut = true;
                failTimeout(s);
            }
            if (s.error != null) {
                if (s.shieldUrl != null) throw new ShieldSignal(s.shieldUrl, s.error);
                throw new IOException(s.error);
            }
            JSONObject result = s.result == null ? new JSONObject() : s.result;
            if ("play".equals(s.cap)) Session.annotatePlay(result, s.proxyStatus);
            return result;
        } finally {
            // s 可能为 null：世代检查没过时根本没建 Session。
            if (s != null) {
                if (catalog != null) catalog.close();
                if (session == s) session = null;
                SpiderHostPage.releasePage(s);
            }
            CALL_LOCK.release();
        }
    }

    /**
     * 释放宿主。<b>Service onDestroy 必须调</b>（SpiderService，:spider 进程），
     * 漏了渲染进程常驻。
     *
     * <p>和 SiteFetchWebView 一样：只在 field 上置 null 是不够的，渲染进程不会退，
     * 页面里的定时器还在跑。另外这里顺手把在飞的调用打断，别让调用方干等到超时。
     */
    static void shutdown() {
        final Session s = session;
        session = null;
        if (s != null) fail(s, "spider 宿主已关闭。");
        SpiderHostPage.shutdown();
    }

    // ── 给 SpiderBridge 用的口子（状态都在这一侧）──────────────────────

    /** 当前会话；没有就是 {@code null}（bridge 据此丢弃一切 op）。 */
    static Session currentSession() {
        return session;
    }

    /**
     * {@code net} 的实现。只放行 https + 当前 spider 自报的 hosts。
     *
     * <p>入参由 {@link SpiderNetRequest} 校验，部分可选项说明如下。
     * <ul>
     *   <li>{@code charset} 缺省 utf-8：既用来解响应体，也用来编码表单里的非 ASCII
     *       （老站 GBK 靠它）。</li>
     *   <li>{@code format} 只在 POST 上有意义，缺省 {@code form}。</li>
     *   <li>{@code keep} 要回传的 cookie 名字，缺省空（不回传）。</li>
     * </ul>
     *
     * <p>单发在桥线程、批量在工作线程执行。每次在实际发请求的线程上绑定会话预算。
     */
    static JSONObject net(Session s, JSONObject args) throws Exception {
        if (s.catalog == null) return SpiderNet.fetch(s, args);
        return s.catalog.run(() -> SpiderNet.fetch(s, args));
    }

    /**
     * 同步桥会阻塞 JS，源内的 Promise.all 仍会串行等待。netAll 一次提交整批请求，
     * 交给 {@link SpiderNetBatch} 并发执行，按输入顺序返回。
     *
     * <pre>
     *   入参 {"requests":[{"url":…, "headers":…}, …], "concurrency":8}
     *   出参 {"results":[{"ok":true,"status":200,"body":…} | {"ok":false,"error":…}, …]}
     * </pre>
     *
     * <p>普通单项错误以 {@code ok:false} 占位。需主进程回填时，整批抛出 {@link ShieldSignal}。
     */
    static JSONObject netAll(Session s, JSONObject args) throws Exception {
        final JSONArray requests = args.optJSONArray("requests");
        if (requests == null || requests.length() == 0) {
            throw new IOException("netAll 缺少 requests 数组");
        }
        int concurrency = args.optInt("concurrency", SpiderNetBatch.NETALL_MAX_CONCURRENCY);
        if (concurrency <= 0) concurrency = SpiderNetBatch.NETALL_MAX_CONCURRENCY;
        JSONArray results = SpiderNetBatch.fetch(s, requests, concurrency);
        Log.i(TAG, "cap=" + s.cap + " netAll n=" + results.length() + " conc=" + concurrency);
        return new JSONObject().put("results", results);
    }

    /**
     * {@code done} 的落点：把结果写进会话并放闩锁。<b>一次调用只认第一个 done。</b>
     *
     * <p>参数在 bridge 里已经解成 Java 值（那边负责 JSON 编解码），这里只做状态迁移。
     */
    static void finish(Session s, boolean ok, Object payload, String error) {
        if (s == null) return;
        synchronized (s) {
            if (s.finished) return;
            s.finished = true;
            if (!ok) {
                s.error = (error == null || error.length() == 0)
                        ? "spider 调用失败（done 没带 error）" : error;
            } else if (payload == null || payload == JSONObject.NULL) {
                // 一个不返回东西的能力是合法的，别把它当错误。
                s.result = new JSONObject();
            } else if (payload instanceof JSONObject) {
                s.result = (JSONObject) payload;
            } else {
                // 契约把返回值定成 JSONObject（§三「成功：spider 返回的 payload 原样
                // （JSONObject）」），数组/字符串在这里说不出口 —— 不硬塞成 {"items":…}，
                // 那种静默转型以后一定会有人踩。
                s.error = "spider 返回的 payload 不是 JSON 对象（阶段 0 只收对象）";
            }
        }
        if (s.error == null) {
            Log.i(TAG, "cap=" + s.cap + " ok ms=" + (System.currentTimeMillis() - s.beganAt));
        } else {
            Log.w(TAG, "cap=" + s.cap + " fail");
        }
        s.done.countDown();
    }

    /** 会话落定为失败。第一个原因生效，后面的（比如释放页面）不再改它。 */
    private static void fail(Session s, String message) {
        boolean first;
        synchronized (s) {
            first = !s.finished;
            if (first) {
                s.finished = true;
                s.error = message;
            }
        }
        if (!first) return;
        if (s.timedOut) {
            Log.w(TAG, "cap=" + s.cap + " timeout " + s.timeoutMs + "ms");
        } else {
            Log.w(TAG, "cap=" + s.cap + " fail");
        }
        s.done.countDown();
    }

    /** {@code spider 超时（15s）}。契约 §三 逐字要求的一句话。 */
    static void failTimeout(Session s) {
        if (s.catalog != null && s.catalog.isPlayback()) {
            fail(s, CatalogBudget.PLAYBACK_TIMEOUT);
            return;
        }
        long seconds = Math.max(1L, Math.round(s.timeoutMs / 1000.0));
        fail(s, "spider 超时（" + seconds + "s）");
    }
}
