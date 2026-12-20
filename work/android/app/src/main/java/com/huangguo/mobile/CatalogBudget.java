package com.huangguo.mobile;

import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/** 目录请求从桥入队起计时。Android 两个进程的 nanoTime 均来自系统单调时钟。 */
final class CatalogBudget {
    static final int TOTAL_MS = 8000;
    static final int ATTEMPT_MS = 5000;
    private static final ThreadLocal<CatalogBudget> ACTIVE = new ThreadLocal<>();
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1);
    // 系统 DNS 可能无视中断。隔离阻塞调用并限制残留线程数，避免占住桥和 netAll。
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(0, 16, 30,
            TimeUnit.SECONDS, new SynchronousQueue<>(), r -> new Thread(r, "catalog-io"));
    static { TIMER.setRemoveOnCancelPolicy(true); }

    final long deadline;
    private volatile boolean closed;

    CatalogBudget(long deadline) { this.deadline = deadline; }

    static CatalogBudget start(int requestedMs) {
        int ms = requestedMs > 0 ? Math.min(requestedMs, TOTAL_MS) : TOTAL_MS;
        return new CatalogBudget(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms));
    }

    static boolean applies(String action, JSONObject args) {
        if ("detail".equals(action)) return !args.optString("id").startsWith("__");
        if (!"spider".equals(action) || !"call".equals(args.optString("op"))) return false;
        return isCatalogCap(args.optString("cap", "home"));
    }

    static boolean isCatalogCap(String cap) {
        if (cap == null) return false;
        switch (cap) {
            case "__meta": case "home": case "category": case "search": case "detail":
            case "tags": case "tagList": case "recommend": case "newest": case "reconcile": return true;
            default: return false;
        }
    }

    static CatalogBudget current() { return ACTIVE.get(); }
    void close() { closed = true; }

    long remainingMs() {
        if (closed) return 0;
        long left = deadline - System.nanoTime();
        return left <= 0 ? 0 : Math.max(1, TimeUnit.NANOSECONDS.toMillis(left));
    }

    long requireMs() throws SocketTimeoutException {
        long left = remainingMs();
        if (left == 0 || Thread.currentThread().isInterrupted()) throw timeout();
        return left;
    }

    static SocketTimeoutException timeout() { return new SocketTimeoutException("内容请求超时"); }

    static String safeMessage(String text) {
        return text == null ? "内容请求失败" : text.replaceAll("(?i)https?://[^\\s]+", "[地址]");
    }

    <T> T run(Callable<T> work) throws Exception {
        requireMs();
        CatalogBudget previous = ACTIVE.get();
        ACTIVE.set(this);
        try { return work.call(); }
        finally {
            if (previous == null) ACTIVE.remove(); else ACTIVE.set(previous);
        }
    }

    // 定时器独立于内容池。即使任务仍在排队或同步 Binder 卡住，也只回调一次。
    void enqueue(Executor pool, Callable<Object> work, BiConsumer<Object, Exception> reply) {
        FutureTask<Object> task = new FutureTask<Object>(() -> run(work)) {
            @Override protected void done() {
                close();
                if (isCancelled()) {
                    AiiHttp.log("stage=bridge result=deadline");
                    reply.accept(null, timeout());
                    return;
                }
                Object value;
                try { value = get(); }
                catch (Exception e) {
                    Throwable cause = e.getCause();
                    reply.accept(null, cause instanceof Exception ? (Exception) cause : e);
                    return;
                }
                reply.accept(value, null);
            }
        };
        java.util.concurrent.ScheduledFuture<?> alarm = TIMER.schedule(
                () -> task.cancel(true), remainingMs(), TimeUnit.MILLISECONDS);
        try {
            pool.execute(() -> {
                try { task.run(); } finally { alarm.cancel(false); }
            });
        } catch (RuntimeException rejected) {
            alarm.cancel(false);
            throw rejected;
        }
    }

    <T> T attempt(Callable<T> work) throws Exception {
        requireMs();
        CatalogBudget child = new CatalogBudget(Math.min(deadline,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ATTEMPT_MS)));
        FutureTask<T> task = new FutureTask<>(() -> child.run(work));
        try {
            IO.execute(task);
            return task.get(child.requireMs(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(cause);
        } catch (TimeoutException error) {
            throw timeout();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw timeout();
        } catch (java.util.concurrent.RejectedExecutionException error) {
            throw new IOException("网络请求繁忙", error);
        } finally {
            child.close();
            task.cancel(true);
        }
    }
}
