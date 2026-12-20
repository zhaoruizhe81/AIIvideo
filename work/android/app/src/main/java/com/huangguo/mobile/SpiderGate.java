package com.huangguo.mobile;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** 只有一个脚本宿主。已运行的调用正常收尾，预热只用空闲时间。 */
final class SpiderGate {
    private final ArrayDeque<Object> waiting = new ArrayDeque<>();
    private boolean busy;

    synchronized void acquire(CatalogBudget catalog, long timeoutMs) throws IOException, InterruptedException {
        if (catalog != null && catalog.isBackground() && (busy || !waiting.isEmpty())) {
            throw new IOException("后台刷新已取消");
        }
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        if (catalog != null) end = Math.min(end, catalog.deadline);
        Object ticket = new Object();
        // 播放可等更久，但不能插队到已在等候的详情前面。
        if (catalog != null && catalog.interactive) waiting.addFirst(ticket);
        else waiting.addLast(ticket);
        try {
            while (busy || waiting.getFirst() != ticket) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    if (catalog != null && catalog.isPlayback()) throw catalog.expired();
                    throw new IOException("spider 排队超时（另一个调用还占着宿主）。");
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            if (catalog != null) catalog.requireMs();
            busy = true;
        } finally {
            waiting.remove(ticket);
            if (!busy) notifyAll();
        }
    }

    synchronized void release() {
        busy = false;
        notifyAll();
    }
}
