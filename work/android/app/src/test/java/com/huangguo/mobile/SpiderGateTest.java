package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class SpiderGateTest {
    private final SpiderGate gate = new SpiderGate();
    private final List<String> order = new ArrayList<>();

    private static CatalogBudget detail() throws Exception {
        return CatalogBudget.forBridge("spider", new JSONObject().put("cap", "detail")
                .put("priority", "interactive").put("timeoutMs", 90000));
    }

    private FutureTask<Void> waitForGate(String name, CatalogBudget budget) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> {
            gate.acquire(budget, 4000);
            try { order.add(name); } finally { gate.release(); }
            return null;
        });
        Thread worker = new Thread(task, name);
        worker.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.sleep(1);
        assertEquals(Thread.State.TIMED_WAITING, worker.getState());
        return task;
    }

    @Test public void clickPassesWaitingCatalogAndLaterWarmupCannotReplaceIt() throws Exception {
        gate.acquire(CatalogBudget.start(0, true), 2000);
        FutureTask<Void> normal, click;
        try {
            normal = waitForGate("分类", CatalogBudget.start(0));
            click = waitForGate("详情", detail());
            IOException error = assertThrows(IOException.class, () -> gate.acquire(CatalogBudget.start(0, true), 2000));
            assertTrue(error.getMessage().contains("取消"));
            assertTrue(order.isEmpty());
        } finally { gate.release(); }
        normal.get(2, TimeUnit.SECONDS);
        click.get(2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList("详情", "分类"), order);
    }

    @Test public void interruptedOrExpiredWaiterCannotBlockNextCall() throws Exception {
        gate.acquire(null, 1000);
        try {
            assertThrows(IOException.class, () -> gate.acquire(detail(), 15));
            assertTrue(waitForGate("放弃", detail()).cancel(true));
        } finally { gate.release(); }
        gate.acquire(CatalogBudget.start(0), 1000);
        gate.release();
        assertTrue(order.isEmpty());
    }

    @Test public void onlySpiderDetailGetsQueueAllowanceAndExecutionCannotRenewIt() throws Exception {
        CatalogBudget click = detail();
        assertTrue(click.remainingMs() > 9500 && click.remainingMs() <= 10500);
        long execution = click.executionDeadline();
        assertTrue(click.remainingMs() <= 8000 && click.remainingMs() > 7500);
        assertEquals(execution, click.executionDeadline());
        JSONObject args = new JSONObject().put("priority", "interactive");
        assertTrue(CatalogBudget.forBridge("detail", args).remainingMs() <= 8000);
        assertFalse(CatalogBudget.forBridge("spider", args.put("cap", "category")).interactive);
        assertTrue(CatalogBudget.forBridge("spider", args.put("priority", "background")).remainingMs() <= 2500);
        assertTrue(CatalogBudget.start(500, true).remainingMs() <= 500);
    }

    @Test public void busyContentPoolDoesNotBlockClick() throws Exception {
        List<Runnable> blocked = new ArrayList<>();
        BridgeQueue queue = new BridgeQueue(blocked::add, () -> false);
        try {
            CountDownLatch click = new CountDownLatch(1);
            queue.executeCatalog(CatalogBudget.start(0, true), () -> fail("预热误入详情队列"));
            queue.executeCatalog(detail(), click::countDown);
            assertTrue(click.await(2, TimeUnit.SECONDS));
            assertEquals(1, blocked.size());
        } finally { queue.shutdown(); }
    }

    @Test public void waitingPlayCannotOvertakeDetailOrRenewItsBudget() throws Exception {
        gate.acquire(null, 2000);
        FutureTask<Void> play, click;
        try {
            play = waitForGate("播放", CatalogBudget.playback(0));
            click = waitForGate("详情", detail());
            IOException timeout = assertThrows(IOException.class, () -> gate.acquire(CatalogBudget.playback(20), 15000));
            assertEquals("播放地址解析超时", timeout.getMessage());
        } finally { gate.release(); }
        play.get(2, TimeUnit.SECONDS);
        click.get(2, TimeUnit.SECONDS);
        assertEquals(Arrays.asList("详情", "播放"), order);
    }

    @Test public void occupiedPlaybackWorkersLeaveDetailFreeAndQueuedPlaybackExpires() throws Exception {
        BridgeQueue queue = new BridgeQueue(task -> fail("误入普通内容池"), () -> false);
        CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 2; i++) queue.executeCatalog(CatalogBudget.playback(0), () -> {
                started.countDown();
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            CountDownLatch click = new CountDownLatch(1);
            queue.executeCatalog(detail(), click::countDown);
            assertTrue(click.await(1, TimeUnit.SECONDS));
            CatalogBudget queued = CatalogBudget.playback(50);
            java.util.concurrent.CompletableFuture<Exception> result = new java.util.concurrent.CompletableFuture<>();
            queued.enqueue(task -> queue.executeCatalog(queued, task), () -> "过期任务", (value, error) -> result.complete(error));
            assertEquals("播放地址解析超时", result.get(1, TimeUnit.SECONDS).getMessage());
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }
}
