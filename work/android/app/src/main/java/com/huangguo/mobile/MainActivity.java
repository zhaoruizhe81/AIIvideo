package com.huangguo.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedCallback;
import androidx.webkit.WebViewAssetLoader;
import com.parse.ParseUser;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;
import org.json.JSONTokener;

/** 托管本地页面、AndroidHost 接口及窗口生命周期。命令注册见 BridgeCommands。 */
public final class MainActivity extends Activity {
    private static final int AVATAR_PICKER = 7101;
    private static final String TAG = "AIIvideo";

    public static volatile MainActivity host;
    private AccountService account;
    private OnBackInvokedCallback backCallback;
    private float backLeadPx;
    private int backProgressGeneration;
    private boolean backProgressInFlight;
    private boolean backRegistered;
    private int backViewLeft;
    private int backViewWidth;
    private boolean detailSystemBars;
    private boolean migratingOrigin;
    private BridgeCommands commands;
    private BridgeQueue queue;
    private final UpdateInstaller installer = new UpdateInstaller(this);
    private FrameLayout root;
    private volatile float statusBarInsetDp;
    private AppStore store;
    private volatile WebView webView;
    private final ExecutorService requests = Executors.newFixedThreadPool(4);
    // 异常上报独占一个线程，避免错误风暴阻塞页面请求。
    private final ExecutorService reports = Executors.newSingleThreadExecutor();
    private float pendingBackProgress = -1.0f;

