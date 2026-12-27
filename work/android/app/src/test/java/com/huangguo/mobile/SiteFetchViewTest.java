package com.huangguo.mobile;

import android.app.Activity;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.shadows.ShadowLooper.idleMainLooper;

/** 暂停主线程，在创建、求值和销毁之间确定地插入关闭或渲染退出。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class SiteFetchViewTest {
    @After public void cleanup() {
        SiteFetchWebView.init(null);
        MainActivity.host = null;
        idleMainLooper();
    }

    private static <T> FutureTask<T> waiting(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        Thread worker = new Thread(task);
        worker.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (worker.getState() != Thread.State.TIMED_WAITING && !task.isDone()) {
            if (System.nanoTime() > deadline) {
                task.cancel(true);
                fail("后台任务未进入等待");
            }
            Thread.sleep(1);
        }
        if (task.isDone()) task.get();
        return task;
    }

    private static FutureTask<Void> ensure(SiteFetchView channel) throws Exception {
        return waiting(() -> { channel.ensure(); return null; });
    }

    private static void assertClosed(FutureTask<?> task) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IOException);
        assertTrue(failure.getCause().getMessage().contains("已关闭"));
    }

    @Test public void queuedCreationCannotReviveClosedOrInterruptedChannel() throws Exception {
        Activity host = Robolectric.buildActivity(Activity.class).setup().get();
        ViewGroup decor = (ViewGroup) host.getWindow().getDecorView();
        int children = decor.getChildCount();
        SiteFetchView page = new SiteFetchView(host, null, false);
        SiteFetchView image = new SiteFetchView(host, null, true);
        FutureTask<Void> create = ensure(page);
        page.close();
        assertClosed(create);
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, image::ensure);
        } finally {
            Thread.interrupted();
        }
        idleMainLooper();
        assertNull(page.current());
        assertNull(image.current());
        assertEquals(children, decor.getChildCount());
        assertThrows(IOException.class, page::ensure);
        image.close();
    }

    @Test public void rendererLossCancelsEvaluationAndBridgeWithoutTouchingSibling() throws Exception {
        Activity host = Robolectric.buildActivity(Activity.class).setup().get();
        ViewGroup decor = (ViewGroup) host.getWindow().getDecorView();
        int children = decor.getChildCount();
        SiteFetchView page = new SiteFetchView(host, null, false);
        SiteFetchView image = new SiteFetchView(host, null, true);
        FutureTask<Void> first = ensure(page), second = ensure(page), sibling = ensure(image);
        idleMainLooper();
        first.get(2, TimeUnit.SECONDS);
        second.get(2, TimeUnit.SECONDS);
        sibling.get(2, TimeUnit.SECONDS);
        assertEquals(children + 2, decor.getChildCount());
        WebView old = page.current(), other = image.current();
        assertSame(decor, other.getParent());
        assertSame(page.requests(), shadowOf(old).getJavascriptInterface("__hgSiteRecv"));
        assertNull(shadowOf(other).getJavascriptInterface("__hgSiteRecv"));
        WebViewClient client = old.getWebViewClient();
        SiteFetchDocument document = SiteFetchDocument.forWebView(page, 10, null);
        FutureTask<String> eval = waiting(() -> document.eval("document.title"));
        idleMainLooper();
        ValueCallback<String> late = shadowOf(old).getLastEvaluatedJavascriptCallback();
        assertNotNull(late);
        FutureTask<byte[]> stream = waiting(() -> page.requests().fetchBytes("https://demo.invalid/stream"));
        document.load("https://demo.invalid/late");
        assertTrue(client.onRenderProcessGone(old, null));
        assertClosed(eval);
        assertClosed(stream);
        assertTrue(shadowOf(old).wasDestroyCalled());
        assertNull(old.getParent());
        assertEquals(children + 1, decor.getChildCount());
        late.onReceiveValue("\"旧结果\"");
        client.onPageStarted(old, "about:blank", null);
        client.onPageFinished(old, "about:blank");
        idleMainLooper();
        assertNull(shadowOf(old).getLastLoadedUrl());
        assertEquals("document.title", shadowOf(old).getLastEvaluatedJavascript());
        assertSame(other, image.current());
        assertFalse(shadowOf(other).wasDestroyCalled());
        image.close();
        assertTrue(shadowOf(other).wasDestroyCalled());
        assertEquals(children, decor.getChildCount());
    }

    @Test public void overlappingImageCallsShareOneViewAndRebuildAfterRendererLoss() throws Exception {
        MainActivity.host = Robolectric.buildActivity(MainActivity.class).get();
        ViewGroup decor = (ViewGroup) MainActivity.host.getWindow().getDecorView();
        int children = decor.getChildCount();
        FutureTask<byte[]> a = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/a"));
        FutureTask<byte[]> b = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/b"));
        idleMainLooper();
        assertEquals(children + 1, decor.getChildCount());
        WebView old = (WebView) decor.getChildAt(children);
        WebViewClient client = old.getWebViewClient();
        assertTrue(client.onRenderProcessGone(old, null));
        assertClosed(a);
        assertClosed(b);
        assertTrue(shadowOf(old).wasDestroyCalled());
        assertEquals(children, decor.getChildCount());
        FutureTask<byte[]> next = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/c"));
        idleMainLooper();
        WebView replacement = (WebView) decor.getChildAt(children);
        assertNotSame(old, replacement);
        client.onRenderProcessGone(old, null);
        assertFalse(shadowOf(replacement).wasDestroyCalled());
        SiteFetchWebView.shutdown();
        SiteFetchWebView.shutdown();
        assertClosed(next);
        assertTrue(shadowOf(replacement).wasDestroyCalled());
        assertEquals(children, decor.getChildCount());
    }

    @Test public void backgroundCloseInvalidatesHeadlessPageBeforeMainThreadCleanup() throws Exception {
        SiteFetchView page = new SiteFetchView(null, RuntimeEnvironment.getApplication(), false);
        FutureTask<Void> created = ensure(page);
        idleMainLooper();
        created.get(2, TimeUnit.SECONDS);
        WebView old = page.current();
        assertNull(old.getParent());
        FutureTask<Void> close = new FutureTask<>(page::close, null);
        new Thread(close).start();
        close.get(2, TimeUnit.SECONDS);
        assertNull(page.current());
        assertFalse(shadowOf(old).wasDestroyCalled());
        idleMainLooper();
        assertTrue(shadowOf(old).wasDestroyCalled());
        assertNull(shadowOf(old).getJavascriptInterface("__hgSiteRecv"));
    }

    @Test public void lateShutdownFromPreviousActivityLeavesCurrentChannelAlive() throws Exception {
        MainActivity first = Robolectric.buildActivity(MainActivity.class).get();
        MainActivity second = Robolectric.buildActivity(MainActivity.class).get();
        MainActivity.host = first;
        ViewGroup oldDecor = (ViewGroup) first.getWindow().getDecorView();
        int oldCount = oldDecor.getChildCount();
        FutureTask<byte[]> old = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/old"));
        idleMainLooper();
        WebView previous = (WebView) oldDecor.getChildAt(oldCount);

        MainActivity.host = second;
        ViewGroup decor = (ViewGroup) second.getWindow().getDecorView();
        int children = decor.getChildCount();
        FutureTask<byte[]> current = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/current"));
        idleMainLooper();
        assertClosed(old);
        assertTrue(shadowOf(previous).wasDestroyCalled());
        assertEquals(oldCount, oldDecor.getChildCount());
        WebView active = (WebView) decor.getChildAt(children);
        SiteFetchWebView.shutdown(first);
        idleMainLooper();
        assertFalse(current.isDone());
        assertFalse(shadowOf(active).wasDestroyCalled());
        assertSame(decor, active.getParent());
        SiteFetchWebView.shutdown(second);
        assertClosed(current);
        assertTrue(shadowOf(active).wasDestroyCalled());
        assertEquals(children, decor.getChildCount());
    }

    @Test public void serviceReleaseCancelsHeadlessWorkAndForgetsApplication() throws Exception {
        SiteFetchWebView.init(RuntimeEnvironment.getApplication());
        FutureTask<byte[]> inFlight = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/old"));
        idleMainLooper();
        SiteFetchWebView.shutdown(null);
        assertFalse(inFlight.isDone());
        SiteFetchWebView.init(null);
        assertClosed(inFlight);
        FutureTask<byte[]> released = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/released"));
        idleMainLooper();
        ExecutionException failure = assertThrows(ExecutionException.class, () -> released.get(2, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("没有可用的宿主页面"));

        SiteFetchWebView.init(RuntimeEnvironment.getApplication());
        FutureTask<byte[]> restarted = waiting(() -> SiteFetchWebView.fetchImage("https://demo.invalid/new"));
        idleMainLooper();
        SiteFetchWebView.init(null);
        assertClosed(restarted);
    }
}
