package com.huangguo.mobile;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import com.huangguo.mobile.SpiderRuntime.Session;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 串行调用共享的宿主页。WebView 和复用计数只在主线程读写。 */
final class SpiderHostPage {
    private SpiderHostPage() {}

    private static final String TAG = "HG.Spider";

    /**
     * 宿主页地址。<b>必须是 appassets origin</b>，和 {@code app.html} 同源。
     *
     * <p>为什么不能用 {@code loadDataWithBaseURL}：那个的 origin 是 {@code null}，
     * CSP 的行为和 cookie 都跟真 origin 不一样，宿主页那条 CSP 就成了摆设。
     * 用 {@link WebViewAssetLoader} 把 assets/ 挂到
     * {@code https://appassets.androidplatform.net/assets/}，拿到的就是一个正经 https origin。
     */
    private static final String HOST_PAGE =
            "https://appassets.androidplatform.net/assets/spider-host.html";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * 一个 WebView 对象连续服务多少次调用之后强制重建。
     *
     * <p>复用的收益是省掉 {@code new WebView()} 那一段渲染进程初始化（实测
     * 100~300ms，低端机更久）；风险是页面状态会攒 —— 渲染线程的堆、WebView 内部
     * 的缓存、spider 如果漏了定时器也会一直挂着。所以不无限复用，跑够一轮就换新的。
     *
     * <p>24 这个数没有理论依据，是「一天里正常的切换次数」量级：少于它就是
     * 频繁重建，多于它就要开始担心内存。
     */
    private static final int MAX_REUSE = 24;

    /** 当前这个 WebView 已经复用了几次。**只在主线程读写**。 */
    private static int reuseCount = 0;

    private static WebView webView;
    private static WebViewAssetLoader loader;

    static void shutdown() {
        MAIN.post(SpiderHostPage::destroyOnMain);
    }

    /** 后台线程等待主线程完成建页，等待时间计入会话预算。 */
    static void startPage(final Context ctx, final Session s) throws Exception {
        final CountDownLatch created = new CountDownLatch(1);
        final IOException[] failed = new IOException[1];

        MAIN.post(() -> {
            try {
                if (SpiderRuntime.currentSession() != s || s.finished) return;
                clearHostCookies();
                loadOnMain(ctx, s);
            } catch (Throwable e) {
                failed[0] = new IOException("spider 宿主页建不起来：" + e);
            } finally {
                created.countDown();
            }
        });

        if (!created.await(s.awaitMs(), TimeUnit.MILLISECONDS)) {
            s.timedOut = true;
            throw new IOException("spider 宿主页建不起来（等主线程超时）。");
        }
        if (failed[0] != null) throw failed[0];
    }

    private static void loadOnMain(Context ctx, Session s) {
        final boolean reuse = webView != null && reuseCount < MAX_REUSE;
        if (reuse) {
            reuseCount++;
            // 重载文档清除上一次调用的全局对象、定时器和 Promise。
            webView.stopLoading();
            webView.loadUrl(HOST_PAGE);
            MAIN.postDelayed(s.watchdog, s.waitMs(s.timeoutMs));
            return;
        }
        // 销毁和新建在同一个主线程任务内完成，避免其他调用插队。
        destroyOnMain();
        webView = createWebView(ctx);
        // 看门狗在建页这一步就上，不能等 onPageFinished —— 卡在加载上的
        // spider 一样是卡住，一样得杀。
        MAIN.postDelayed(s.watchdog, s.waitMs(s.timeoutMs));
        webView.loadUrl(HOST_PAGE);
    }

