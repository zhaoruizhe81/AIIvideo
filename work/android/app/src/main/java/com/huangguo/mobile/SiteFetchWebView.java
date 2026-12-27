package com.huangguo.mobile;

import android.app.Activity;
import android.util.Log;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 站点侧的隐藏 WebView —— 在真浏览器内核里过 Cloudflare，再做同源 fetch。
 *
 * ══ 为什么需要它 ══════════════════════════════════════════════════════
 * missav.live 全站（页面和 /api/* 一起）挂在 Cloudflare 的 JS 挑战后面。
 * 2026-10-18 在本机实测过四条路，全部 403：
 *
 * <pre>
 *   curl + 完整浏览器头                        → 403 Just a moment
 *   curl + 换成安卓 Chrome 的 UA               → 403
 *   curl + 从真 Chrome 里偷出来的 cf_clearance  → 403
 *   okhttp（本 App 的默认出口）                 → 403
 * </pre>
 *
 * <b>把浏览器 cookie 喂给 okhttp 依然过不去</b>，这是最容易走错的一步：
 * {@code cf_clearance} 不只是个 token，它绑的是<b>发出请求那台的 TLS 指纹</b>
 * （JA3/JA4 —— ClientHello 里的密码套件、扩展、曲线顺序）。curl 和 okhttp 的
 * ClientHello 和 Chrome 不一样，云端算出来的指纹对不上就再挑战一次，
 * 而且是每次请求都重新判。所以「先拿 cookie 再走 okhttp」这条路在代码上写得通，
 * 在协议上是死的 —— 别再往那个方向试了。
 *
 * 唯一能过盾的执行环境就是真 WebView：那个挑战本身就是靠跑一段 JS 过的。
 *
 * ══ 为什么不复用 MainActivity 那个 WebView ════════════════════════════
 * 主 WebView 的 origin 是 {@code https://appassets.androidplatform.net}
 * （见 MainActivity onCreate 里的 WebViewAssetLoader），那是我们自己的页面。
 * missav 的页面必须<b>同源</b>才能读到自己的 cookie、能免 CORS 地 fetch ——
 * 而它和 appassets 不同源。所以只能另起一个 WebView，独立 origin。
 *
 * ══ 这东西怎么活 ══════════════════════════════════════════════════════
 * 主进程把页面挂进 Activity 的 decor View 里（<b>1×1 像素、GONE、不参与布局</b>），
 * 子进程用 Application 上下文创建无窗口页面。两条通道各自复用，渲染退出后按需重建。
 * Activity onDestroy 时必须 {@link #shutdown()}，
 * 否则渲染进程会一直挂着，定时器和视频缓冲都不退。
 *
 * ══ 线程模型 ═══════════════════════════════════════════════════════════
 * 调用方在 {@code AiiHttp} 的工作线程上（后台线程），所以：
 * <ul>
 *   <li>所有 WebView/UI 操作 → post 到主线程</li>
 *   <li>等待结果 → 只阻塞调用线程</li>
 *   <li>永不反向阻塞主线程（主线程正忙着跑那个 WebView，堵它等于自己等自己）</li>
 * </ul>
 *
 * ══ 用法 ══════════════════════════════════════════════════════════════
 * 只从后台线程调用：
 * <pre>
 *   String html = SiteFetchWebView.fetchPage("https://missav.live/cn/new");
 * </pre>
 */
final class SiteFetchWebView {

    private static final String TAG = "AIIvideo";
    private static final String LOG = "[site-wv] ";

