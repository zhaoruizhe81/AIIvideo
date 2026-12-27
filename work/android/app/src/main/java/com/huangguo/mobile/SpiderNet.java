package com.huangguo.mobile;

import android.util.Log;

import com.huangguo.mobile.SpiderRuntime.Session;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/** 单次请求的回填、传输选择与响应封装。 */
final class SpiderNet {
    private SpiderNet() {}

    private static final String TAG = "HG.Spider";

    /** {@code net} 的单次超时。和契约 §七 一致：AiiHttp 那族默认 15 秒。 */
    static final int NET_TIMEOUT_S = 15;

    /**
     * headless WebView 尝试过盾的上限。
     *
     * <p>没有窗口的 WebView 过不了 Cloudflare 的挑战（实测两次 45 秒都超时），
     * 而它的 {@code ensureWarm} 默认要跑满两轮。给它 15 秒就是「试一下，
     * 不行赶紧说」——主进程有窗口，同样的挑战 1~2 秒就过。
     */
    private static final long SHIELD_HEADLESS_MS = 15_000L;

    /**
     * 盾后站点要不要先自己 headless 试一次过盾。
     *
     * <p>false = 直接抛 {@link ShieldSignal} 交主进程（现状，见 net 里的那段账）。
     * :spider 的 WebView 没有窗口，挑战从来过不去，先试只是白等 15 秒；主进程
     * 有窗口，同样的挑战 0.5~3 秒就过。留着开关是为了「哪天 headless 能过了」时
     * 一行改回来，而不是再翻一遍当天的日志去还原这段判断。
     */
    private static final boolean SELF_SHIELD_FIRST = false;

    /**
     * 响应体上限 4MB。
     *
     * <p>超了<b>报错而不是截断</b>（设计 §四）：截断的 JSON 后面会在
     * {@code JSON.parse} 里炸，报出来是「解析失败」而不是「太大了」，
     * 查起来比超时还费劲。
     */
    private static final int MAX_NET_BODY = 4 * 1024 * 1024;

    /**
     * 撞盾时给日志/界面看的那一句。
     *
     * <p>把「okhttp 为什么过不去」写清楚（TLS 指纹绑 cookie，不是 cookie 的锅），
     * 免得下次又有人往「先取 cookie 再走 okhttp」那个方向改。
     */
    private static String shieldMessage(String host, Exception httpFailure, String headlessError) {
        return "net 失败：" + host + " 在 Cloudflare 后面，okhttp 被挡（"
                + (httpFailure == null ? "无响应" : httpFailure.getMessage())
                + "）" + (headlessError == null
                ? "，交给主进程过盾"
                : "，改用真浏览器内核也没过：" + headlessError);
    }