    /** 重载文档不会清理 cookie。只清宿主域，保留 SiteFetchWebView 的站点状态。 */
    private static void clearHostCookies() {
        try {
            final android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            final String origin = "https://appassets.androidplatform.net/";
            final String old = cm.getCookie(origin);
            if (old != null && old.length() > 0) {
                // getCookie 给的是「a=1; b=2」形态，逐个用 Max-Age=0 删。
                // spider 用 document.cookie 写的 cookie 不带 Path 属性时默认
                // 落在 /，这条清法覆盖得到。
                final String[] pairs = old.split(";");
                for (String pair : pairs) {
                    final int eq = pair.indexOf('=');
                    if (eq <= 0) continue;
                    cm.setCookie(origin, pair.substring(0, eq).trim() + "=; Max-Age=0");
                }
                cm.flush();
                Log.i(TAG, "已清宿主页 cookie（" + pairs.length + " 条）");
            }
        } catch (Throwable e) {
            Log.w(TAG, "清宿主页 cookie 失败（忽略）：" + e);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static WebView createWebView(Context ctx) {
        // 免窗口 headless（2026-10-19）：宿主在 :spider 进程的 Service 里，
        // 没有 decorView 可挂。不 attach 的 WebView 照常 loadUrl /
        // evaluateJavascript / 触发生命周期回调（页面本来就该不可见），
        // 唯一放弃的是「像素级渲染」，而 spider 只吃 DOM 和网络，用不到。
        final WebView wv = new WebView(ctx.getApplicationContext());
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        // 宿主页由 WebViewAssetLoader 从 assets 里供给，不需要 file:// 访问；
        // spider 也不该有 localStorage（设计 §五：能力集只有 ctx.net / ctx.log）。
        // 关掉这两样，等于把「绕过 bridge 自己想办法拿数据」的边角再削一层。
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setDomStorageEnabled(false);

        wv.setBackgroundColor(0);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                             WebResourceRequest req) {
                // 和 MainActivity 那个 loader 是同一套：/assets/ 走 APK 里的
                // 静态文件。这里单独建一份而不是复用 MainActivity 的 ——
                // 那个是匿名 WebViewClient 里的局部变量，拿不到。loader 本身
                // 无状态，domain 默认就是 appassets.androidplatform.net，
                // 所以 origin 和 app.html 完全一致。
                return loaderOf(view.getContext())
                        .shouldInterceptRequest(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                // 宿主页不需要导航到任何地方。设计 §三 明确要求这里一律拦掉：
                // CSP 和老内核之间有能力覆盖的缺口，导航再上一把锁。
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 收尾时那一枪 about:blank 也会走到这里，它不该触发注入。
                if (url != null && url.startsWith("about:")) return;
                // 读静态 session 而不是闭包里的 s：页面会被复用，
                // 同一个 WebViewClient 会为下一次调用再触发一次这里。
                // 闭包里那份是建页时的旧会话，拿它注入等于把这次调用的
                // spider 源码执行在上一轮的上下文里。
                inject(view, SpiderRuntime.currentSession());
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, android.os.Message resultMsg) {
                // window.open 一律拒绝：新窗口意味着一个我们没配过 CSP 的
                // WebView，等于把暴露面翻倍。
                return false;
            }
        });
        // 桥的全局名写死成 __hgSpider：契约 §二 的宿主页代码里就是它。
        wv.addJavascriptInterface(new SpiderBridge(), "__hgSpider");
        return wv;
    }