    /** 只允许本地 assets 域下的页面导航。 */
    static boolean trusted(Uri uri) {
        if (uri == null) return false;
        if ("https".equals(uri.getScheme())
                && WebViewAssetLoader.DEFAULT_DOMAIN.equals(uri.getHost())
                && uri.getUserInfo() == null) {
            return (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getPath() != null
                    && uri.getPath().startsWith("/assets/");
        }
        return false;
    }

    public void restart() {
        recreate();
    }

    public AppStore store() {
        return this.store;
    }

    @Override
    public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        host = this;
        SiteProfile site = SiteProfile.current(this);
        DualContentRepository repository = new DualContentRepository(this, site);
        this.store = new AppStore(this);
        SharedPreferences sharedPreferences = getSharedPreferences("hot-updates", 0);
        String objectId = "";
        String previousFingerprint = sharedPreferences.getString("siteFingerprint", "");
        if (!previousFingerprint.isEmpty() && !previousFingerprint.equals(site.fingerprint)) {
            this.store.clearCache();
            // 指纹变了 = 换了源（或同源改了配置）。旧指纹名下的封面观测集和
            // 参数记忆一起作废 —— CoverTrustStore/CoverParamMemory 是静态内存层，
            // 跨 recreate 存活，不在这里定点清就一直是旧源的记录。
            CoverTrustStore.reset(this, previousFingerprint);
            CoverParamMemory.reset(this, previousFingerprint);
        }
        sharedPreferences.edit().putString("siteFingerprint", site.fingerprint).apply();
        this.migratingOrigin = !sharedPreferences.getBoolean("originMigrated", false);
        this.account = new AccountService(this, this.store);
        try {
            ParseUser currentUser = ParseUser.getCurrentUser();

            if (currentUser != null) {
                objectId = currentUser.getObjectId();
            }
            store.activateUser(objectId);
        } catch (Exception e) {
            Log.w(TAG, "无法恢复账号数据", e);
        }
        UpdateManager updates = new UpdateManager(this);
        queue = new BridgeQueue(requests, updates::isDownloading);
        commands = new BridgeCommands(this, repository, store, account, requests, updates, installer);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        this.root = new FrameLayout(this);
        WebView webView = new WebView(this);
        this.webView = webView;
        webView.setBackgroundColor(0);
        this.root.addView(this.webView, new FrameLayout.LayoutParams(-1, -1));
        setContentView(this.root);
        UiRefreshRate.apply(this, this.webView);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.layoutInDisplayCutoutMode = 1;
            getWindow().setAttributes(attributes);
        }
        root.setOnApplyWindowInsetsListener(this::applyInsets);
        applyTheme();
        this.webView.getSettings().setJavaScriptEnabled(true);
        this.webView.getSettings().setDomStorageEnabled(true);
        this.webView.getSettings().setAllowFileAccess(this.migratingOrigin);
        this.webView.getSettings().setAllowFileAccessFromFileURLs(false);
        this.webView.getSettings().setAllowUniversalAccessFromFileURLs(false);
        this.webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        this.webView.setWebViewClient(new PageClient(new WebViewAssetLoader.Builder().addPathHandler("/assets/",
                new WebViewAssetLoader.AssetsPathHandler(this)).build()));
        this.webView.setWebChromeClient(new PageChromeClient());
        this.webView.addJavascriptInterface(new Bridge(), "AndroidHost");
        this.webView.loadUrl(this.migratingOrigin ? "file:///android_asset/app.html" : "https://appassets.androidplatform.net/assets/app.html");
        if (getIntent() != null && getIntent().hasExtra("spider_demo")) {
            // 命令行自检：只跑**已安装**的源（SpiderStore 现在只有这一个来源）。
            //   adb shell am start -n com.huangguo.mobile/.MainActivity \
            //       --es spider_demo 1 --es spider_id yhdm --es spider_cap home
            final String spiderId = getIntent().getStringExtra("spider_id");
            final String cap = getIntent().getStringExtra("spider_cap");
            final String spiderArgs = getIntent().getStringExtra("spider_args");
            final int timeout = getIntent().getIntExtra("spider_timeout", 15000);
            if (spiderId != null && spiderId.length() > 0) {
                this.requests.execute(() -> {
                    try {
                        JSONObject args = spiderArgs == null || spiderArgs.length() == 0
                                ? new JSONObject() : new JSONObject(spiderArgs);
                        long t0 = System.currentTimeMillis();
                        JSONObject payload = SpiderStore.call(this, spiderId,
                                cap == null || cap.length() == 0 ? "home" : cap, args, timeout);
                        Log.i("HG.Spider", "真源 " + spiderId + "." + cap + " ok "
                                + (System.currentTimeMillis() - t0) + "ms payload="
                                + payload.toString().substring(0, Math.min(600, payload.toString().length())));
                    } catch (Throwable e) {
                        Log.e("HG.Spider", "真源调用失败：" + e);
                    }
                });
            }
        }
    }

    private WindowInsets applyInsets(View view, WindowInsets windowInsets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets insets = windowInsets.getInsets(WindowInsets.Type.systemBars());
            this.statusBarInsetDp = insets.top / getResources().getDisplayMetrics().density;
            this.root.setPadding(insets.left, 0, insets.right, insets.bottom);
        } else {
            this.statusBarInsetDp = windowInsets.getSystemWindowInsetTop() / getResources().getDisplayMetrics().density;
            this.root.setPadding(windowInsets.getSystemWindowInsetLeft(), 0, windowInsets.getSystemWindowInsetRight(), windowInsets.getSystemWindowInsetBottom());
        }
        publishWindowInsets();
        return windowInsets;
    }

    private final class PageClient extends WebViewClient {
        private final WebViewAssetLoader loader;

        PageClient(WebViewAssetLoader loader) {
            this.loader = loader;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (MediaProxy.handles(request.getUrl().toString())) {
                WebResourceResponse response = MediaProxy.fetch(request);
                if (response != null) return response;
            }
            return loader.shouldInterceptRequest(request.getUrl());
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (migratingOrigin && "file:///android_asset/app.html".equals(url)) {
                view.evaluateJavascript("localStorage.getItem('adult-confirmed')", value -> migrateOrigin(view, value));
            } else {
                publishWindowInsets();
            }
        }

        private void migrateOrigin(WebView view, String value) {
            if (isDestroyed() || webView != view) return;
            // originMigrated 先落盘：解析 localStorage 失败只该丢成年确认态，
            // 不能拖住迁移标记 —— 否则每次冷启动都重走一遍 file:// 迁移。
            getSharedPreferences("hot-updates", 0).edit().putBoolean("originMigrated", true).apply();
            try {
                getSharedPreferences("hot-updates", 0).edit().putBoolean("adultConfirmed", Text.REQUEST_HEADER_ENABLE_METADATA_VALUE.equals(new JSONTokener(value).nextValue())).apply();
            } catch (Exception error) {
                Log.w(TAG, "迁移读取 localStorage 失败，成年确认态没搬过来", error);
            }
            migratingOrigin = false;
            view.getSettings().setAllowFileAccess(false);
            view.loadUrl("https://appassets.androidplatform.net/assets/app.html");
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest webResourceRequest) {
            return !trusted(webResourceRequest.getUrl());
        }

        @Override
        public boolean onRenderProcessGone(WebView webView, RenderProcessGoneDetail renderProcessGoneDetail) {
            MainActivity.this.root.removeView(webView);
            webView.destroy();
            MainActivity.this.webView = null;
            MainActivity.this.recreate();
            return true;
        }
    }

    private final class PageChromeClient extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
            Log.d(MainActivity.TAG, consoleMessage.message() + " @" + consoleMessage.lineNumber());
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            new AlertDialog.Builder(MainActivity.this).setMessage(message)
                    .setPositiveButton("清空", (dialog, which) -> result.confirm())
                    .setNegativeButton("取消", (dialog, which) -> result.cancel())
                    .setOnCancelListener(dialog -> result.cancel()).show();
            return true;
        }
    }

    boolean dark() {
        int mode = ThemeBridge.override();
        if (mode != -1) return mode != 0;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    float statusBarInsetDp() {
        return statusBarInsetDp;
    }

    private float screenCornerRadius(int i) {
        if (Build.VERSION.SDK_INT < 31) {
            return 22.0f;
        }
        RoundedCorner roundedCorner = getDisplay() == null ? null : getDisplay().getRoundedCorner(i);
        if (roundedCorner == null || roundedCorner.getRadius() <= 0) {
            return 22.0f;
        }
        return roundedCorner.getRadius() / getResources().getDisplayMetrics().density;
    }

    JSONObject screenCorners() throws Exception {
        return new JSONObject().put("topLeft", screenCornerRadius(0)).put("topRight", screenCornerRadius(1)).put("bottomRight", screenCornerRadius(2)).put("bottomLeft", screenCornerRadius(3));
    }

    private void applyTheme() {
        boolean darkMode = dark();
        this.root.setBackgroundColor(Color.parseColor(darkMode ? "#171B1D" : "#F5F2E9"));
        applySystemBars();
        WebView webView = this.webView;
        if (webView != null) {
            webView.evaluateJavascript("window.hgTheme && window.hgTheme(" + darkMode + ")", null);
        }
    }

    public void publishWindowInsets() {
        WebView webView = this.webView;
        if (webView != null) {
            webView.evaluateJavascript("window.hgWindowInsets && window.hgWindowInsets(" + this.statusBarInsetDp + ")", null);
        }
    }

    public void applySystemBars() {
        boolean darkMode = dark();
        getWindow().setStatusBarColor(0);
        getWindow().setNavigationBarColor(Color.parseColor(darkMode ? "#171B1D" : "#F5F2E9"));
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
        }
        int flags = darkMode ? 0 : View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (!darkMode && !detailSystemBars) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        applyTheme();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 用户很可能这一下就再也没回来 —— 手上这批先发出去
        Report.flushNow();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applySystemBars();
        WebView webView = this.webView;
        if (webView != null) {
            UiRefreshRate.apply(this, webView);
            evaluateScript("window.hgResume && window.hgResume()");
        }
        if (account != null && ParseUser.getCurrentUser() != null) {
            requests.execute(() -> syncAccount("云端同步稍后重试"));
        }
        installer.onResume();
    }

    private void syncAccount(String failure) {
        try {
            account.sync();
            postScript("window.hgCloudSynced && window.hgCloudSynced()");
        } catch (Exception error) {
            Log.w(TAG, failure, error);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        WebView webView;
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || (webView = this.webView) == null) {
            return;
        }
        UiRefreshRate.apply(this, webView);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent intent) {
        super.onActivityResult(requestCode, resultCode, intent);
        if (installer.onActivityResult(requestCode, resultCode)) return;
        if (requestCode != AVATAR_PICKER || resultCode != RESULT_OK || intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        requests.execute(() -> {
            try {
                JSONObject avatar = account.setAvatar(data);
                postScript("window.hgAvatarUpdated && window.hgAvatarUpdated(" + avatar + ")");
            } catch (Exception error) {
                String message = error.getMessage() == null ? "头像保存失败" : error.getMessage();
                postScript("window.hgAvatarError && window.hgAvatarError(" + JSONObject.quote(message) + ")");
            }
        });
    }

    public void updateBackRegistration(boolean enabled) {
        if (Build.VERSION.SDK_INT < 33 || enabled == this.backRegistered) {
            return;
        }
        if (enabled) {
            if (Build.VERSION.SDK_INT >= 34) {
                this.backCallback = new OnBackAnimationCallback() {
                    public void onBackStarted(BackEvent backEvent) {
                        MainActivity.this.resetBackProgress();
                        MainActivity.this.captureBackGeometry();
                        WebView webView = MainActivity.this.webView;
                        // 渲染进程崩掉（onRenderProcessGone 置 null）或重建后不能再发 JavaScript。
                        if (MainActivity.this.isDestroyed() || webView == null) {
                            return;
                        }
                        StringBuilder sb = new StringBuilder("window.hgPredictiveBackStart && window.hgPredictiveBackStart(");
                        sb.append(backEvent.getSwipeEdge() == 1);
                        sb.append(")");
                        webView.evaluateJavascript(sb.toString(), null);
                    }

                    public void onBackProgressed(BackEvent backEvent) {
                        MainActivity mainActivity = MainActivity.this;
                        mainActivity.pendingBackProgress = mainActivity.backTouchFraction(backEvent);
                        MainActivity.this.sendLatestBackProgress();
                    }

                    public void onBackCancelled() {
                        MainActivity.this.resetBackProgress();
                        if (MainActivity.this.isDestroyed() || MainActivity.this.webView == null) {
                            return;
                        }
                        MainActivity.this.webView.evaluateJavascript("window.hgPredictiveBackCancel && window.hgPredictiveBackCancel()", null);
                    }

                    public void onBackInvoked() {
                        MainActivity.this.resetBackProgress();
                        MainActivity.this.handleBack(true);
                    }
                };
            } else {
                backCallback = () -> handleBack(false);
            }
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this.backCallback);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(this.backCallback);
            this.backCallback = null;
        }
        this.backRegistered = enabled;
    }

    public void resetBackProgress() {
        this.backProgressGeneration++;
        this.pendingBackProgress = -1.0f;
        this.backProgressInFlight = false;
    }

    public void captureBackGeometry() {
        // 渲染进程崩掉（onRenderProcessGone 置 null）或重建后没有可量的 View，量不到就保留旧值。
        if (isDestroyed() || this.webView == null) {
            return;
        }
        int[] location = new int[2];
        this.webView.getLocationOnScreen(location);
        this.backViewLeft = location[0];
        this.backViewWidth = this.webView.getWidth();
        this.backLeadPx = getResources().getDisplayMetrics().density * 18.0f;
    }

    public float backTouchFraction(BackEvent backEvent) {
        return BackGesture.fraction(backEvent.getTouchX(), backEvent.getSwipeEdge(),
                backEvent.getProgress(), this.backViewWidth, this.backViewLeft, this.backLeadPx);
    }

    public void sendLatestBackProgress() {
        WebView webView;
        if (this.backProgressInFlight) {
            return;
        }
        float progress = this.pendingBackProgress;
        if (progress < 0.0f || (webView = this.webView) == null) {
            return;
        }
        this.pendingBackProgress = -1.0f;
        this.backProgressInFlight = true;
        int generation = backProgressGeneration;
        webView.evaluateJavascript("window.hgPredictiveBackProgress && window.hgPredictiveBackProgress(" + progress + ")", ignored -> {
            if (!pageReady() || generation != backProgressGeneration) return;
            backProgressInFlight = false;
            sendLatestBackProgress();
        });
    }

    /**
     * 键盘开着的时候，返回键只该收起键盘。
     *
     * 不判这一下的话，用户在输入框里按返回（最常见的「先收键盘」动作）会连带把
     * 整页退掉 —— 内容源页点「备注」改一行字、按返回，回到的是设置首页，那行字
     * 白改了。输入法自己抢不到这个键：OnBackInvokedCallback 注册在优先级 0，
     * 系统先问的就是我们。
     */
    private boolean hideImeIfShown() {
        View focus = getCurrentFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
        boolean byInsets = Build.VERSION.SDK_INT >= 30 && insets != null && insets.isVisible(WindowInsets.Type.ime());
        boolean byImm = imm != null && imm.isAcceptingText();
        // 两条判据都要看：真机上 insets 有时不认输入法窗口（窗口本身没 fit system
        // windows），isAcceptingText 才是「现在真的有输入框在收字」。
        if (!byInsets && !byImm) {
            return false;
        }
        View token = focus != null ? focus : this.webView;
        if (imm != null && token != null) {
            imm.hideSoftInputFromWindow(token.getWindowToken(), 0);
        }
        // 只收键盘不够。WebView 里那个 input 还攥着焦点，输入法连接一直挂着，
        // isAcceptingText() 就永远为真 —— 第二次按返回还是被吞掉。焦点一起撤。
        if (this.webView != null) {
            this.webView.evaluateJavascript("(function(){var a=document.activeElement;a&&a.blur&&a.blur();return 1})()", null);
        }
        return true;
    }

    public void handleBack(boolean predictive) {
        if (hideImeIfShown()) {
            resetBackProgress();
            return;
        }
        String script;
        WebView webView = this.webView;
        if (webView == null) {
            finish();
            return;
        }
        if (predictive) {
            script = "window.hgPredictiveBackCommit ? window.hgPredictiveBackCommit() : (window.hgBack ? window.hgBack() : false)";
        } else {
            script = "window.hgBack ? window.hgBack() : false";
        }
        webView.evaluateJavascript(script, handled -> {
            if (pageReady() && !"true".equals(handled) && !moveTaskToBack(true)) finish();
        });
    }

    @Override
    public void onBackPressed() {
        handleBack(false);
    }

    /**
     * 已经在运行时再收到一次带 spider extra 的 intent 就跑一次自检。
     *
     * 为什么需要它：冷启动那一刻内置代理核心还没起来（实测启动后 0.3 秒时
     * effectiveProxy() 仍是空串），spider 只能直连，撞上被污染的 IPv6 要烧 15 秒。
     * 有了这条，验证流程可以先正常启动、等核心就绪、再补一条 intent 触发 ——
     * 否则每次都要和启动时序赛跑。
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.hasExtra("spider_demo")) {
            String id = intent.getStringExtra("spider_id");
            String cap = intent.getStringExtra("spider_cap");
            String argsRaw = intent.getStringExtra("spider_args");
            int timeout = intent.getIntExtra("spider_timeout", 15000);
            this.requests.execute(() -> {
                try {
                    JSONObject args = argsRaw == null || argsRaw.length() == 0
                            ? new JSONObject() : new JSONObject(argsRaw);
                    long t0 = System.currentTimeMillis();
                    JSONObject payload = SpiderStore.call(this, id,
                            cap == null || cap.length() == 0 ? "home" : cap, args, timeout);
                    Log.i("HG.Spider", "真源 " + id + "." + cap + " ok "
                            + (System.currentTimeMillis() - t0) + "ms payload="
                            + payload.toString().substring(0, Math.min(600, payload.toString().length())));
                } catch (Throwable e) {
                    Log.e("HG.Spider", "真源调用失败：" + e);
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && this.backRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(this.backCallback);
        }
        queue.shutdown();
        requests.shutdownNow();
        this.reports.shutdownNow();
        // 站点侧那个隐藏 WebView（见 SiteFetchWebView）。它挂在 decor 上，
        // 不销毁的话渲染进程会一直留着，定时器和视频缓冲都不退。
        SiteFetchWebView.shutdown();
        // spider 宿主同理：留着渲染进程的话，页面里的定时器和 spider 的
        // 半截 Promise 都不会退。宿主在 :spider 进程里（SpiderService），
        // 这里解绑 + 停服务，进程随之回收。
        SpiderClient.shutdown();
        WebView webView = this.webView;
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidHost");
            webView.destroy();
            this.webView = null;
        }
        if (host == this) {
            host = null;
        }
        super.onDestroy();
    }

    public void pickAvatar() {
        Intent intent = new Intent("android.intent.action.OPEN_DOCUMENT");
        intent.addCategory("android.intent.category.OPENABLE");
        intent.setType("image/*");
        startActivityForResult(intent, AVATAR_PICKER);
    }

    boolean pageReady() {
        return !isDestroyed() && webView != null;
    }

    /** 播放器在主线程调用。页面失效时也要结束等待结果的请求。 */
    void evaluatePlayerScript(String script, ValueCallback<String> callback) {
        if (!pageReady()) {
            callback.onReceiveValue(null);
            return;
        }
        webView.evaluateJavascript(script, callback);
    }

    void evaluateScript(String script) {
        if (pageReady()) webView.evaluateJavascript(script, null);
    }

    boolean postScript(String script) {
        if (!pageReady()) return false;
        runOnUiThread(() -> evaluateScript(script));
        return true;
    }

    final class Bridge {
        /** 上一次触感的时间戳，用来压掉同一帧里叠上来的重复震动。 */
        private volatile long hapticLastAt;

        @JavascriptInterface
        public void setDetailMode(boolean enabled) {
            runOnUiThread(() -> {
                if (!pageReady() || detailSystemBars == enabled) return;
                detailSystemBars = enabled;
                applySystemBars();
            });
        }

        @JavascriptInterface
        public void setBackEnabled(boolean enabled) {
            runOnUiThread(() -> {
                if (pageReady()) updateBackRegistration(enabled);
            });
        }

        /**
         * 触感反馈。前端每一个「按下去有反应」的动作都会调这里，让手指也收到信号。
         *
         * 走 @JavascriptInterface 而不是桥指令：桥是异步的（回包走 evaluateJavascript），
         * 一次点击要等一个来回才震，那就晚了 —— 震动必须和按压同帧。
         *
         * 强度只用四档，名字按「用户感受到了什么」取，不按毫秒数取：
         *   light   —— 选项切换、页签、开关（10ms，像按到实体键）
         *   medium  —— 进入下一屏、提交（18ms）
         *   success —— 做成了（双段，先重后轻）
         *   error   —— 失败了（三段急促）
         * 系统里关掉「触感反馈」时 Vibrator.hasVibrator() 仍为 true，但这里不去猜 ——
         * 用户在系统设置里关的开关由系统自己拦，App 侧不做二次判断。
         */
        @JavascriptInterface
        public void haptic(final String kind) {
            if (this.hapticLastAt != 0 && System.currentTimeMillis() - this.hapticLastAt < 24) {
                return;
            }
            this.hapticLastAt = System.currentTimeMillis();
            final Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            final String name = kind == null ? "light" : kind;
            // 有的 ROM 在振动器被别的 App 占着时抛异常，触感不该把页面搞崩。
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    int id;
                    if ("error".equals(name)) {
                        id = VibrationEffect.EFFECT_DOUBLE_CLICK;
                    } else if ("success".equals(name)) {
                        id = VibrationEffect.EFFECT_CLICK;
                    } else if ("medium".equals(name)) {
                        id = VibrationEffect.EFFECT_HEAVY_CLICK;
                    } else {
                        id = VibrationEffect.EFFECT_TICK;
                    }
                    vibrator.vibrate(VibrationEffect.createPredefined(id));
                    return;
                }
                long[] pattern;
                if ("error".equals(name)) {
                    pattern = new long[]{0, 18, 42, 18, 42, 18};
                } else if ("success".equals(name)) {
                    pattern = new long[]{0, 16, 40, 10};
                } else if ("medium".equals(name)) {
                    pattern = new long[]{0, 18};
                } else {
                    pattern = new long[]{0, 10};
                }
                vibrator.vibrate(pattern, -1);
            } catch (Exception ignored) {
                // 触感是锦上添花，失败就当没有。
            }
        }

        /**
         * 前端未捕获异常与未处理 rejection 的唯一入口。见 assets/js-errors.js。
         *
         * <p><b>和 {@code request("report", …)} 的区别只有一条：不回包。</b> 桥那条路
         * 走完会灌一句 {@code window.NativeCallbacks.resolve(id, …)}，而
         * {@code NativeCallbacks} 定义在 app.js —— app.js 整份没执行时这一句自己就是
         * 个 TypeError，被钩子接住再报一次就是死循环。偏偏「app.js 没跑起来」正是
         * 这条链最该抓到的故障，所以它不能有回程。
         *
         * <p>参数是一条完整事件 {@code {kind,name,props}}，和前端 {@code track()} 同形，
         * 只是不带 source —— 不传才能让 {@link Report#build} 回落到 SiteProfile 装配时
         * 挂上的真实源标签（前端那个 contentSource 恒为 hongguo，传了就是假源）。
         *
         * <p>线程：{@link #reports}。js-errors.js 已经把量压到每会话 50 条以内，这里
         * 只是再兜一层 —— 一个坏掉的渲染循环不该把请求池顶住。
         */
        @JavascriptInterface
        public void reportJs(final String json) {
            if (json == null || json.isEmpty()) {
                return;
            }
            MainActivity.this.reports.execute(() -> {
                try {
                    Report.fromFrontend(new JSONObject(json));
                } catch (Throwable ignored) {
                    // 上报失败不影响页面，也不该在 logcat 里制造噪音。
                }
            });
        }

        @JavascriptInterface
        public void request(String id, String action, String json) {
            try {
                String owner = commands.pendingWriteOwner(action);
                queue.execute(action, () -> runRequest(id, action, json, owner));
            } catch (RuntimeException error) {
                reject(id, action, error);
            }
        }

        private void runRequest(String id, String action, String json, String owner) {
            try {
                Object result = commands.dispatchQueued(action, new JSONObject(json), owner);
                String value = result == null || result instanceof JSONObject || result instanceof Boolean || result instanceof Number
                        ? String.valueOf(result) : JSONObject.quote(String.valueOf(result));
                String script = "window.NativeCallbacks.resolve(" + JSONObject.quote(id) + "," + value + ")";
                String userId = result instanceof JSONObject ? ((JSONObject) result).optString("userId") : "";
                runOnUiThread(() -> {
                    if (!pageReady()) return;
                    evaluateScript(script);
                    if (userId.isEmpty()) return;
                    if ("login".equals(action) || "register".equals(action)) {
                        requests.execute(() -> {
                            syncAccount("登录后片单稍后同步");
                            refreshAccount(userId, false);
                        });
                    } else if ("account".equals(action)) {
                        requests.execute(() -> refreshAccount(userId, true));
                    }
                });
            } catch (Exception error) {
                reject(id, action, error);
            }
        }

        private void reject(String id, String action, Exception error) {
            Log.e(TAG, action + " failed", error);
            String message = error.getMessage() == null ? "请求失败" : error.getMessage();
            postScript("window.NativeCallbacks.reject(" + JSONObject.quote(id) + "," + JSONObject.quote(message) + ")");
        }
    }

    private void refreshAccount(String userId, boolean verifySession) {
        try {
            JSONObject profile = account.refreshProfile();
            if (verifySession) {
                ParseUser user = ParseUser.getCurrentUser();
                if (user == null || !userId.equals(user.getObjectId())) return;
            }
            if (userId.equals(profile.optString("userId"))) {
                postScript("window.hgAccountRefreshed && window.hgAccountRefreshed(" + profile + ")");
            }
        } catch (Exception error) {
            Log.w(TAG, "账号后台刷新稍后重试", error);
        }
    }
}