    /**
     * 加载站点首页用于「过盾」的地址。
     *
     * 为什么是 {@code /dm539/cn/new}：这是站点的「最近更新」列表页，实测是
     * 全站里最轻的一页（12 张卡片，约 400KB），而详情页要塞 recommbee 追踪
     * 和一堆广告组件 —— 拿详情页去过盾明显更慢。
     */
    /**
     * 过盾用的页面现在是**源自己声明**的（{@code web.shield.warmup}）。
     *
     * <p>这里原来写死的是 {@code missav.live/dm539/cn/new} —— 壳知道某个源
     * 拿哪一页去过盾，接第二个盾后站点就得改 Java 发版。收回 {@link ShieldProfile}。
     */
    private static String warmupUrl() throws IOException {
        String url = ShieldProfile.warmup();
        if (url.length() == 0) {
            throw new IOException("这个源没有声明 web.shield.warmup，过盾没有入口页。"
                    + "源配置里补一条再试。");
        }
        return url;
    }

    /**
     * 「已经过了盾」的判定。
     *
     * <p><b>不能用状态码或标题</b> —— Cloudflare 挑战页返回的是 403 + 标题
     * 「Just a moment...」，两者都出现在挑战页上，不能当「还没过盾」的证据。
     *
     * <p><b>不能用 {@code .thumbnail}（2026-10-18 真机踩到）</b>：那是卡片容器，
     * 而卡片里第一样东西就是 {@code <img>}。这个 WebView 为了省流量开了
     * {@code setBlockNetworkImage(true)}，被拦掉的图片会让 Chromium 连卡片的
     * 插入都推迟 —— 于是网络其实通了（广告脚本 wheelroot 都加载出来了）、
     * 页面其实也过了盾，但 {@code document.querySelector('.thumbnail')} 一直返回
     * null，最后表现成「过盾 20 秒超时」。判据选在一个会被自己关掉的资源上，
     * 等于自己骗自己。
     *
     * <p>现在用两个判据（<b>都是对着抓下来的真实页面核过的</b>）：
     * <ul>
     *   <li>{@code html[lang]} —— 站点是 {@code <html lang="zh-Hans" data-immersive-translate-page-theme="light">}；
     *       挑战页的 {@code <html>} 上没有 lang。它最稳，因为 html 元素一定先被解析。</li>
     *   <li>{@code .grid} —— 列表页外层栅格（实测 1 个），纯 div，不依赖任何子资源。</li>
     * </ul>
     *
     * <p>一开始还想用 {@code html[data-missav]} 当「站点自己打的标记」，核 fixture
     * 才发现那个属性根本不存在（真实 html 标签是 {@code data-immersive-translate-page-theme}）。
     * 判据这种东西不能凭印象写，<b>必须对着抓下来的页面核一遍</b>。
     *
     * <p>仍然留着 {@code .thumbnail} 吗？不留。它就是被 blockNetworkImage 坑到的那一个，
     * 留着只会让人以为「没命中 .thumbnail 说明没过去」——而实际上它可能已经过去了。
     *
     * <p><b>2026-10-19 晚再修一次：判定不能只写 {@code html[lang]}。</b>
     * Cloudflare 的中文挑战页自己就是
     * {@code <html lang="zh-cn" dir="ltr"><head><title>请稍候…</title>}——
     * 它也有 lang，于是「过盾成功」在第 16 秒就命中，实际拿到的还是挑战页
     * （28956 字节，真页面是 199320 字节）。这就是连续几轮「过盾成功但没内容」
     * 的真正原因：判据命中的是挑战页本身。
     *
     * <p>现在只认站点自己的语言标记 {@code lang="zh-Hans"}（挑战页是 zh-cn）
     * 和列表栅格 {@code .grid}。两者的共同点是：只有真页面才有。
     */
    /**
     * 单次请求超时。
     *
     * 20 秒的由来：过盾本身 1.5~4 秒（慢的话十几秒），加上首屏加载。给太少会把
     * 「网络本来就慢」误判成「被墙了」；给太多会让用户在「设置源」那个按钮上
     * 干等 —— 那一步是「先探通再存」，慢到 40 秒以上用户会以为死机了。
     */
    private static final long TIMEOUT_MS = 45_000L;

    /** 过盾尝试次数。第二次几乎总能过 —— 挑战过一次 Cloudflare 就发了 clearance。 */
    private static final int PASS_ATTEMPTS = 2;