    /**
     * 主线程：注入 spider 源码 → 读一次 hosts → 注入驱动。
     *
     * <p>顺序是硬要求（契约 §三）：源码必须在驱动之前执行完，hosts 必须在驱动之前
     * 读到手 —— 否则第一个 {@code net} 打进来时白名单还是空的，会把合法请求拒掉。
     * JS 在渲染线程上是顺序执行的，所以「源码 → 读 hosts → 驱动」这样连着注入就够了。
     */
    private static void inject(final WebView wv, final Session s) {
        // s 可能是 null：上一轮收尾时会 loadUrl("about:blank")，那也会触发一次
        // onPageFinished，而那时 call() 已经把静态 session 清掉了。
        if (s == null || SpiderRuntime.currentSession() != s || s.finished || s.injected) return;
        // 只在宿主页上注入。迟到的 onPageFinished 可能属于上一份文档（此时 session
        // 已经换成新调用的）：把源码注进旧文档，还会把 injected 置位 —— 等真正的
        // 新宿主页加载完，onPageFinished 再来时反而被这个标志跳过，没人调 done，
        // 白等满一场看门狗。校验不过就不置位直接返回，把注入机会留给宿主页。
        String current = null;
        try {
            current = wv.getUrl();
        } catch (Throwable ignored) {
        }
        if (current == null || !current.startsWith(HOST_PAGE)) {
            Log.w(TAG, "跳过注入：当前文档不是宿主页（" + current + "）");
            return;
        }
        s.injected = true;

        // 直接执行，不包函数：spider 文件是 `__spiderSite = {...}` 这种顶层赋值，
        // 包进函数体虽然非严格模式下也能落到全局，但多一层作用域就多一种出错姿势。
        wv.evaluateJavascript(s.spiderSource, null);

        // hosts 取一次快照。让 JS 直接求值成数组，evaluateJavascript 会把它
        // JSON 序列化后交回来 —— 比 JSON.stringify 再解一层字符串干净。
        wv.evaluateJavascript(HOSTS_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String raw) {
                s.hosts = SpiderNetRequest.parseHosts(raw);
                if (SpiderRuntime.currentSession() != s || s.finished) return;
                if (s.metaOnly) {
                    // 探测：只读一遍对象，不驱动任何能力。
                    wv.evaluateJavascript(META_JS, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String metaRaw) {
                            finishMeta(s, metaRaw);
                        }
                    });
                    return;
                }
                wv.evaluateJavascript(driverJs(s), null);
            }
        });
    }

    /**
     * {@code __spiderSite.hosts} 的读取表达式。spider 没导出对象时给空数组，
     * 后面由 {@code __spiderRun} 报「spider 没有导出 __spiderSite」。
     */
    private static final String HOSTS_JS =
            "(function(){try{var e=window.__spiderSite;var h=e&&e.hosts;"
                    + "return Array.isArray(h)?h:[];}catch(x){return [];}})()";

    /**
     * 读 {@code __spiderSite} 的元信息：能力集、meta、id、version。
     *
     * <p><b>能力集按函数存在性枚举</b>，不读源里写的字面量声明 —— 源只要加一个函数，
     * 壳立刻知道；忘了同步声明也不会出现「实现了但前端说没有」。
     *
     * <p>求值结果由 evaluateJavascript 自动 JSON 序列化，对象/数组都直接过来，
     * 不用再 stringify 一层。没导出对象时返回 null，由 finishMeta 落成空对象。
     */
    private static final String META_JS =
            "(function(){try{var e=window.__spiderSite;if(!e)return null;"
                    + "var caps=[];for(var k in e){if(typeof e[k]==='function')caps.push(k);}"
                    + "return {id:String(e.id||''),version:Number(e.version)||0,"
                    + "caps:caps,meta:e.meta||null,hosts:Array.isArray(e.hosts)?e.hosts:[]};"
                    + "}catch(x){return null;}})()";

    /**
     * 收下探测结果。和 {@code finish} 的区别：这里没有 done 协议，也不认 error ——
     * 探测失败（没导出对象）就是一份空的能力集，前端据此回落到「让 spider 自己报错」。
     */
    private static void finishMeta(Session s, String raw) {
        if (SpiderRuntime.currentSession() != s || s.finished) return;
        JSONObject out = null;
        try {
            // raw 可能是 JSON 文本、也可能是字面量 null。包一层再取，两种都能 parse。
            Object parsed = new JSONObject("{\"v\":" + (raw == null ? "null" : raw) + "}").opt("v");
            if (parsed instanceof JSONObject) out = (JSONObject) parsed;
        } catch (Throwable ignored) {
            // 解析不出来就当没探到（前端回落到「让 spider 自己报错」），但不能
            // 一声不吭 —— 否则「能力集是空的」在日志里查不到原因。
            Log.w(TAG, "meta 探测结果解析失败，按空能力集处理：raw="
                    + (raw == null ? "null" : raw.substring(0, Math.min(200, raw.length()))));
        }
        s.result = out == null ? new JSONObject() : out;
        Log.i(TAG, "cap=__meta ok ms=" + (System.currentTimeMillis() - s.beganAt)
                + " caps=" + s.result.optJSONArray("caps"));
        s.done.countDown();
    }

    /**
     * 驱动脚本：跑一次能力，把结果送回 bridge 的 {@code done}。
     *
     * <p><b>编码只走一层</b>（契约 §二）：{@code done} 传<b>对象</b> {@code r}，
     * 由宿主页的 {@code __spider.call} 负责唯一的 {@code JSON.stringify}。
     * 这里再 stringify 一次的话，Java 收到的是「字符串字面量」，得 parse 两遍才解得开 ——
     * 那正是契约早期版本里的 bug。
     *
     * <p><b>能力名必须拼进来</b>，不能写死 'home'：阶段 0 只调 home，但
     * category/detail/search/play 接进来时不该回头改 Java。
     *
     * <p>为什么整段还包一层 try/catch：{@code __spiderRun} 是宿主页定义的，万一宿主页
     * 没加载成功（或版本不对没有这个函数），抛的是 ReferenceError —— 同步异常 Promise
     * 的 rejection 接不住，不接就成了「没人调 done」，用户看到 15 秒超时而不是
     * 「宿主页没起来」。多包一层，错误立刻变成一句可读的话。
     *
     * <p><b>then 链尾必须跟 .catch</b>（和上面同一个理由的另一半）：cap 函数异步
     * 抛出的异常同步 try 接不到，不接就没人调 done —— 错误被掩盖成 15 秒超时，
     * 看门狗还把页面销毁了。
     */
    private static String driverJs(Session s) {
        return "(function(){try{"
                + "__spiderRun(" + JSONObject.quote(s.cap) + "," + JSONObject.quote(s.argsJson) + ")"
                + ".then(function(r){__spider.call('done', r)})"
                + ".catch(function(e){__spider.call('done',{ok:false,error:String((e&&e.message)||e)})});"
                + "}catch(e){__spider.call('done',{ok:false,error:String((e&&e.message)||e)});}})()";
    }

    /** 看门狗。跑在主线程上。 */
    static Runnable watchdog(final Session s) {
        return new Runnable() {
            @Override
            public void run() {
                if (s.finished) return;
                s.timedOut = true;
                // 先杀页再报错：卡住的 spider 在渲染线程里，Java 侧没有任何办法中断它
                // （设计 §七 第 2 条）。所谓「超时处置」就是整页换掉。
                destroyOnMain();
                SpiderRuntime.failTimeout(s);
            }
        };
    }

    /**
     * 释放这一次调用的页面。
     *
     * <p><b>2026-10-19 改：正常收尾的页面不再销毁，改成清文档复用。</b>
     *
     * <p>原来每次调用都 {@code new WebView}，理由是「页面里留着 {@code __spiderSite}
     * 和 spider 自己挂的定时器，复用会让第二个源继承第一个源的全局对象」。那个担心
     * 是对的，但解法可以更便宜：{@code loadUrl(HOST_PAGE)} 重载一次宿主页，整个
     * 文档作用域就换掉了 —— {@code __spiderSite = null} 会重新执行，定时器随旧文档
     * 一起没了。留着的是 WebView 对象和它的渲染线程，而省掉的正是那一两百毫秒的
     * 初始化。
     *
     * <p>超时和出错的页面仍然销毁：那种页面的状态本来就不该信（可能停在一半的
     * spider 里、可能卡在渲染线程上），重建是唯一确定的做法。
     *
     * <p>连续复用满 {@link #MAX_REUSE} 次也重建一次，防止渲染线程的堆和进程内的
     * 缓存一路涨上去。
     */
    static void releasePage(final Session s) {
        // 任何线程都能 removeCallbacks；闩锁和会话状态先落定，再让主线程收拾页面。
        MAIN.removeCallbacks(s.watchdog);
        synchronized (s) {
            s.finished = true;
        }
        // 正常收尾的页面留着给下一次用；超时/出错的页面状态不可信，必须扔。
        final boolean reusable = !s.timedOut && s.error == null;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                // 只收拾「这一次」的页面：如果更新的一次调用已经建好了新页，
                // 那是它的东西，不能动。
                if (SpiderRuntime.currentSession() != null && SpiderRuntime.currentSession() != s) return;
                if (!reusable) {
                    destroyOnMain();
                    reuseCount = 0;
                    return;
                }
                final WebView wv = webView;
                if (wv == null) return;
                try {
                    // 清文档但不销毁。下一次 startPage 复用它时 loadUrl 会重新
                    // 走一遍 onPageFinished → inject，等于换了个干净的全局作用域。
                    wv.stopLoading();
                    wv.loadUrl("about:blank");
                } catch (Throwable cleanupFailed) {
                    // 清不干净就下次重建，不在收尾路径上抛 —— 但要留一行，否则
                    // 「页面没清干净」只会表现为下一次调用莫名的注入异常。
                    Log.w(TAG, "清理宿主页失败，直接销毁：" + cleanupFailed);
                    destroyOnMain();
                    reuseCount = 0;
                }
            }
        });
    }

    /** 真正销毁。**必须在主线程上**，且可重复调用。 */
    private static void destroyOnMain() {
        final WebView wv = webView;
        webView = null;
        reuseCount = 0;
        try {
            if (wv != null) {
                // stopLoading + about:blank 是 SiteFetchWebView 验过的收尾顺序：
                // 先让渲染线程停下，再切走文档，最后 destroy，不然某些 ROM 上
                // destroy 会撞上还在跑的定时器。
                wv.stopLoading();
                wv.loadUrl("about:blank");
                wv.removeJavascriptInterface("__hgSpider");
                // headless：从未 attach，无需 removeView。
                wv.destroy();
            }
        } catch (Throwable e) {
            // 销毁路径上什么都别抛：它要么在 Activity 退出流程里，要么在超时处置里，
            // 抛出去只会把这两条路一起打断。但销毁失败意味着渲染进程可能滞留，
            // 必须留痕 —— 不然内存涨上去了没人知道为什么。
            Log.w(TAG, "销毁宿主页失败（忽略）：" + e);
        }
    }

    /**
     * assets 供给器。惰性建一份就够 —— 它无状态（只持有 Handler 和路径表），
     * 每次请求都 new 一遍纯属浪费。
     *
     * <p>加锁是因为 {@code shouldInterceptRequest} 在部分 WebView 版本上跑在
     * 非主线程，而宿主页加载时可能有并发请求。
     */
    private static WebViewAssetLoader loaderOf(Context ctx) {
        synchronized (SpiderHostPage.class) {
            if (loader == null) {
                loader = new WebViewAssetLoader.Builder()
                        .addPathHandler("/assets/",
                                new WebViewAssetLoader.AssetsPathHandler(ctx.getApplicationContext()))
                        .build();
            }
            return loader;
        }
    }
}
