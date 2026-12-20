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

/** 目录和播放解析从桥入队起计时。Android 两个进程的 nanoTime 均来自系统单调时钟。 */
final class CatalogBudget {
    static final int TOTAL_MS = 8000;
    static final int PLAYBACK_MS = 15000;
    static final String PLAYBACK_TIMEOUT = "播放地址解析超时";
    static final int ATTEMPT_MS = 5000;
    static final int BACKGROUND_MS = 2500;
    private static final ThreadLocal<CatalogBudget> ACTIVE = new ThreadLocal<>();
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1);
    // 系统 DNS 可能无视中断。隔离阻塞调用并限制残留线程数，避免占住桥和 netAll。
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(0, 16, 30,
            TimeUnit.SECONDS, new SynchronousQueue<>(), r -> new Thread(r, "catalog-io"));
    static { TIMER.setRemoveOnCancelPolicy(true); }

    private final long submitted = System.nanoTime();
    volatile long deadline;
    private enum Kind { NORMAL, BACKGROUND, DETAIL, PLAYBACK }
    private final Kind kind;
    final boolean interactive;
    private volatile boolean closed;

    CatalogBudget(long deadline, boolean background) { this(deadline, background ? Kind.BACKGROUND : Kind.NORMAL); }

    private CatalogBudget(long deadline, Kind kind) {
        this.deadline = deadline;
        this.kind = kind;
        this.interactive = kind == Kind.DETAIL;
    }

    boolean isBackground() { return kind == Kind.BACKGROUND; }
    boolean isPlayback() { return kind == Kind.PLAYBACK; }

    CatalogBudget withDeadline(long end) { return new CatalogBudget(Math.min(deadline, end), kind); }

    static CatalogBudget playback(int requestedMs) {
        int ms = requestedMs > 0 ? Math.min(requestedMs, PLAYBACK_MS) : PLAYBACK_MS;
        return new CatalogBudget(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms), Kind.PLAYBACK);
    }

    static CatalogBudget fromSpider(JSONObject request) throws Exception {
        boolean play = "play".equals(request.optString("cap"));
        if (!request.has("catalogDeadlineNs")) return play ? playback(request.optInt("timeoutMs")) : null;
        long end = request.getLong("catalogDeadlineNs");
        return play ? new CatalogBudget(end, Kind.PLAYBACK) : new CatalogBudget(end, request.optBoolean("background"));
    }

    long elapsedMs() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitted); }

    static CatalogBudget start(int requestedMs) {
        return start(requestedMs, false);
    }

    static CatalogBudget start(int requestedMs, boolean background) {
        return start(requestedMs, background, false);
    }

    static CatalogBudget forBridge(String action, JSONObject args) {
        String priority = args.optString("priority");
        // REST 的 episode 借 detail 桥，AGE 第二阶段走 http。两者只接收前端剩余时间。
        if (("spider".equals(action) && "play".equals(args.optString("cap")))
                || (("detail".equals(action) || "http".equals(action)) && "playback".equals(priority))) {
            return playback(args.optInt("timeoutMs"));
        }
        boolean detail = "detail".equals(action) || "detail".equals(args.optString("cap"));
        boolean interactive = detail && "interactive".equals(priority);
        int requested = args.optInt("timeoutMs");
        if (interactive && !"spider".equals(action)) {
            requested = requested > 0 ? Math.min(requested, TOTAL_MS) : TOTAL_MS;
        }
        return start(requested, "background".equals(priority), interactive);
    }

    private static CatalogBudget start(int requestedMs, boolean background, boolean interactive) {
        // 仅显式打开详情可额外等待一个后台任务。实际执行仍不超过 8 秒。
        int limit = background ? BACKGROUND_MS : interactive ? TOTAL_MS + BACKGROUND_MS : TOTAL_MS;
        int ms = requestedMs > 0 ? Math.min(requestedMs, limit) : limit;
        return new CatalogBudget(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms),
                background ? Kind.BACKGROUND : interactive ? Kind.DETAIL : Kind.NORMAL);
    }

    // 第一次实际派发后只允许缩短。多轮回填或重试不能再领取排队余量。
    long executionDeadline() {
        if (interactive) deadline = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TOTAL_MS));
        return deadline;
    }

    static boolean applies(String action, JSONObject args) {
        if ("http".equals(action)) return "playback".equals(args.optString("priority"));
        if ("detail".equals(action)) return !args.optString("id").startsWith("__");
        if (!"spider".equals(action) || !"call".equals(args.optString("op"))) return false;
        String cap = args.optString("cap", "home");
        return "play".equals(cap) || isCatalogCap(cap);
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
        if (left == 0 || Thread.currentThread().isInterrupted()) throw expired();
        return left;
    }

    static SocketTimeoutException timeout() { return new SocketTimeoutException("内容请求超时"); }
    SocketTimeoutException expired() { return isPlayback() ? new SocketTimeoutException(PLAYBACK_TIMEOUT) : timeout(); }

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
                    reply.accept(null, expired());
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
        // 播放解析可用完本次剩余时间，目录单次尝试仍受 5 秒上限约束。
        CatalogBudget child = withDeadline(isPlayback() ? deadline
                : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ATTEMPT_MS));
        FutureTask<T> task = new FutureTask<>(() -> child.run(work));
        try {
            IO.execute(task);
            return task.get(child.requireMs(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(cause);
        } catch (TimeoutException error) {
            throw expired();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw expired();
        } catch (java.util.concurrent.RejectedExecutionException error) {
            throw new IOException("网络请求繁忙", error);
        } finally {
            child.close();
            task.cancel(true);
        }
    }
}
