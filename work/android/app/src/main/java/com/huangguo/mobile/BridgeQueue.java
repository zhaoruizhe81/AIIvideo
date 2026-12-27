package com.huangguo.mobile;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** 内容池由主界面共享和关闭，其余线程池仅供桥请求使用。 */
final class BridgeQueue {
    private final Executor content;
    // 独立入口避免详情在内容池的四个等待线程后面排队。实际 Spider 仍串行。
    private final ExecutorService details = Executors.newFixedThreadPool(2);
    private final ExecutorService playback = Executors.newFixedThreadPool(2);
    private final ExecutorService local = Executors.newSingleThreadExecutor();
    private final ExecutorService covers = Executors.newFixedThreadPool(2);
    private final ExecutorService updates = Executors.newSingleThreadExecutor();
    private final BooleanSupplier isDownloading;
    private final AtomicBoolean downloadPending = new AtomicBoolean();

    BridgeQueue(Executor content, BooleanSupplier isDownloading) {
        this.content = content;
        this.isDownloading = isDownloading;
    }

    void executeCatalog(CatalogBudget budget, Runnable task) {
        (budget.isPlayback() ? playback : budget.interactive ? details : content).execute(task);
    }

    void executeSource(String command, Runnable task) {
        // 重置会清空片单，须等此前的本地写入完成。其他源操作可能联网。
        String body = command.trim();
        if (body.equals("reset") || body.startsWith("reset?")) local.execute(task);
        else content.execute(task);
    }

    void execute(String action, Runnable task) {
        switch (action == null ? "" : action) {
            case "cached":
            case "clear-content-cache":
            case "library":
            case "offline-list":
            case "offline-add":
            case "offline-action":
            case "library-delete":
            case "library-legacy":
            case "library-claim":
            case "episode-progress":
            case "export-data":
            case "import-data":
            case "source-file-open":
            case "source-file-scan":
            case "source-file-show":
            case "source-file-export":
            case "source-file-install":
            case "source-file-cancel":
            case "bookmark":
            case "bookmark-state":
            case "like":
            case "like-state":
            case "clear-likes":
            case "search-history":
            case "migrate-search":
            case "save-search":
            case "clear-search":
            case "progress":
            case "clear-history":
            case "clear-bookmarks":
            case "get-progress":
            case "get-latest-progress":
            case "window-insets":
            case "app-version":
            case "cached-update": // 仅读快照，不等待下载完成。
            case "cover-diag":
                local.execute(task);
                break;
            case "cover":
                covers.execute(task);
                break;
            case "check-update":
                updates.execute(task);
                break;
            case "download-update":
                enqueueDownload(task);
                break;
            default:
                content.execute(task);
        }
    }

    private void enqueueDownload(Runnable task) {
        // 检查更新也可能占用更新线程，排队期间下载器还未置忙。
        if (isDownloading.getAsBoolean() || !downloadPending.compareAndSet(false, true)) {
            throw new IllegalStateException("已有更新在下载中");
        }
        try {
            updates.execute(() -> {
                try {
                    task.run();
                } finally {
                    downloadPending.set(false);
                }
            });
        } catch (RejectedExecutionException error) {
            downloadPending.set(false);
            throw error;
        }
    }

    void shutdown() {
        playback.shutdownNow();
        details.shutdownNow();
        updates.shutdownNow();
        local.shutdownNow();
        covers.shutdownNow();
    }
}
