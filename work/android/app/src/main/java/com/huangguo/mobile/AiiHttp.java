package com.huangguo.mobile;

import android.content.Context;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * AIIvideo —— HTTP 层（OkHttp）。
 *
 * 原来这里用 HttpURLConnection，为了加 DoH 折腾过一版，撞墙了：入口域名在
 * Cloudflare 后面，必须发对 SNI 才握手成功，而「连 A 地址、握手时报 B 域名」
 * 这件事 HttpURLConnection 做不到 —— 它只会拿 URL 里的 host 去建 SSLSocket，
 * 那个 host 被换成了 IP，Android 对 IP 字面量不发 SNI，事后用
 * SSLParameters.setServerNames() 覆盖也不生效（实测 verifier 收到的一直是 IP，
 * 证书全被判不匹配）。日志长这样：
 *
 *     SSLPeerUnverifiedException: Hostname 116.131.57.65 not verified
 *
 * OkHttp 把这两件事分开了：URL 保留域名 → 握手自然带对 SNI；只有**解析**这一步
 * 交给 Dns 接口替换。所以同一个 URL，DoH 解析和多 IP 重试都能挂上去，SNI 不受影响。
 *
 * ── 关于 DoH 到底有多大用 ────────────────────────────────────────────
 * 实测结论（2026-10-16，真机 Redmi 23113RKC6C）：
 *
 *   墙外 DoH   8.8.8.8 / 1.1.1.1 / 9.9.9.9   全部 6 秒超时，连不上
 *   墙内 DoH   阿里 223.5.5.5、腾讯 120.53.53.53 通
 *
 * 但墙内 DoH 绕不开污染 —— 它只保护「设备到 223.5.5.5」这一段，阿里自己向上
 * 递归那一段照样被污染，然后把毒答案通过加密通道完好地递过来。对 huangguoai.com
 * 阿里给 108.160.163.108（Dropbox 段）、腾讯给 104.244.46.63（Twitter 段），
 * 每次还不一样；而同一个服务器问 cab3f.nt17g20k.cc 就能正确返回那五个 IP。
 *
 * 所以 DoH 不是「绕过污染的银弹」，它的实际价值是：
 *   1. 拿到某个域名的**全部** IP 而不是系统给的那一个，坏一个能换下一个
 *   2. 为「入口域名被墙了换一个」留出可配置的接口
 * 而当前这个 origin（cab3f.nt17g20k.cc）在手机系统解析上是干净的，
 * 所以 enabled 默认就是 false —— 没有要修的东西，开着只是多一跳。
 *
 * ── 编译 ────────────────────────────────────────────────────────────
 * 这份用 Java 写，build.sh 负责编译成 classes5.dex：
 *   javac（android.jar + okhttp/okio/kotlin-stdlib）→ d8 → unknown/classes5.dex
 * OkHttp 4.10.0 是 Kotlin 写的，所以编译期需要 okio 与 kotlin-stdlib 的 jar；
 * 运行期这两个包里本来就有（红果源在用），不额外增加体积。
 */
public final class AiiHttp {

    private static final int CONNECT_TIMEOUT = 8;
    private static final int READ_TIMEOUT = 15;
    private static final int RETRY_BACKOFF_MS = 120;
    private static final int MIN_RETRY_MS = 1000;
    // 超时取消、关闭旧连接和线程调度也会耗时，避免刚退避完就错过最小窗口。
    private static final int RETRY_RESERVE_MS = 1500;
    private static volatile Context appContext;

    // ── 对外入口 ──────────────────────────────────────────────────────

    /**
     * 取回 url 的全部响应体。
     * 签名与改造前的 SiteRepository.fetch 对齐，异常语义也一样（抛 Exception）。
     *
     * 2026-10-19：适配器分流那一段（{@code /api/...} 交给各站自己的 Java 实现）
     * 整段撤掉。现在剩下的两种源是：手写 REST 配置（origin + paths，直接拼地址）
     * 与 spider 源（前端经 spider 桥取内容，根本不经过这里）。
     */
    public static byte[] get(String url, SiteProfile profile) throws Exception {
        // 每次请求都记下目标主机。SiteProfile 的 origin 到底有没有被用户配置换掉，
        // 看这一行比往 smali 里插探针可靠 —— 探针写错会把整个类搞成 VerifyError，
        // 而且探针本身没验证过，输出不能当证据。
        // 预热有结果就直接用（等它、或取已经落下的那份），没有就自己发。
        byte[] hot = AiiHttpCache.take(url);
        if (hot != null) return hot;
        return fetchUncached(url, hostOfUrl(url), profile);
    }