    static JSONObject fetch(Session s, JSONObject args) throws Exception {
        final long began = System.currentTimeMillis();
        final String url = args.optString("url", "").trim();
        final String host = SpiderNetRequest.requireHost(s.hosts, url);

        // 过盾外包的回填（方案 1）：:spider 撞盾后主进程用有窗口的 WebView 取回
        // HTML，call() 在入口把「url→html 表」挂到会话上（Session.cannedPages）。
        // 这里不发任何网络，直接当 200 响应交给 spider JS —— 解析照常，全程不触碰
        // 渲染线程。url 要能对上（见 SpiderCannedPages.find），防同一会话里别的请求误吃。
        final String canned = SpiderCannedPages.find(s.cannedPages, url);
        if (canned != null) {
            Log.i(TAG, "op=net 命中过盾回填（" + host + "，" + canned.length() + " 字节），跳过网络");
            return new JSONObject()
                    .put("ok", true)
                    .put("status", 200)
                    .put("body", canned);
        }

        SpiderNetRequest request = new SpiderNetRequest(args);
        // cookie 的落点。keep 为空时**保持 null** —— 那样 AiiHttp 那条路一个
        // Set-Cookie 都不读，也不用为用不上的东西建一张表。
        final Map<String, String> cookieJar = request.keep.length == 0
                ? null : new LinkedHashMap<String, String>();

        try {
            Charset charset = request.charset();
            byte[] raw;
            if ("GET".equals(request.method) || "HEAD".equals(request.method)) {
                raw = get(s, url, host, request.headers, cookieJar);
            } else {
                raw = post(s, url, request, charset, cookieJar);
            }
            if (raw.length > MAX_NET_BODY) {
                throw new IOException("net 失败：响应体 " + (raw.length / 1024)
                        + "KB 超过 4MB 上限（不截断，直接报错）");
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            // AiiHttp.getRaw 族对非 2xx 直接抛 IOException（rawWith 里那句
            // `if (!response.isSuccessful()) throw`），所以走到这里的都是 2xx，
            // 而它不把 Response 交出来，真实状态码拿不到。契约 §三 已按这个现状改：
            // 成功记 200，非 2xx 走 ok:false 且没有 status 字段。
            out.put("status", 200);
            out.put("body", new String(raw, charset));
            // cookies 只在源要了、而且真的收到了的时候才出现。**没有就不给这个字段**，
            // 不给一个空对象：源那边 `if (r.cookies && r.cookies.ga)` 两种写法都能过，
            // 而空对象会诱使别人写 `r.cookies.ga !== undefined` 这种更脆的判断。
            JSONObject cookies = SpiderNetRequest.pickCookies(cookieJar, request.keep);
            if (cookies != null) out.put("cookies", cookies);
            Log.i(TAG, "op=net host=" + host + " method=" + request.method
                    + (request.jsonFormat ? " json" : "") + (cookies != null ? " cookies=" + cookies.length() : "")
                    + " ms=" + (System.currentTimeMillis() - began));
            return out;
        } catch (IOException e) {
            int status = AiiHttp.proxyStatus(e);
            if (status != 0 && "play".equals(s.cap)) s.proxyStatus = status;
            Log.w(TAG, "op=net host=" + host + " ms=" + (System.currentTimeMillis() - began)
                    + " fail=" + e.getClass().getSimpleName());
            throw e;
        }
    }

    private static byte[] get(Session s, String url, String host, Map<String, String> headers,
                              Map<String, String> cookieJar) throws Exception {
        SiteProfile prof = s.profile;
        // AiiHttp 自带协议降级，此处不再重试。
        byte[] raw = null;   // 失败时保持 null，下面的兜底靠它判断
        Exception httpFailure = null;
        // 按站点表决定路径，命中时保留现有的主进程回填协议。
        final boolean shieldedEarly = SiteFetchWebView.isShielded(url);
        if (!shieldedEarly) try {
            if (cookieJar != null && prof != null) {
                raw = AiiHttp.getRaw(url, headers, NET_TIMEOUT_S, prof, cookieJar);
            } else if (cookieJar != null) {
                raw = AiiHttp.getRaw(url, headers, NET_TIMEOUT_S, cookieJar);
            } else {
                raw = prof == null
                        ? AiiHttp.getRaw(url, headers, NET_TIMEOUT_S)
                        : AiiHttp.getRaw(url, headers, NET_TIMEOUT_S, prof);
            }
        } catch (Exception e) {
            httpFailure = e;
            Log.w(TAG, "op=net okhttp 失败：" + e.getClass().getSimpleName());
        }
        if (raw == null && shieldedEarly) {
            Log.i(TAG, "op=net 命中盾后站点，直接交主进程过盾：" + host);
            if (SELF_SHIELD_FIRST) {
                try {
                    String html = fetchPageWithBudget(url, SHIELD_HEADLESS_MS);
                    if (html != null && html.length() > 0) {
                        raw = html.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                } catch (Exception e) {
                    s.shieldUrl = url;
                    throw new ShieldSignal(url, shieldMessage(host, httpFailure, e.getMessage()));
                }
            } else {
                // 结构化信号交给主进程：类型信息会被 SpiderBridge 压平，
                // url 挂在 Session.shieldUrl 上随会话走，call() 收尾时重建。
                s.shieldUrl = url;
                throw new ShieldSignal(url, shieldMessage(host, httpFailure, null));
            }
        }
        if (raw == null) {
            throw httpFailure != null ? new IOException("net 失败：" + httpFailure.getMessage(), httpFailure)
                    : new IOException("net 失败：没有任何响应");
        }
        return raw;
    }

    private static byte[] post(Session s, String url, SpiderNetRequest request,
                               Charset charset, Map<String, String> cookieJar) throws Exception {
        if (request.bodyBase64.length() > 0) {
            // 二进制 POST。base64 是唯一能安全穿过 JSON 桥的表示：body 走的是
            // bridge 的 stringify，任何非 UTF-8 字节都会在那一层被替换成 U+FFFD。
            byte[] bin = android.util.Base64.decode(request.bodyBase64, android.util.Base64.DEFAULT);
            return AiiHttp.postRawBytes(url, bin, request.rawContentType, request.headers, NET_TIMEOUT_S,
                    cookieJar, s.profile);
        } else if (request.jsonFormat) {
            // JSON 原样交给 postJsonRaw，只有表单需要按声明的字符集转义。
            return AiiHttp.postJsonRaw(url, request.body, request.headers, NET_TIMEOUT_S,
                    cookieJar, s.profile);
        } else {
            String form = SpiderNetRequest.encodeFormBody(request.body, charset);
            return AiiHttp.postFormRaw(url, form, request.headers, NET_TIMEOUT_S, cookieJar, s.profile);
        }
    }

    /**
     * 带预算的 fetchPage：超时就中断等待（线程自己会跑完，不影响进程）。
     *
     * <p>为什么用独立线程而不是改 {@code SiteFetchWebView} 的超时常量：那个常量
     * 同时管主进程那条路，改小会把主进程也拖下水（主进程过盾 1~2 秒，但冷启动
     * 那次挑战要 30 秒以上）。
     */
    private static String fetchPageWithBudget(final String url, long budgetMs) throws Exception {
        java.util.concurrent.FutureTask<String> task =
                new java.util.concurrent.FutureTask<String>(new java.util.concurrent.Callable<String>() {
                    @Override
                    public String call() throws Exception {
                        return SiteFetchWebView.fetchPage(url);
                    }
                });
        Thread worker = new Thread(task, "shield-headless");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(budgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            // 掐断等待还不够——必须**取消任务本身**（2026-10-19 真机第二轮）。
            // FutureTask.cancel(true) 会中断 worker 线程，让它从 SiteFetchWebView
            // 的 passLock 排队里退出；否则它继续占着队列跑完 2×45 秒（日志里
            // 「信号已发出」之后还冒出「过盾第 2 次超时」就是它），下一个请求
            // 又要跟着排队，主进程的外包窗口被白白拖后。
            task.cancel(true);
            throw new IOException("headless WebView 过盾超时（" + (budgetMs / 1000) + " 秒），交给主进程");
        }
    }
}