    /**
     * 硬编码的 UA，只在拿不到系统默认 UA 时兜底（见 {@link #chromeUa}）。
     *
     * <p>两个 WebView 共用同一份：Cloudflare 看到 WebView 默认 UA 里的
     * {@code ; wv)} 会把挑战判成「不支持的环境」，转圈永远不放行。
     */
    private static final String UA_CHROME =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36";

    /**
     * 过盾用的 UA：**系统默认 UA 剥掉 {@code ; wv)}**，不硬编码版本号。
     *
     * <p>2026-10-21 真机（dozagonza）：硬编码 {@code Chrome/130.0.0.0}，而设备
     * WebView 内核是更新的大版本。Cloudflare 会做 UA 与 JS 能力的一致性检查 ——
     * UA 说 130、实测能力不是 130，挑战页就永远停在「请稍候…」（中文版的
     * Just a moment），{@code awaitPass} 判据正确识别成没通过，45 秒 × 2 轮后超时。
     * 同一台机器同一网络下 Chrome 浏览器能打开，报的正是它自己的真实版本。
     *
     * <p>所以这里改成跟随内核：拿 {@code getUserAgentString()}，只做减法 ——
     * 去掉 {@code ; wv)} 和 {@code Version/4.0}（老 WebView 的前缀），剩下的
     * 就是这台设备真实的 Chrome UA。兜底才用 {@link #UA_CHROME}。
     */
    static String chromeUa(WebSettings s) {
        String ua;
        try {
            ua = s == null ? null : s.getUserAgentString();
        } catch (Throwable e) {
            ua = null;
        }
        if (ua == null || ua.length() == 0) return UA_CHROME;
        // WebView 的默认 UA 形如：
        //   … AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/141.0.7390.122 Mobile Safari/537.36
        // 去掉 wv 标记和 Version/4.0，就和一个正常的安卓 Chrome 一模一样。
        String out = ua.replace("; wv)", ")").replace("; wv ", " ");
        out = out.replaceAll("Version/\\d+\\.\\d+ ", "");
        return out.length() < 40 ? UA_CHROME : out;
    }

    /**
     * 没有 Activity 时的宿主上下文。
     *
     * <p>2026-10-19：spider 宿主搬进 {@code :spider} 独立进程之后，这个类在那边
     * 拿不到 {@code MainActivity.host}（跨进程的静态字段各是一份，子进程里恒 null），
     * 于是每次过盾都抛「界面还没起来」—— MissAV 首页直接挂。
     *
     * <p>headless WebView 不需要 decorView（{@code SpiderRuntime} 一直是这么跑的：
     * 不 attach 也能 loadUrl / evaluateJavascript，只是不渲染像素）。所以这里允许
     * 用 Application 上下文建一个不挂窗口的页面，过盾流程原样复用。
     */
    private static volatile android.content.Context appContext;

    /**
     * 主进程过盾后拿到的 cookie 快照，用来喂给 :spider 进程那个 WebView。
     *
     * <p>为什么必须这么做（2026-10-19 真机，根因）：两个进程的 WebView
     * <b>数据目录是分开的</b>（{@code setDataDirectorySuffix("spider")}，
     * Chromium 不允许同目录），所以 cookie 不共享；而子进程的 WebView 没有 window，
     * Cloudflare 挑战在那种环境里要跑 45 秒以上还是过不去。
     * 主进程有 Activity，同一个挑战 1.3 秒就过 —— 把那边的 {@code cf_clearance}
     * 搬过来，子进程就根本不用再挑战一次：clearance 绑的是 IP + TLS 指纹，
     * 两边都是同一台设备、同一个 WebView 内核，搬过来是有效的。
     */
    private static volatile String cookieHint = "";

    /** 子进程侧：主进程递过来的 cookie。 */
    static void setCookieHint(String raw) {
        cookieHint = raw == null ? "" : raw.trim();
        cookieApplied = false;
    }