    /**
     * 判定「这条连接被中途掐断」。2026-10-17 实测：api.agedm.io 走 Cloudflare，
     * 手机网络上 HTTP/2 会在 1.5 秒左右被重置（unexpected end of stream），而同一条
     * 网络里 HTTP/1.1 完全正常 —— 典型是中间设备不认 h2。这类错误重试同一协议
     * 没有意义，只能换协议。
     */
    static boolean isStreamBreak(Throwable error) {
        Throwable t = error;
        while (t != null) {
            // SocketTimeoutException 也算：h2 的连接池里挂着一条其实已经死掉的链路时，
            // 表现就是读完超时（实测 AGE 的播放解析被这个卡住，同一条网络 curl 0.2 秒）。
            if (t instanceof java.net.SocketTimeoutException) return true;
            String m = t.getMessage() == null ? "" : t.getMessage().toLowerCase();
            // 裸的 "timeout" 字样不再算数：URL 里带 timeout 的 4xx 也会命中，
            // 把站点级失败误降级成 h1。真超时由上面的 SocketTimeoutException 判定。
            if (m.contains("unexpected end of stream") || m.contains("stream was reset")
                    || m.contains("connection reset") || m.contains("broken pipe")
                    || m.contains("protocol error")) return true;
            t = t.getCause();
        }
        return false;
    }

