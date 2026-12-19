package com.huangguo.mobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;

public class BridgeQueueTest {
    private final AtomicBoolean downloading = new AtomicBoolean();
    private final BridgeQueue queue = new BridgeQueue(Runnable::run, downloading::get);

    @After public void close() {
        queue.shutdown();
    }

    @Test public void queuedDownloadRejectsDuplicatesWithoutBlockingLocalOrContent() throws Exception {
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> checkThread = new AtomicReference<>();
        AtomicReference<Thread> downloadThread = new AtomicReference<>();
        queue.execute("check-update", () -> {
            checkThread.set(Thread.currentThread());
            checking.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(checking.await(2, TimeUnit.SECONDS));
        assertNotSame(Thread.currentThread(), checkThread.get());
        queue.execute("download-update", () -> downloadThread.set(Thread.currentThread()));
        assertBusy();
        CountDownLatch available = new CountDownLatch(2);
        queue.execute("cached-update", available::countDown);
        queue.execute("detail", available::countDown);
        assertTrue(available.await(2, TimeUnit.SECONDS));
        assertNull(downloadThread.get());
        release.countDown();
        // 同队列的下一次检查开始时，下载的 finally 已经执行。
        CountDownLatch drained = new CountDownLatch(1);
        queue.execute("check-update", drained::countDown);
        assertTrue(drained.await(2, TimeUnit.SECONDS));
        assertSame(checkThread.get(), downloadThread.get());
        CountDownLatch retried = new CountDownLatch(1);
        queue.execute("download-update", retried::countDown);
        assertTrue(retried.await(2, TimeUnit.SECONDS));
    }

    @Test public void bookmarkWritesRunInOrderOnLocalQueueDespiteContentWork() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(5);
        CountDownLatch contentDone = new CountDownLatch(1);
        AtomicReference<Thread> localThread = new AtomicReference<>();
        AtomicReference<Thread> contentThread = new AtomicReference<>();
        AtomicBoolean sameThread = new AtomicBoolean(true);
        List<String> order = new CopyOnWriteArrayList<>();
        queue.execute("library", () -> {
            localThread.set(Thread.currentThread());
            order.add("library");
            blocked.countDown();
            await(release);
            done.countDown();
        });
        assertTrue("本地队列未启动", blocked.await(2, TimeUnit.SECONDS));
        for (String action : Arrays.asList("bookmark", "bookmark-state", "clear-history", "clear-bookmarks")) {
            queue.execute(action, () -> {
                if (Thread.currentThread() != localThread.get()) sameThread.set(false);
                order.add(action);
                done.countDown();
            });
        }
        queue.execute("detail", () -> {
            contentThread.set(Thread.currentThread());
            contentDone.countDown();
        });
        assertTrue("内容任务被本地写入阻塞", contentDone.await(2, TimeUnit.SECONDS));
        assertNotSame(localThread.get(), contentThread.get());
        assertEquals(Arrays.asList("library"), new ArrayList<>(order));
        release.countDown();
        assertTrue("本地写入未完成", done.await(2, TimeUnit.SECONDS));
        assertEquals(Arrays.asList("library", "bookmark", "bookmark-state", "clear-history", "clear-bookmarks"),
                new ArrayList<>(order));
        assertTrue("收藏与清空脱离了本地单线程", sameThread.get());
    }

    @Test public void activeDownloaderRejectsBeforeEnqueue() {
        downloading.set(true);
        assertBusy();
    }

    private void assertBusy() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> queue.execute("download-update", () -> fail("重复下载进入队列")));
        assertEquals("已有更新在下载中", error.getMessage());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