    /** 已经往 CookieManager 写过就不要再写第二遍（会互相覆盖）。 */
    private static volatile boolean cookieApplied;

    /** :spider 进程随 Service 绑定 Application，销毁时传 null 并关闭两条通道。 */
    static synchronized void init(android.content.Context context) {
        android.content.Context next = context == null ? null : context.getApplicationContext();
        if (next == null || appContext != next) shutdown();
        appContext = next;
    }

    private static WeakReference<Activity> hostRef = new WeakReference<>(null);
    private static SiteFetchWebView instance;
    private static ImageChannel images;

    private final SiteFetchView view;
    private final SiteFetchDocument page;
    private final SiteFetchDocument warmupPage;
    private volatile boolean passed;

    /** 串行化 fetch：页面状态只有一份，并发请求会互相污染。 */
    private final Semaphore fetchLock = new Semaphore(1, true);

    /**
     * 串行化「过盾」。
     *
     * 单独一把锁而不是复用 fetchLock：过盾是<b>有状态</b>的，中途不能有别的
     * fetch 打进来把页面搅了；而且首次调用要跑完整套挑战流程，比普通 fetch 慢得多。
     */
    private final Semaphore passLock = new Semaphore(1, true);

    private SiteFetchWebView(Activity host) {
        view = new SiteFetchView(host, appContext, false);
        page = SiteFetchDocument.forWebView(view, 10, null);
        warmupPage = SiteFetchDocument.forWebView(view, 2, null);
    }

    /** 图片导航独占自己的文档和锁，避免顶掉已经预热的站点页面。 */
    private static final class ImageChannel {
        final SiteFetchView view;
        final SiteFetchImage reader;

        ImageChannel(Activity host) {
            view = new SiteFetchView(host, appContext, true);
            reader = new SiteFetchImage(SiteFetchDocument.forWebView(view, 6,
                    "等待主线程超时：图片通道 JS 求值没执行（主线程被占住）"));
        }
    }

    // 调用方持有类锁。首次创建尚未投递到主线程时，后续调用也复用同一代。
    private static Activity bindHost() {
        Activity host = MainActivity.host;
        if (hostRef.get() != host) {
            shutdown();
            hostRef = new WeakReference<>(host);
        }
        return host;
    }

    private static synchronized SiteFetchWebView get() {
        Activity host = bindHost();
        if (instance == null || instance.view.isClosed()) instance = new SiteFetchWebView(host);
        return instance;
    }

    private static synchronized ImageChannel getImages() {
        Activity host = bindHost();
        if (images == null || images.view.isClosed()) images = new ImageChannel(host);
        return images;
    }

    // ── 对外入口 ──────────────────────────────────────────────────────

    /**
     * 在站点页面里发一次同源 GET，把响应体原样带回。
     *
     * 调用线程被阻塞到拿到响应或超时。<b>只从后台线程调用</b>。
     *
     * @param absoluteUrl 站点内的绝对地址，例如 {@code https://missav.live/cn/fct-210}
     */
    static String fetchPage(String absoluteUrl) throws Exception {
        return get().doFetchByNav(absoluteUrl);
    }

    /** 站点 URL 是否属于「需要真 WebView 兜着」的站点。 */
    static boolean handles(String url) {
        // 域名表在源配置的 web.shield.hosts 里（2026-10-19 从这行硬编码里收走）。
        return ShieldProfile.handles(url);
    }