    /** 真正的网络取数。get() 负责分流、预热命中、然后调它。 */
    private static byte[] fetchUncached(String url, String userFacingPath, SiteProfile profile) throws Exception {
        // 目录请求只走一次统一的重试策略，避免叠加下面的封面降级。
        if (CatalogBudget.current() != null) return getRaw(url, null, 0, profile, null);
        log("GET " + hostOfUrl(url));
        Exception first = null;
        try {
            return getWith(client(profile), url, profile);
        } catch (Exception e) {
            // 这里必须是 Exception，不能是 IOException。
            //
            // getWith → rawWith 的签名是 `throws Exception`，它会把 OkHttp 的错误
            // 包成 java.lang.Exception 再抛出来。原来 catch IOException 永远不命中，
            // 于是「降级重试」这条路径**一次都没执行过** —— 日志里只有
            // `cap=home fail: unexpected end of stream`，从来没有「降级 HTTP/1.1」。
            // 快速切页时每个请求都撞一次、每次都直接失败，用户看到的就是卡住。
            if (!isStreamBreak(e)) throw e;
            log("链路中断，尝试 HTTP/1.1 " + hostOfUrl(url));
            first = e;
        }
        // 降级之后再给两次机会。
        //
        // 2026-10-19 真机实测：`unexpected end of stream` 在 5G 上会连着出现
        // （一次测试里 4 个请求中了 3 个）。只降级一次的话，第二次又撞上同一条
        // 死链路就直接报「AGE动漫 请求失败」，用户看到的是内容停在缓存不再更新 ——
        // 体感就是「点了没反应」。
        //
        // 中间让出 120ms：坏连接要一点时间才会被 OkHttp 的连接池剔掉，
        // 立刻重试大概率还是它。
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return getWith(http1Client(profile), url, profile);
            } catch (Exception e) {
                boolean last = attempt == 1;
                log("HTTP/1.1 重试 " + (attempt + 1) + " 失败：" + e.getClass().getSimpleName() + (last ? "（放弃）" : ""));
                if (first == null) first = e;
                if (last || !isStreamBreak(e)) throw e;
                try {
                    Thread.sleep(120);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        // **不要把原因吃掉。** 原来这条只写 URL，线上 313 条「请求失败：https://…」
        // 翻遍数据库只看到 code=IOException，分不清是超时、被 RST、还是 TLS 失败。
        // 现在带上原始异常的类名和 message（一次重试链可能有多条，取第一条）。
        throw new IOException("请求失败：" + userFacingPath + "（" + describe(first) + "）", first);
    }

    /** 把异常压成「类名: message」，给上报和日志用。null 安全。 */
    static String describe(Throwable error) {
        if (error == null) return "原因不明";
        String name = error.getClass().getSimpleName();
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return name;
        // 有些 message 已经自带类名（OkHttp 的 "java.net.SocketTimeoutException: timeout"），
        // 别拼成两遍。
        if (message.startsWith(name)) return message;
        return name + ": " + message;
    }

    private static byte[] getWith(OkHttpClient http, String url, SiteProfile profile) throws Exception {
        return getWith(http, url, null, profile, null);
    }

    static byte[] getRaw(String url, java.util.Map<String, String> headers, int timeoutSeconds,
                         SiteProfile profile) throws Exception {
        return getRaw(url, headers, timeoutSeconds, profile, null);
    }

    /** 使用当前源的 DNS 和请求头，可选收集 Set-Cookie。 */
    static byte[] getRaw(String url, java.util.Map<String, String> headers, int timeoutSeconds,
                         SiteProfile profile, java.util.Map<String, String> cookieOut) throws Exception {
        log("GET " + hostOfUrl(url));
        OkHttpClient http = client(profile);
        if (timeoutSeconds > 0) {
            // 必须从现有 client 派生（newBuilder 继承拦截器/连接池），只覆写超时。
            // 裸 new Builder 会把重定向链记录拦截器丢掉，撞环时只剩数字没有路径。
            http = http.newBuilder()
                    .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .build();
        }
        try {
            return getWith(http, url, headers, profile, cookieOut);
        } catch (IOException e) {
            if (CatalogBudget.current() != null || !isStreamBreak(e)) throw e;
            log("链路中断，尝试 HTTP/1.1 " + hostOfUrl(url));
            OkHttpClient h1 = http.newBuilder()
                    .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                    .build();
            return getWith(h1, url, headers, profile, cookieOut);
        }
    }

    private static byte[] getWith(OkHttpClient http, String url, java.util.Map<String, String> headers,
                                  SiteProfile profile, java.util.Map<String, String> cookieOut) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, profile, url);
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        // 不要压缩。这条链路本来就慢，多一次解压不值当，也让响应体大小可预期。
        Request request = builder.header("Accept-Encoding", "identity").build();
        try {
            CatalogBudget budget = CatalogBudget.current();
            return budget == null ? rawWith(http, request, url, cookieOut)
                    : catalogRequest(http, request, url, cookieOut, budget);
        } catch (IOException error) {
            throw withRedirectHint(error);
        }
    }

    /**
     * 给「重定向撞上限」那条错误补一句人话，其余原样返回。
     *
     * OkHttp 抛 `ProtocolException("Too many follow-up requests: 21")` — 只有数字。
     * 线上 74 条全是这个形态，既看不出绕去哪，也分不清是站点在环、还是我们把
     * Host/Referer 发错了触发了循环。拦截器已经记下每一跳，这里把它们拼进去。
     */
    private static java.io.IOException withRedirectHint(java.io.IOException error) {
        String hint = describeRedirects();
        if (hint.isEmpty()) return error;
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (message.contains("重定向环")) return error;
        return new java.io.IOException(message + hint, error);
    }


    /**
     * 记住 application context —— 磁盘缓存要用它。幂等，每次启动调一次即可。
     */
    public static void init(Context context) {
        if (context != null && appContext == null) {
            appContext = context.getApplicationContext();
            AiiHttpDns.init(appContext);
        }
    }

    /**
     * 后台预热首屏（实现与踩过的坑见 {@link AiiHttpCache}）。
     */
    public static void warmup(final SiteProfile profile) {
        if (profile == null || appContext == null) return;
        AiiHttpCache.warmup(profile, new AiiHttpCache.Fetcher() {
            @Override public byte[] fetch(String url, SiteProfile p) throws Exception {
                return CatalogBudget.start(0, true).run(() -> fetchUncached(url, hostOfUrl(url), p));
            }
        });
    }

    /**
     * 换源之后必须调一次：把**绑在源上**的进程内状态全部作废。
     *
     * <p>预热／在飞那两摊在 {@link AiiHttpCache#reset}，这里只负责连接池 —— 那个
     * client 把 profile 捕获进去了（见 {@code client()}），不清就还连着旧源。
     */
    public static void resetForSourceChange() {
        int[] cleared = AiiHttpCache.reset();
        clearConnections();
        log("换源：清掉预热 " + cleared[1] + " 条、在飞 " + cleared[0] + " 条，连接池作废");
    }

    static synchronized void clearConnections() {
        for (OkHttpClient client : CLIENTS.values()) client.connectionPool().evictAll();
        CLIENTS.clear();
    }

    /**
     * 钉死 IP 的直连 GET —— DNS rebinding 防护的接口侧。
     *
     * <p>调用方先在受控环境解析一次域名，把拿到的地址组钉进来；这条请求的 DNS
     * 只会答出这组地址，连接建立前后都<b>不存在第二次解析</b>，域名被污染/被
     * rebinding 也劫不走流量。
     *
     * <p>行为边界（与 {@link #getRaw} 家族刻意不同，别顺手抹平）：
     * <ul>
     *   <li><b>只走直连</b>：代理摘掉 —— 钉死 IP 本身就是「认定了这条直连路径」；</li>
     *   <li>失败直接抛，禁止回退到重新解析域名的请求。</li>
     *   <li>超时沿用 getRaw 默认（连接 8s / 读 15s），源声明的响应头模板不套
     *       （调用方无源上下文）；防盗链所需的 Referer 由调用方经
     *       {@code extraHeaders} 自带 —— 与 getRaw 收 headers 的方式一致，
     *       同名头后者覆盖。</li>
     * </ul>
     *
     * @param extraHeaders 逐条挂到请求上（与 getRaw 同语义），null/空 = 不加
     * @param pinnedAddrs  受控解析得到的地址组，空/null 直接拒绝
     */
    public static byte[] getRawPinned(String url, java.util.Map<String, String> extraHeaders,
                                      java.net.InetAddress[] pinnedAddrs) throws Exception {
        if (pinnedAddrs == null || pinnedAddrs.length == 0) {
            throw new IOException("钉死地址为空，拒绝请求：" + hostOfUrl(url));
        }
        log("GET(pinned) " + hostOfUrl(url)
                + "（钉死 " + pinnedAddrs.length + " 个地址，只走直连、失败即抛）");
        return rawWith(pinnedDirectClient(pinnedAddrs), pinnedRequest(url, extraHeaders), url);
    }

    /** 两参便捷版：不带额外请求头。保住跨模块约定的短签名。 */
    public static byte[] getRawPinned(String url, java.net.InetAddress[] pinnedAddrs) throws Exception {
        return getRawPinned(url, null, pinnedAddrs);
    }

    /** 钉死请求的统一构造：identity 头 + 调用方的额外头（合并语义同 getRaw）。包内可见给单测。 */
    static Request pinnedRequest(String url, java.util.Map<String, String> extraHeaders) {
        Request.Builder builder = new Request.Builder().url(url)
                .header("Accept-Encoding", "identity");
        if (extraHeaders != null) {
            for (java.util.Map.Entry<String, String> e : extraHeaders.entrySet()) {
                builder.header(e.getKey(), e.getValue());
            }
        }
        return builder.build();
    }

    /**
     * 钉死 IP 的直连 client：DNS 对任何域名都答出恰好这组地址，代理摘掉。
     *
     * <p>从缓存 client 派生（newBuilder 共享连接池和重定向记录拦截器，参照
     * {@link #getRaw} 的 h1 降级写法）。**不进 CLIENTS 缓存**：不同调用方的钉死
     * 地址组各不相同，缓存键表达不了这个维度。
     *
     * <p>包内可见：单测直接验证「DNS 只答钉死地址」「不挂代理」两条。
     */
    static OkHttpClient pinnedDirectClient(java.net.InetAddress[] pinnedAddrs) {
        final java.util.List<InetAddress> pinned = java.util.Arrays.asList(pinnedAddrs);
        Dns pinnedDns = new Dns() {
            @Override public List<InetAddress> lookup(String hostname) {
                return pinned;
            }
        };
        return clientFor(false, CONNECT_TIMEOUT, READ_TIMEOUT, null)
                .newBuilder()
                .proxy(Proxy.NO_PROXY)
                .dns(pinnedDns)
                .build();
    }

    /**
     * 朴素的 GET，不带 profile、不走 DoH、不套 headers 模板。
     *
     * 给 CMS 适配器用：那边要拼自己的查询参数，也不该继承「我们站点」的请求头。
     * DNS 走系统 —— CMS 地址是用户自己填的，我们没有它的 DoH 配置。
     */
    /**
     * 强行走 HTTP/1.1 的朴素 GET，**不尝试 HTTP/2**。
     *
     * 给探针用：mrds66 的 HTTP/2 会被反复重置，OkHttp 降级过程要花掉整个超时窗口，
     * 导致探针在 20 秒内永远完不成。直接走 h1 省掉这一轮折腾。
     */
    public static byte[] getRawHttp1(String url, int timeoutSeconds) throws Exception {
        log("GET(h1) " + hostOfUrl(url));
        Request request = new Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .build();
        return rawWith(plainHttp1Client(timeoutSeconds), request, url);
    }

    public static byte[] getRaw(String url, int timeoutSeconds) throws Exception {
        return getRaw(url, null, timeoutSeconds);
    }

    /** 只供原有降级入口使用。钉死 IP、探针和 Range 仍直接调用 rawWith。 */
    private static byte[] rawWithFallback(OkHttpClient http, Request request, String url,
                                          java.util.Map<String, String> cookieOut,
                                          Supplier<OkHttpClient> legacyHttp1) throws IOException {
        CatalogBudget budget = CatalogBudget.current();
        if (budget == null) {
            try {
                return rawWith(http, request, url, cookieOut);
            } catch (IOException e) {
                if (!isStreamBreak(e)) throw e;
                log("链路中断，尝试 HTTP/1.1 " + hostOfUrl(url));
                return rawWith(legacyHttp1.get(), request, url, cookieOut);
            }
        }

        return catalogRequest(http, request, url, cookieOut, budget);
    }

    private static byte[] catalogRequest(OkHttpClient http, Request request, String url,
                                         java.util.Map<String, String> cookieOut, CatalogBudget budget) throws IOException {
        if (budget.isBackground() || !"GET".equals(request.method())) {
            return catalogAttempt(http.newBuilder().retryOnConnectionFailure(false).build(),
                    request, url, cookieOut, budget);
        }
        long left = budget.requireMs();
        // 短预算优先留给首轮。时间充足时为重连预留退避、调度和至少一秒的请求窗口。
        CatalogBudget first = left >= MIN_RETRY_MS + RETRY_RESERVE_MS
                ? budget.withDeadline(budget.deadline - TimeUnit.MILLISECONDS.toNanos(RETRY_RESERVE_MS))
                : budget;
        try {
            return catalogAttempt(http, request, url, cookieOut, first);
        } catch (IOException e) {
            if (!isStreamBreak(e) || budget.requireMs() < RETRY_BACKOFF_MS + MIN_RETRY_MS) throw e;
            try {
                Thread.sleep(RETRY_BACKOFF_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw budget.expired();
            }
            if (budget.requireMs() < MIN_RETRY_MS) throw e;
            // newBuilder 默认共享旧池。只隔离本次重连，保留源 DNS 和拦截器，用完即关。
            OkHttpClient fresh = http.newBuilder()
                    .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                    .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                    .build();
            log((budget.isPlayback() ? "播放解析" : "目录") + " GET 重试 HTTP/1.1 host=" + request.url().host());
            return catalogAttempt(fresh, request, url, cookieOut, budget);
        }
    }

    private static byte[] rawWith(OkHttpClient http, Request request, String url) throws Exception {
        return rawWith(http, request, url, null);
    }

    private static byte[] rawWith(OkHttpClient http, Request request, String url,
                                  java.util.Map<String, String> cookieOut) throws IOException {
        CatalogBudget budget = CatalogBudget.current();
        if (budget == null) return read(http.newCall(request), cookieOut, url, null);
        return catalogAttempt(http, request, url, cookieOut, budget);
    }

    private static byte[] catalogAttempt(OkHttpClient http, Request request, String url,
                                         java.util.Map<String, String> cookieOut, CatalogBudget budget) throws IOException {
        budget.requireMs();
        NetworkTrace trace = new NetworkTrace(request);
        okhttp3.Call call = http.newBuilder().eventListener(trace).build().newCall(request);
        java.util.Map<String, String> cookies = cookieOut == null ? null : new java.util.HashMap<>();
        try {
            byte[] bytes = budget.attempt(() -> {
                call.timeout().timeout(CatalogBudget.current().requireMs(), TimeUnit.MILLISECONDS);
                return read(call, cookies, url, trace);
            });
            if (cookies != null) cookieOut.putAll(cookies);
            trace.record(null);
            return bytes;
        } catch (Exception error) {
            call.cancel();
            trace.record(error);
            if (error instanceof java.io.InterruptedIOException) throw budget.expired();
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("内容请求失败", error);
        }
    }

    private static byte[] read(okhttp3.Call call, java.util.Map<String, String> cookieOut,
                               String url, NetworkTrace trace) throws IOException {
        try (Response response = call.execute()) {
            harvestCookies(response, cookieOut);
            int code = response.code();
            if (trace != null) {
                trace.status = code;
                trace.stage = "response_headers";
            }
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code + (trace == null ? " @ " + url : ""));
            ResponseBody body = response.body();
            if (trace != null) trace.stage = "response_body";
            return body == null ? new byte[0] : body.bytes();
        }
    }

    private static final java.util.regex.Pattern CONNECT_CODE = java.util.regex.Pattern.compile(
            "Unexpected response code for CONNECT: (\\d{3})\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    static int proxyStatus(Throwable error) {
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            String message = error.getMessage();
            if (message == null) continue;
            if (message.contains("Failed to authenticate with proxy")) return 407;
            java.util.regex.Matcher match = CONNECT_CODE.matcher(message);
            if (match.find()) return Integer.parseInt(match.group(1));
        }
        return 0;
    }

    /** 只记录观测到的阶段。无响应的断流不能据此归因给服务端。 */
    static final class NetworkTrace extends okhttp3.EventListener {
        final long started = System.nanoTime();
        final String host;
        volatile String stage = "dispatch";
        volatile String protocol = "-";
        volatile int status;

        NetworkTrace(Request request) { host = request.url().host(); }

        @Override public void dnsStart(okhttp3.Call call, String name) { stage = "dns"; }
        @Override public void connectStart(okhttp3.Call call, java.net.InetSocketAddress address, Proxy proxy) {
            stage = proxy.type() == Proxy.Type.DIRECT ? "connect" : "proxy_connect";
        }
        @Override public void secureConnectStart(okhttp3.Call call) { stage = "tls"; }
        @Override public void connectionAcquired(okhttp3.Call call, okhttp3.Connection connection) {
            protocol = connection.protocol().toString();
            stage = "request";
        }
        @Override public void requestHeadersEnd(okhttp3.Call call, Request request) {
            stage = request.body() == null ? "response_headers" : "request_body";
        }
        @Override public void requestBodyEnd(okhttp3.Call call, long count) { stage = "response_headers"; }

        String summary(Exception error) {
            int tunnel = proxyStatus(error);
            String result = error == null ? "ok" : tunnel != 0 || status == 407 ? "proxy_rejected" : status >= 500 ? "server_http"
                    : status >= 400 ? "http_rejected" : error instanceof java.io.InterruptedIOException
                    ? "timeout" : isStreamBreak(error) ? "stream_break" : "transport";
            return "host=" + host + " protocol=" + protocol + " stage=" + stage + " status=" + status
                    + (tunnel == 0 ? "" : " proxyStatus=" + tunnel)
                    + " result=" + result + " ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    + (error == null ? "" : " error=" + error.getClass().getSimpleName());
        }

        void record(Exception error) { log(summary(error)); }
    }

    /**
     * 把响应里的 {@code Set-Cookie} 收进 {@code cookieOut}（键=名字，值=值，不含属性段）。
     *
     * <p>从 {@link #rawWith} 里搬出来的：GET 和 POST 都需要这段，而它的边界条件
     * （没有等号的行、名字为空的行）值得只写一遍。搬的时候<strong>逻辑一个字没动</strong>
     * —— 顺序、trim、取第一个分号前的那截，全都和原来那条内联循环一样：
     * 同名的多条 {@code Set-Cookie} 后者覆盖前者，{@code Path} / {@code Max-Age}
     * 这些属性一律不要（调用方拼请求头时只认 {@code name=value}）。
     *
     * @param cookieOut 为 null 就什么都不做（不需要 cookie 的调用方不用为此付出代价）
     */
    private static void harvestCookies(Response response, java.util.Map<String, String> cookieOut) {
        if (cookieOut == null || response == null) return;
        for (String line : response.headers("Set-Cookie")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String name = line.substring(0, eq).trim();
            String rest = line.substring(eq + 1);
            int semi = rest.indexOf(';');
            String value = (semi >= 0 ? rest.substring(0, semi) : rest).trim();
            if (name.length() > 0) cookieOut.put(name, value);
        }
    }

    /**
     * 带自定义头的朴素 GET。播放层解析要用它取播放页（对面按 User-Agent 分流）。
     */
    public static byte[] getRaw(String url, java.util.Map<String, String> headers, int timeoutSeconds) throws Exception {
        return getRaw(url, headers, timeoutSeconds, (java.util.Map<String, String>) null);
    }

    /**
     * 带自定义头的朴素 GET，**顺手把响应的 `Set-Cookie` 收进 `cookieOut`**。
     *
     * 降级重试行为与三参重载一致，额外回传一份
     * cookie。给「需要先拿一个站点下发的标记，再带着它重新请求」的适配器用。
     */
    public static byte[] getRaw(String url, java.util.Map<String, String> headers, int timeoutSeconds,
                                java.util.Map<String, String> cookieOut) throws Exception {
        Request.Builder builder = new Request.Builder().url(url).header("Accept-Encoding", "identity");
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        log("GET " + hostOfUrl(url));
        return rawWithFallback(plainClient(timeoutSeconds), builder.build(), url, cookieOut,
                () -> plainHttp1Client(timeoutSeconds));
    }

    /**
     * 表单体的朴素 POST。
     *
     * 播放层的解析接口要带 Video-Parse-Sign / -Time / -Uuid / -Version 这几个自定义头，
     * 而直连会被浏览器的 CORS 预检拦下 —— 对面只回 access-control-allow-origin，
     * 没有 access-control-allow-headers，自定义头过不去。OkHttp 不受同源策略管，走这里。
     */
    public static byte[] postFormRaw(String url, String formBody,
                                     java.util.Map<String, String> headers, int timeoutSeconds) throws Exception {
        return postFormRaw(url, formBody, headers, timeoutSeconds, null, null);
    }

    /**
     * 表单体的朴素 POST，**外加把响应的 `Set-Cookie` 收进 `cookieOut`**。
     *
     * 与四参那个重载行为完全一致（同样的表单 MediaType、同样的 h2→h1 降级），
     * 只多回一份 cookie。给「POST 一次就能拿到游客标记」的站用 —— 91porn 那种
     * 首次不带标记的 GET 会回一份<strong>随机内容</strong>，白白多跑一次请求；
     * 换成 POST 拿标记就不用为了 headers 再取一遍正文。
     */
    public static byte[] postFormRaw(String url, String formBody,
                                     java.util.Map<String, String> headers, int timeoutSeconds,
                                     java.util.Map<String, String> cookieOut) throws Exception {
        return postFormRaw(url, formBody, headers, timeoutSeconds, cookieOut, null);
    }

    public static byte[] postFormRaw(String url, String formBody,
                                     java.util.Map<String, String> headers, int timeoutSeconds,
                                     java.util.Map<String, String> cookieOut, SiteProfile profile) throws Exception {
        okhttp3.RequestBody payload = okhttp3.RequestBody.create(
                formBody == null ? "" : formBody,
                okhttp3.MediaType.parse("application/x-www-form-urlencoded; charset=UTF-8"));
        Request.Builder builder = new Request.Builder().url(url).post(payload).header("Accept-Encoding", "identity");
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        log("POST " + hostOfUrl(url));
        return rawWithFallback(postClient(false, timeoutSeconds, profile), builder.build(), url, cookieOut,
                () -> postClient(true, timeoutSeconds, profile));
    }

    /**
     * 带 Range 的朴素 GET。用来验直链：音频动辄几十 MB，只要前 1KB 判断格式。
     */
    public static byte[] getRawRange(String url, long from, long to,
                                     java.util.Map<String, String> headers, int timeoutSeconds) throws Exception {
        Request.Builder builder = new Request.Builder().url(url)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=" + from + "-" + to);
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        log("GET(range) " + hostOfUrl(url));
        return rawWith(plainHttp1Client(timeoutSeconds), builder.build(), url);
    }

    /**
     * JSON 体的朴素 POST。
     *
     * AList / OpenList 那套接口（`/api/fs/list`、`/api/fs/get`、`/api/fs/search`）
     * 只收 `application/json` —— 表单体过去它会当成空对象，返回「path 不能为空」。
     */
    public static byte[] postJsonRaw(String url, String json,
                                     java.util.Map<String, String> headers, int timeoutSeconds) throws Exception {
        return postJsonRaw(url, json, headers, timeoutSeconds, null, null);
    }

    /**
     * JSON 体的朴素 POST，**外加把响应的 `Set-Cookie` 收进 `cookieOut`**。
     *
     * 与四参那个重载行为完全一致（同样的 `application/json` MediaType、同样的
     * h2→h1 降级），只多回一份 cookie。AList/OpenList 的接口本身不带 cookie，
     * 但同一条链路上偶尔会有前置的鉴权/限流网关往里塞标记，统一走这条口径
     * 能给 spider 侧省掉「POST 拿不到 cookie」这个特例。
     */
    public static byte[] postJsonRaw(String url, String json,
                                     java.util.Map<String, String> headers, int timeoutSeconds,
                                     java.util.Map<String, String> cookieOut) throws Exception {
        return postJsonRaw(url, json, headers, timeoutSeconds, cookieOut, null);
    }

    public static byte[] postJsonRaw(String url, String json,
                                     java.util.Map<String, String> headers, int timeoutSeconds,
                                     java.util.Map<String, String> cookieOut, SiteProfile profile) throws Exception {
        okhttp3.RequestBody payload = okhttp3.RequestBody.create(
                json == null ? "{}" : json,
                okhttp3.MediaType.parse("application/json; charset=UTF-8"));
        Request.Builder builder = new Request.Builder().url(url).post(payload)
                .header("Accept-Encoding", "identity");
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        log("POST " + hostOfUrl(url));
        return rawWithFallback(postClient(false, timeoutSeconds, profile), builder.build(), url, cookieOut,
                () -> postClient(true, timeoutSeconds, profile));
    }

    /**
     * 任意字节体的 POST，`Content-Type` 由调用方给。
     *
     * <p>给 protobuf / MessagePack 这类<b>二进制</b>请求体用。已有的
     * {@link #postFormRaw} 和 {@link #postJsonRaw} 都只收 `String`，OkHttp 会把
     * 它按 MediaType 里的 charset 重新编码一遍 —— 二进制体走那两条路必然被改写。
     *
     * <p>agedm 的解析门 `POST /report-uuid/&lt;uuid&gt;` 只认
     * `application/x-protobuf` 的原始字节（字段 1 = Params 的 hex 串）。实测把
     * 同一个 Params 用表单体发过去，服务器不报错，而是回 `Code=6` 和一段 3 秒
     * 广告片 —— 拿得到 200、拿得到可播放地址，只有内容不对，属于最难查的那类。
     */
    public static byte[] postRawBytes(String url, byte[] body, String contentType,
                                      java.util.Map<String, String> headers, int timeoutSeconds,
                                      java.util.Map<String, String> cookieOut, SiteProfile profile) throws Exception {
        okhttp3.RequestBody payload = okhttp3.RequestBody.create(
                body == null ? new byte[0] : body,
                okhttp3.MediaType.parse(contentType == null || contentType.isEmpty()
                        ? "application/octet-stream" : contentType));
        Request.Builder builder = new Request.Builder().url(url).post(payload)
                .header("Accept-Encoding", "identity");
        if (headers != null) {
            for (java.util.Map.Entry<String, String> e : headers.entrySet()) builder.header(e.getKey(), e.getValue());
        }
        log("POST(bytes " + (body == null ? 0 : body.length) + ") " + hostOfUrl(url));
        return rawWithFallback(postClient(false, timeoutSeconds, profile), builder.build(), url, cookieOut,
                () -> postClient(true, timeoutSeconds, profile));
    }

    // ── 客户端工厂（唯一一处）────────────────────────────────────────

    /** 客户端按协议、超时和源 DNS 配置隔离。 */
    private static final java.util.Map<String, OkHttpClient> CLIENTS =
            new java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>();

    /**
     * 建一个客户端。
     *
     * @param http1     只谈 HTTP/1.1（h2 被中间设备重置时的兜底）
     * @param dns       null 表示用 OkHttp 默认解析；和别的实现不共用缓存
     */
    private static synchronized OkHttpClient clientFor(boolean http1, int connectSeconds, int readSeconds,
                                          Dns dns) {
        String key = (http1 ? "h1" : "h2")
                + "|" + connectSeconds + "/" + readSeconds
                // DNS 身份要带全：SmartDns 按 profile 的 fingerprint 区分，
                // 只记类名的话不同源的钉死 hosts / DoH 配置会互相串。
                + "|" + (dns == null ? "system" : AiiHttpDns.identity(dns));
        OkHttpClient hit = CLIENTS.get(key);
        if (hit != null) return hit;

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(connectSeconds, TimeUnit.SECONDS)
                .readTimeout(readSeconds, TimeUnit.SECONDS);
        if (http1) builder.protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1));
        if (dns != null) builder.dns(dns);
        // 把重定向链记下来。OkHttp 撞到 20 跳上限时抛的是
        // 「Too many follow-up requests: 21」—— 一句只有数字、没有地址的话，
        // 线上 74 条全是这个形态，翻数据库也看不出绕去了哪。
        //
        // 这个拦截器只做观测、不改行为：记下每一跳的地址，撞环时把整条链
        // 塞进异常消息。**上限保持 OkHttp 默认的 20**——真正的环多半是站点
        // 自己的配置问题，放宽只会让用户多等，看不出来才是要修的。
        builder.addInterceptor(new okhttp3.Interceptor() {
            @Override
            public okhttp3.Response intercept(okhttp3.Interceptor.Chain chain) throws java.io.IOException {
                okhttp3.Response response = chain.proceed(chain.request());
                if (response.isRedirect()) {
                    String from = chain.request().url().host();
                    String to = hostOfUrl(response.header("Location", ""));
                    String hop = from + " → " + to;
                    java.util.ArrayList<String> hops = REDIRECT_CHAIN.get();
                    hops.add(hop);
                    if (hops.size() > 24) hops.remove(0);
                    log("重定向 " + hop);
                }
                return response;
            }
        });
        OkHttpClient built = builder.build();
        CLIENTS.put(key, built);
        return built;
    }

    /**
     * 最近这条请求链上的重定向，只用来在撞环时补一句可读的说明。
     *
     * 用 ThreadLocal 而不是全局：并发请求各自成链，混在一起就分不清谁绕谁。
     * 进出配对由 {@link #describeRedirects} 负责清理。
     */
    private static final ThreadLocal<java.util.ArrayList<String>> REDIRECT_CHAIN =
            new ThreadLocal<java.util.ArrayList<String>>() {
                @Override
                protected java.util.ArrayList<String> initialValue() {
                    return new java.util.ArrayList<String>();
                }
            };

    /**
     * 把「绕了哪几跳」写进人话。没绕就返回空串。
     *
     * OkHttp 的原话 `Too many follow-up requests: 21` 只说数字，运维看到它
     * 既不知道绕去哪、也不知道是不是自己发错了 Host。补一句能直接看见。
     */
    // ── 只给单测用的两个口子 ───────────────────────────────────────────
    // 重定向链是 ThreadLocal，单测里要能造链、也能清干净。

    static void clearRedirectsForTest() {
        REDIRECT_CHAIN.get().clear();
    }

    static void noteRedirectForTest(String from, String to) {
        REDIRECT_CHAIN.get().add(from + " → " + to);
    }

    static String describeRedirects() {
        java.util.ArrayList<String> chain = REDIRECT_CHAIN.get();
        try {
            if (chain == null || chain.isEmpty()) return "";
            int n = Math.min(chain.size(), 3);
            StringBuilder sb = new StringBuilder("（重定向环：");
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append("；");
                sb.append(chain.get(i));
            }
            if (chain.size() > n) sb.append("；…共 ").append(chain.size()).append(" 跳");
            return sb.append("）").toString();
        } finally {
            if (chain != null) chain.clear();
        }
    }

    /** 主客户端：带 AiiHttpDns（DoH + 配置钉死的地址）。 */
    private static OkHttpClient client(SiteProfile profile) {
        return clientFor(false, CONNECT_TIMEOUT, READ_TIMEOUT, AiiHttpDns.dns(profile));
    }

    /** 主客户端的 HTTP/1.1 变体。 */
    private static OkHttpClient http1Client(SiteProfile profile) {
        return clientFor(true, CONNECT_TIMEOUT, READ_TIMEOUT, AiiHttpDns.dns(profile));
    }

    /** 朴素客户端：指定超时、不带 AiiHttpDns。 */
    private static OkHttpClient plainClient(int timeoutSeconds) {
        return clientFor(false, timeoutSeconds, timeoutSeconds, null);
    }

    /** 朴素客户端的 HTTP/1.1 变体。 */
    private static OkHttpClient plainHttp1Client(int timeoutSeconds) {
        return clientFor(true, timeoutSeconds, timeoutSeconds, null);
    }

    private static OkHttpClient postClient(boolean http1, int timeoutSeconds, SiteProfile profile) {
        return clientFor(http1, timeoutSeconds, timeoutSeconds,
                profile == null ? null : AiiHttpDns.dns(profile));
    }

    /**
     * 请求头模板来自 site-default.json 的 headers，{@code {origin}} 换成<b>源自己</b>的域名。
     *
     * <p>2026-10-19 真机踩到：这里原来换的是<b>目标 URL</b> 的 origin。取封面时目标
     * 变成图床 {@code fourhoi.com}，于是 {@code Referer} 发的是 {@code https://fourhoi.com/}，
     * 而图床的防盗链只认站点域 —— 实测 {@code Referer: https://missav.live/…} → 200，
     * {@code https://fourhoi.com/} → 403，{@code Referer: /} → 403。okhttp 报的就是这个 403，
     * 看着像「被墙」，其实是自己把源发错了。
     *
     * <p>源没声明 origin（spider 源就是这样，站点域写在 js 里）时退回目标 URL 的 origin。
     */
    private static void applyHeaders(Request.Builder builder, SiteProfile profile, String url) {
        // 唯一实现在 Outbound —— 中继（播放取流）和这里共用同一份模板，
        // 免得两处判据慢慢分叉（2026-10-21 的 Pornhub 分片 403 就是这么来的）。
        Outbound.applyHeaders(builder, profile, url);
    }

    private static String hostOfUrl(String url) {
        return Outbound.hostOf(url);
    }




    /**
     * 包内可见 —— 适配器也要往这条流里写（比如抓取失败、采集站匹配不上，
     * 都要留痕）。用同一个 tag 是为了在 logcat 里能按时间顺序对照
     * 「适配器说了什么」和「HTTP 发了什么」，分成两个 tag 会乱。
     */
    static void log(String message) {
        try { android.util.Log.d("AIIvideo", "[http] " + message); } catch (Throwable ignored) {}
    }
}
