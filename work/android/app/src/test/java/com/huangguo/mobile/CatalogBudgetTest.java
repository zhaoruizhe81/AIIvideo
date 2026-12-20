package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Request;

import static org.junit.Assert.*;

public class CatalogBudgetTest {
    @Test public void catalogAndPlaybackAreBoundedSeparately() throws Exception {
        JSONObject args = new JSONObject().put("op", "call");
        for (String cap : new String[]{"home", "category", "detail", "search", "tags", "tagList",
                "recommend", "newest", "__meta", "reconcile"}) {
            assertTrue(CatalogBudget.applies("spider", args.put("cap", cap)));
        }
        assertTrue(CatalogBudget.applies("spider", args.put("cap", "play")));
        assertFalse(CatalogBudget.isCatalogCap("play"));
        assertFalse(CatalogBudget.applies("http", args));
        assertTrue(CatalogBudget.applies("http", args.put("priority", "playback")));
        assertFalse(CatalogBudget.applies("spider", args.put("op", "install")));
        assertFalse(CatalogBudget.applies("cover", args));
        assertFalse(CatalogBudget.applies("detail", args.put("id", "__http:play")));
        assertTrue(CatalogBudget.applies("detail", args.put("id", "/api/items")));
    }

    @Test public void playbackSharesDeadlineAcrossDispatchBinderRetriesAndHttp() throws Exception {
        JSONObject args = new JSONObject().put("op", "call").put("cap", "play")
                .put("priority", "interactive").put("timeoutMs", 90000);
        CatalogBudget play = CatalogBudget.forBridge("spider", args);
        assertTrue(play.isPlayback());
        assertFalse(play.interactive);
        assertTrue(play.remainingMs() > 14000 && play.remainingMs() <= 15000);
        long deadline = play.deadline;
        assertEquals(deadline, play.executionDeadline());
        CatalogBudget remote = CatalogBudget.fromSpider(args.put("catalogDeadlineNs", deadline));
        assertTrue(remote.isPlayback());
        assertEquals(deadline, remote.executionDeadline());
        remote.attempt(() -> {
            CatalogBudget attempt = CatalogBudget.current();
            assertTrue(attempt.isPlayback());
            assertEquals(deadline, attempt.deadline);
            return null;
        });
        assertEquals(deadline, remote.withDeadline(deadline + 1000000L).deadline);
        assertNull(CatalogBudget.current());
        args.put("priority", "playback").put("timeoutMs", 2200);
        for (String action : new String[]{"detail", "http"}) {
            CatalogBudget remaining = CatalogBudget.forBridge(action, args);
            assertTrue(remaining.isPlayback());
            assertTrue(remaining.remainingMs() <= 2200);
        }
        assertFalse(CatalogBudget.forBridge("spider", args.put("cap", "__meta")).isPlayback());
    }

    @Test public void queuedRequestExpiresOnceBeforeWorkerIsFree() throws Exception {
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        AtomicInteger work = new AtomicInteger(), replies = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);
        CatalogBudget.start(80).enqueue(queued::set, work::incrementAndGet, (value, error) -> {
            failure.set(error);
            replies.incrementAndGet();
            done.countDown();
        });
        assertTrue(done.await(2, TimeUnit.SECONDS));
        queued.get().run();
        assertTrue(failure.get() instanceof SocketTimeoutException);
        assertEquals(0, work.get());
        assertEquals(1, replies.get());
    }

    @Test public void stalledBodyAndRetryReleaseBothSocketsWithinOriginalBudget() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))) {
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/private?token=secret";
            FutureTask<Long> peer = new FutureTask<>(() -> {
                long first = 0;
                for (int i = 0; i < 2; i++) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(9300);
                        java.io.BufferedReader reader = new java.io.BufferedReader(
                                new java.io.InputStreamReader(socket.getInputStream()));
                        while (!reader.readLine().isEmpty()) { /* 读到请求头末尾 */ }
                        long start = System.nanoTime();
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 999\r\n\r\na".getBytes());
                        assertEquals(-1, reader.read());
                        if (i == 0) first = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    }
                }
                return first;
            });
            new Thread(peer).start();
            CatalogBudget budget = CatalogBudget.start(90000);
            long start = System.nanoTime();
            assertThrows(SocketTimeoutException.class, () -> budget.run(() -> AiiHttp.getRaw(url, 15)));
            long total = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            long first = peer.get(1, TimeUnit.SECONDS);
            System.out.println("首轮断开=" + first + "ms，含重试总计=" + total + "ms");
            assertTrue(first > 4200 && first < 5600);
            assertTrue(total > 7400 && total < 8600);
            assertNull(CatalogBudget.current());
        }
    }

    @Test public void diagnosticsSeparateHttpFromTransportWithoutUrlOrExceptionText() {
        AiiHttp.NetworkTrace trace = new AiiHttp.NetworkTrace(new Request.Builder()
                .url("https://user:secret@example.org/private?token=secret").build());
        trace.stage = "response_headers";
        IOException reset = new IOException("connection reset /private?token=secret");
        String log = trace.summary(reset);
        assertTrue(log.contains("stage=response_headers status=0 result=stream_break"));
        assertFalse(log.contains("private"));
        assertFalse(log.contains("secret"));
        assertEquals("net 失败：[地址]", CatalogBudget.safeMessage("net 失败：https://example.org/private?token=secret"));
        trace.status = 503;
        assertTrue(trace.summary(new IOException()).contains("status=503 result=server_http"));
    }
}