    /**
     * 在站点页面里发一次跨源 GET，把<b>响应字节</b>原样带回。
     *
     * <p>存在的唯一理由是视频：{@code surrit.com} 那个 m3u8 / 分片域名用 OkHttp
     * 请求永远是 Cloudflare 的 {@code Attention Required}（2026-10-18 真机：
     * {@code [relay] 上游 403 https://surrit.com/…/playlist.m3u8}），而同一个
     * 地址在 WebView 里 fetch 是 200 —— 差的不是 cookie（实测跨源、不带
     * credentials 也是 200），是 TLS 指纹/UA 那一层。OkHttp 改不了，只能借
     * 浏览器的栈。
     *
     * <p>为什么一次拿完而不是流式：分片实测 236KB（720p，4 秒），1080p 也就
     * 几百 KB。整块 base64 过 bridge 一次到位，比维护背压简单得多，也不会因为
     * VLC 暂时不读就把 WebView 的渲染线程卡住。
     *
     * <p><b>只从后台线程调用。</b>超时和 {@link #fetchPage} 共用一套常量。
     */
    static byte[] fetchBytes(String absoluteUrl) throws Exception {
        SiteFetchWebView wv = get();
        wv.ensureWarm();
        return wv.view.requests().fetchBytes(absoluteUrl);
    }

    /**
     * 图片取字节：navigate 过去再读 canvas 像素。
     *
     * <p>给静态资源用（封面）。站点页里 fetch 会被 CORS 挡、{@code <img>} 会被
     * 站点 CSP 挡，而 navigate 两者都不受管 —— 这是 Cloudflare 后面那些图片域
     * 唯一还能走通的路。
     *
     * <p><b>只从后台线程调用。</b>
     */
    static byte[] fetchImage(String absoluteUrl) throws Exception {
        ImageChannel channel = getImages();
        channel.view.ensure();
        return channel.reader.read(absoluteUrl);
    }

    /** 宿主交接期间旧 Activity 的 onDestroy 可能晚于新页面的首次请求。 */
    static synchronized void shutdown(Activity owner) {
        if (owner != null && hostRef.get() == owner) shutdown();
    }

    /** 调用方持有类锁，宿主切换和关闭相对于两条通道的获取是原子的。 */
    static synchronized void shutdown() {
        if (instance != null) instance.view.close();
        if (images != null) images.view.close();
        instance = null;
        images = null;
        hostRef.clear();
    }

    private String doFetchByNav(String absoluteUrl) throws Exception {
        ensureWarm();
        acquire(fetchLock, "站点侧请求排队超时。");
        try {
            ensureWarm();
            String html = SiteFetchPage.read(page, absoluteUrl);
            view.checkOpen();
            String targetHost = hostOf(absoluteUrl);
            if (looksLikeChallenge(html)) {
                passed = false;
                // 把证据打出来：是挑战页还是误判，一眼可分。
                log("判成挑战页 " + html.length() + " 字节 " + targetHost);
                throw new IOException("站点那边重新要了一次访问验证。再进一次通常就过了。");
            }
            log("抓到页面 " + html.length() + " 字节 " + targetHost);
            SiteFetchPage.dumpPage(appContext, absoluteUrl, html);
            return html;
        } finally {
            fetchLock.release();
        }
    }

    private String doFetch(String absoluteUrl) throws Exception {
        ensureWarm();
        acquire(fetchLock, "站点侧请求排队超时。");
        try {
            // 再确认一次盾还在。过期时站点不会报错，只会给一份 403 的挑战页 ——
            // 那时上层会把挑战页当列表解析，症状是「首页空着但不报错」，很难查。
            ensureWarm();
            String body = view.requests().fetchText(absoluteUrl);
            // 挑战页和真 403 都是 403，靠 body 区分：挑战页一定含这几个特征。
            if (looksLikeChallenge(body)) {
                passed = false;          // 盾掉了，下次重新过
                throw new IOException("站点那边重新要了一次访问验证。"
                        + "网络抖动或者等得太久都会这样 —— 再进一次通常就过了。");
            }
            return body;
        } finally {
            fetchLock.release();
        }
    }

    // ── 过盾 ──────────────────────────────────────────────────────────

