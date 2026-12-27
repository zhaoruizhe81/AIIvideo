package com.huangguo.mobile;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static com.huangguo.mobile.SiteFetchDocument.onMain;
import static com.huangguo.mobile.SiteFetchWebView.log;

/** 一条通道只拥有一代 WebView。关闭后永不重新绑定，旧回调始终指向旧通道。 */
final class SiteFetchView {
    private final WeakReference<Activity> host;
    private final Context application;
    private final boolean image;
    private final SiteFetchRequests requests;
    private final Set<CompletableFuture<String>> pending = new HashSet<>();
    private final CountDownLatch closed = new CountDownLatch(1);

    // 仅主线程读写。创建、挂载全部成功后才发布。
    private WebView view;
    private FrameLayout holder;

    SiteFetchView(Activity activity, Context application, boolean image) {
        this.host = new WeakReference<>(activity);
        this.application = activity == null ? application : null;
        this.image = image;
        this.requests = image ? null : new SiteFetchRequests((script, missing) -> onMain(() -> {
            if (current() == null) {
                missing.run();
                return;
            }
            try {
                String js = script.get();
                if (js != null) view.evaluateJavascript(js, null);
            } catch (RuntimeException e) {
                log("站点脚本投递失败：" + e);
                missing.run();
            }
        }));
    }

    SiteFetchRequests requests() { return requests; }

    boolean isClosed() { return closed.getCount() == 0; }

    void checkOpen() throws IOException {
        if (isClosed()) throw new IOException("站点 WebView 已关闭。");
    }

    void pause(long millis) throws InterruptedException, IOException {
        if (closed.await(millis, TimeUnit.MILLISECONDS)) checkOpen();
    }

    WebView current() { return isClosed() ? null : view; }

    /** 创建和 JS 求值共用等待表。先登记再投递，关闭、超时和中断都能撤销未执行的任务。 */
    String awaitMain(long seconds, Consumer<CompletableFuture<String>> action) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        synchronized (this) {
            checkOpen();
            pending.add(result);
        }
        try {
            onMain(() -> {
                if (isClosed() || result.isDone()) return;
                try {
                    action.accept(result);
                } catch (Throwable e) {
                    result.completeExceptionally(e);
                }
            });
            return result.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (ExecutionException e) {
            throw new IOException((image ? "图片通道" : "站点侧") + " WebView 操作失败：" + e.getCause(), e.getCause());
        } finally {
            synchronized (this) {
                pending.remove(result);
                result.cancel(false);
            }
        }
    }

    void ensure() throws Exception {
        if (awaitMain(image ? 8 : 45, this::createIfMissing) != null) return;
        if (image) throw new IllegalStateException("等待主线程超时：图片通道 WebView 没建出来（主线程被占住）");
        throw new IOException("站点侧 WebView 建不起来（等主线程超时）。");
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void createIfMissing(CompletableFuture<String> result) {
        Activity activity = host.get();
        Context context = activity != null ? activity : application;
        if (context == null || (activity != null && (activity.isFinishing() || activity.isDestroyed()))) {
            result.completeExceptionally(new IOException("没有可用的宿主页面。"));
            return;
        }
        if (view != null) {
            result.complete("");
            return;
        }

        WebView created = new WebView(context);
        FrameLayout box = null;
        try {
            WebSettings settings = created.getSettings();
            settings.setJavaScriptEnabled(true);
            if (image) settings.setBlockNetworkImage(false);
            else settings.setDomStorageEnabled(true);
            settings.setUserAgentString(SiteFetchWebView.chromeUa(settings));
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            created.setWebViewClient(image ? new Client() : new PageClient());
            if (!image) {
                created.addJavascriptInterface(requests, "__hgSiteRecv");
                SiteFetchWebView.applyCookieHint();
                SiteFetchWebView.installStealthEarly(created);
            }
            if (activity != null) {
                ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
                if (image) {
                    created.setVisibility(View.GONE);
                    decor.addView(created, new FrameLayout.LayoutParams(1, 1));
                } else {
                    box = new FrameLayout(activity);
                    box.setVisibility(View.GONE);
                    box.addView(created, new FrameLayout.LayoutParams(1, 1));
                    decor.addView(box, new ViewGroup.LayoutParams(1, 1));
                }
            }
            synchronized (this) {
                if (isClosed() || result.isDone()) return;
                view = created;
                holder = box;
                result.complete("");
            }
        } finally {
            if (view != created) dispose(created, box, false);
        }
    }

    private class Client extends WebViewClient {
        @Override public boolean onRenderProcessGone(WebView lost, RenderProcessGoneDetail detail) {
            if (lost == view) {
                log((image ? "图片通道" : "站点页面") + "渲染进程已退出");
                invalidate();
                destroyNow(true);
            }
            return true;
        }
    }

    private final class PageClient extends Client {
        @Override public void onPageStarted(WebView source, String url, android.graphics.Bitmap icon) {
            if (source == current()) source.evaluateJavascript(SiteFetchWebView.STEALTH_JS, null);
        }

        @Override public void onReceivedError(WebView source, android.webkit.WebResourceRequest request,
                                               android.webkit.WebResourceError error) {
            if (source == current()) log("加载失败 " + request.getUrl().getHost() + " code=" + error.getErrorCode());
        }

        @Override public void onPageFinished(WebView source, String url) {
            if (source != current()) return;
            source.evaluateJavascript(
                    "(document.title||'').length + '|' + (document.body?document.body.innerText.length:0)",
                    value -> {
                        if (source == current()) log("页面加载完 " + SiteFetchWebView.hostOf(url) + " title/innerText=" + value);
                    });
        }

        @Override public boolean shouldOverrideUrlLoading(WebView source, android.webkit.WebResourceRequest request) {
            return false;
        }
    }

    private synchronized boolean invalidate() {
        if (isClosed()) return false;
        closed.countDown();
        if (requests != null) requests.close();
        for (CompletableFuture<String> result : pending) {
            result.completeExceptionally(new IOException("站点 WebView 已关闭。"));
        }
        pending.clear();
        return true;
    }

    void close() {
        if (!invalidate()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) destroyNow(false);
        else onMain(() -> destroyNow(false));
    }

    private void destroyNow(boolean rendererGone) {
        WebView old = view;
        FrameLayout box = holder;
        view = null;
        holder = null;
        if (old != null) dispose(old, box, rendererGone);
    }

    private void dispose(WebView old, FrameLayout box, boolean rendererGone) {
        // 已退出的渲染进程只做摘除和销毁。每一步独立收尾，避免异常跳过后续清理。
        if (!rendererGone) {
            cleanup(old::stopLoading);
            cleanup(() -> old.loadUrl("about:blank"));
            if (!image) cleanup(() -> old.removeJavascriptInterface("__hgSiteRecv"));
        }
        detach(old);
        if (box != null) detach(box);
        cleanup(old::destroy);
    }

    private static void detach(View child) {
        cleanup(() -> {
            if (child.getParent() instanceof ViewGroup) ((ViewGroup) child.getParent()).removeView(child);
        });
    }

    private static void cleanup(Runnable step) {
        try {
            step.run();
        } catch (Throwable e) {
            log("清理站点 WebView 失败：" + e);
        }
    }
}