    /**
     * 确保盾已过。幂等。
     *
     * 流程：建 WebView → 挂进宿主 decor → 载入站点页 → 轮询文档里有没有出现
     * 列表容器 —— 出现即过盾成功（Cloudflare 通过后会自己导航到目标 URL，
     * 不需要我们再动作一次）。
     */
    void ensureWarm() throws Exception {
        view.checkOpen();
        if (passed) return;
        acquire(passLock, "过盾排队超时。");
        try {
            // 双重检查：等锁期间可能已经有人过好了。
            view.checkOpen();
            if (passed) return;
            for (int attempt = 1; attempt <= PASS_ATTEMPTS; attempt++) {
                long began = System.currentTimeMillis();
                try {
                    view.ensure();
                    boolean ok = loadAndAwait();
                    view.checkOpen();
                    passed = ok;
                    log("过盾第 " + attempt + " 次" + (ok ? "成功" : "超时")
                            + "，耗时 " + (System.currentTimeMillis() - began) + "ms");
                    if (ok) return;
                } catch (Exception e) {
                    passed = false;
                    if (e instanceof InterruptedException || Thread.currentThread().isInterrupted()) throw e;
                    view.checkOpen();
                    log("过盾第 " + attempt + " 次失败：" + e.getMessage());
                }
            }
            throw new IOException("没通过站点的访问验证（Cloudflare）。"
                    + "那道门要真浏览器内核跑一段 JS 才开得了 —— 网络不通、或者出口 IP "
                    + "被标记过，都过不去。换个网络再试一次。");
        } finally {
            passLock.release();
        }
    }

    /** 载入过盾页，等到列表容器出现。 */
    private boolean loadAndAwait() throws Exception {
        final String warmup = warmupUrl();
        // 先把文档清成 about:blank，再导航目标。
        //
        // 不是为了「干净」，是为了判据：`loadUrl` 之后立刻轮询
        // `querySelector('html[lang]')`，读到的是**上一份** DOM —— 它当然还带着
        // html[lang]，于是「过盾成功」在第 1 秒就命中，而新页面其实还在挑战。
        // （2026-10-19 真机：onPageStarted 在无窗口 WebView 上不回调，靠代号也等不到，
        // 只能从文档本身下手。about:blank 里没有 html[lang]，判据不可能骗人。）
        page.load("about:blank");
        page.pause(250);
        page.load(warmup);
        return awaitPass();
    }

    /**
     * 等页面里出现列表容器。
     *
     * <b>轮询而不是只等 onPageFinished</b>：Cloudflare 通过后会<b>再导航一次</b>，
     * 第一次 onPageFinished 触发时可能还是挑战页。
     */
    private boolean awaitPass() throws Exception {
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            String value = warmupPage.eval("(function(){var h=document.documentElement;"
                    + "if(!h||!document.body) return '0';"
                    + "var o=h.outerHTML;"
                    + "if(o.indexOf('Just a moment')>=0||o.indexOf('_cf_chl_opt')>=0) return '0';"
                    + "var links=document.querySelectorAll('a[href]');"
                    + "return links.length>=8 ? '1':'0';})()");
            if ("1".equals(value)) return true;
            page.pause(250);
        }
        return false;
    }

    /**
     * 无窗口模式的可见性伪装。
     *
     * <p>只覆盖「读」：visibilityState / hidden / innerWidth / innerHeight。
     * 不动 userAgent、不动 canvas、不碰 webdriver 那些 —— 这个 WebView 本来就是
     * 真内核，唯一不真实的地方是「没有窗口」，那就只补这一处。
     */
    /**
     * 把无窗口 WebView 掰成「一台普通的可见手机浏览器」。
     *
     * <p>2026-10-19 真机：{@code :spider} 进程里的 WebView 没有 window，
     * {@code document.visibilityState} 恒 {@code hidden}、{@code innerWidth} 是 0。
     * Cloudflare 的挑战脚本第一件事就是看这几个值，判定成无头浏览器之后挑战页
     * 会一直转，表现为「过盾 20 秒超时」（日志里看不到任何报错）。
     *
     * <p><b>注入时机决定成败</b>：原来只在 {@code onPageStarted} 里
     * {@code evaluateJavascript}，那时挑战脚本已经开始跑了，改得太晚。
     * 现在用 {@code addDocumentStartJavaScript} 在文档开始执行前就装好补丁
     * （见 {@link #installStealthEarly}），{@code onPageStarted} 里那份留作兜底。
     */
    static final String STEALTH_JS =
            "(function(){try{"
                    + "var d=document;"
                    + "Object.defineProperty(d,'visibilityState',{get:function(){return 'visible';}});"
                    + "Object.defineProperty(d,'hidden',{get:function(){return false;}});"
                    + "Object.defineProperty(d,'webkitHidden',{get:function(){return false;}});"
                    + "if(!d.hasFocus){d.hasFocus=function(){return true;};}"
                    + "var w=window;"
                    + "Object.defineProperty(w,'innerWidth',{get:function(){return 412;}});"
                    + "Object.defineProperty(w,'innerHeight',{get:function(){return 915;}});"
                    + "Object.defineProperty(w,'outerWidth',{get:function(){return 412;}});"
                    + "Object.defineProperty(w,'outerHeight',{get:function(){return 915;}});"
                    + "Object.defineProperty(w,'devicePixelRatio',{get:function(){return 2.75;}});"
                    + "try{Object.defineProperty(screen,'width',{get:function(){return 412;}});"
                    + "Object.defineProperty(screen,'height',{get:function(){return 915;}});"
                    + "Object.defineProperty(screen,'availWidth',{get:function(){return 412;}});"
                    + "Object.defineProperty(screen,'availHeight',{get:function(){return 915;}});}catch(e){}"
                    + "if(navigator.webdriver){try{Object.defineProperty(navigator,'webdriver',{get:function(){return false;}});}catch(e){}}"
                    + "}catch(e){}})()";

    /**
     * 在文档开始执行前注入 stealth 补丁。
     *
     * <p>{@code addDocumentStartJavaScript} 只在支持该特性的 WebView 上有；
     * 老内核退回「onPageStarted 里注入」那条，效果差但不会崩。
     */
    static void installStealthEarly(WebView wv) {
        try {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                log("内核不支持文档前置注入，退回 onPageStarted");
                return;
            }
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    wv, STEALTH_JS, java.util.Collections.singleton("*"));
        } catch (Throwable e) {
            log("文档前置注入失败，退回 onPageStarted：" + e);
        }
    }

    /** 把主进程递过来的 cookie 写进本进程的 CookieManager（每个进程只写一次）。 */
    static void applyCookieHint() {
        final String raw = cookieHint;
        if (cookieApplied || raw == null || raw.length() == 0) return;
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.setAcceptCookie(true);
            String declared = ShieldProfile.cookieOrigin();
            String origin = declared.length() > 0
                    ? declared
                    : ("https://" + hostOf(ShieldProfile.warmup()));
            // CookieManager.setCookie 的第一个参数是 **URL**，不是 bare origin：
            // 域名归属靠它解析，路径取它的 path。配置里存的是 "https://missav.live/"
            // 这种带路径的形式没问题，但 bare host 或漏 scheme 就会写错地方 ——
            // 统一补全成 scheme://host/ 再写。
            if (!origin.startsWith("http")) origin = "https://" + origin;
            if (!origin.endsWith("/")) origin = origin + "/";
            int wrote = 0;
            for (String part : raw.split(";")) {
                String item = part.trim();
                if (item.length() == 0 || item.indexOf('=') <= 0) continue;
                String name = item.substring(0, item.indexOf('=')).trim();
                // clearance 之类带 Secure/HttpOnly 属性的，setCookie 只收 name=value，
                // 属性段剥掉（CookieManager 自己会按 origin 规则补 Secure）。
                String value = item;
                int semi = item.indexOf(';');
                if (semi > 0) value = item.substring(0, semi).trim();
                // setCookie(url, value) 返回 boolean，但部分 ROM 的重载是 void ——
                // 用 tryRegion 式的保守写法：boolean 可用时记成功数，否则只记调用。
                try {
                    Object r = android.webkit.CookieManager.class
                            .getMethod("setCookie", String.class, String.class)
                            .invoke(cm, origin, value);
                    if (r instanceof Boolean && !((Boolean) r)) {
                        log("cookie 写入被拒：" + name + " → " + origin);
                    } else {
                        wrote++;
                    }
                } catch (Throwable reflectFail) {
                    cm.setCookie(origin, value);
                    wrote++;
                }
            }
            cm.flush();
            // 只有真的写进去过才置位：全被拒时置 true 会让这里永远不再重试，
            // clearance 一过期就再也注入不回去了。
            if (wrote > 0) cookieApplied = true;
            // 回读验证：写完立刻 getCookie，读不回来 = 写失败（数据目录/域规则问题），
            // 这行日志能把「注入了但没用」和「根本没注入」一次分清。
            String readBack = cm.getCookie(origin);
            log("已注入主进程 cookie：" + origin + " 写入 " + wrote + " 条，回读 "
                    + (readBack == null ? "空" : String.valueOf(readBack.length()) + " 字节"));
        } catch (Throwable e) {
            log("cookie 注入失败：" + e);
        }
    }

    /**
     * 主进程侧：确保自己过完盾，然后把 cookie 交给要跨进程的那一次调用。
     *
     * <p>首次会阻塞 1~2 秒（主进程有 window，实测 1.3 秒过盾）；之后直接返回。
     * 拿不到就返回空串，子进程退回自己过盾（慢，但不会因此失败）。
     */
    static String cookieSnapshot() {
        try {
            SiteFetchWebView wv = get();
            wv.ensureWarm();
            String declared = ShieldProfile.cookieOrigin();
            String target = declared.length() > 0 ? declared : ShieldProfile.warmup();
            if (target.length() == 0) return "";
            String raw = android.webkit.CookieManager.getInstance().getCookie(target);
            return raw == null ? "" : raw;
        } catch (Throwable e) {
            log("取 cookie 快照失败：" + e);
            return "";
        }
    }

    static void acquire(Semaphore lock, String message) throws Exception {
        while (true) {
            try {
                if (lock.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS)) return;
                throw new IOException(message);
            } catch (InterruptedException e) {
                // FutureTask.cancel(true) 会中断排队中的 worker（SpiderRuntime 的
                // 15 秒预算掐断，2026-10-19）。信号不能吞：吞了的话排队的这次
                // 过盾会继续跑完 2×45 秒，占住 passLock，主进程的外包窗口被拖后。
                Thread.currentThread().interrupt();
                throw new IOException("过盾排队被取消（预算已交给主进程）。", e);
            }
        }
    }

    /** Cloudflare 挑战页的特征，命中任意一个就算挑战页。 */
    static boolean looksLikeChallenge(String html) {
        if (html == null) return false;
        // 2026-10-19 真机踩到：原来这里还认 "challenges.cloudflare.com"，
        // 而**正常页面自己就会引用挑战脚本**（Turnstile / 站点后台的机器人校验），
        // 于是真实的列表页被判成挑战页，日志里冒出「站点那边重新要了一次访问验证」，
        // 内容却明明抓到了（title/innerText="4|113"）。
        // 现在只认挑战页独有的东西：那句标题，和挑战页才有的 _cf_chl_opt。
        return html.contains("Just a moment")
                || html.contains("_cf_chl_opt");
    }

    static String hostOf(String url) {
        try {
            String h = new java.net.URI(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    static void log(String message) {
        try {
            Log.d(TAG, LOG + message);
        } catch (Throwable ignored) {
        }
    }

    // ── 站点侧要过盾的域名 ────────────────────────────────────────────

    /**
     * 要过盾的域名来自源配置的 {@code web.shield.hosts}。
     *
     * <p>这里原来是 {@code {"missav.live", "surrit.com"}} 两行硬编码 ——
     * 壳知道某个源的站点域和视频 CDN，换源就得改 Java。
     */
    static boolean isShielded(String url) {
        return ShieldProfile.isShielded(url);
    }
}
