package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class VlcFeedRequestsTest {
    private final VlcSession session = new VlcSession();
    private final LinkedBlockingQueue<Runnable> replies = new LinkedBlockingQueue<>();
    private final ArrayList<String> accepted = new ArrayList<>();
    private VlcFeedRequests requests;

    private void create(VlcFeedRequests.Resolver resolver) throws Exception {
        VlcPlaylist list = new VlcPlaylist(new JSONObject("{feedList:[{id:'001'},{id:'1'},{id:'abc-002'}]}"));
        requests = new VlcFeedRequests(session, list, replies::add, resolver,
                (pos, prefetch, result) -> accepted.add(pos + "/" + prefetch));
    }

    private Runnable take() throws Exception {
        Runnable reply = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(reply);
        return reply;
    }

    @After public void close() { if (requests != null) requests.close(); }

    @Test public void 复用仍在途的预取并提升为当前页() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        create((id, episode) -> { calls.incrementAndGet(); return null; });
        requests.request(1, true);
        Runnable reply = take();
        requests.retain(1);
        requests.request(1, false);
        assertTrue(session.isResolving(1));
        reply.run();
        assertEquals(1, calls.get());
        assertEquals(Collections.singletonList("1/false"), accepted);
        assertFalse(session.isResolving(1));
    }

    @Test public void 快划回原页时旧回包不能清除新请求或穿过代际() throws Exception {
        create((id, episode) -> null);
        requests.request(0, false);
        Runnable old = take();
        requests.retain(2);
        requests.request(2, false);
        Runnable middle = take();
        requests.retain(0);
        requests.request(0, false);
        Runnable fresh = take();
        old.run();
        middle.run();
        assertTrue(accepted.isEmpty());
        assertTrue(session.isResolving(0));
        session.reset();
        assertTrue(session.beginResolve(0));
        fresh.run();
        assertTrue(accepted.isEmpty());
        assertTrue(session.isResolving(0));
    }

    @Test public void 邻页阻塞时给当前页保留执行机会且快划后只保留最近请求() throws Exception {
        CountDownLatch started = new CountDownLatch(1), unblock = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger();
        create((id, episode) -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                if (id.equals("1")) {
                    started.countDown();
                    unblock.await(3, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { running.decrementAndGet(); }
            return null;
        });
        requests.request(1, true);
        assertTrue(started.await(3, TimeUnit.SECONDS));
        requests.request(0, false);
        take().run();
        assertEquals(Collections.singletonList("0/false"), accepted);
        assertEquals(2, peak.get());
        for (int i = 0; i < 500; i++) requests.request(i % 2 == 0 ? 0 : 2, false);
        requests.retain(2);
        unblock.countDown();
        assertFalse(session.isResolving(0));
        assertFalse(session.isResolving(1));
        assertTrue(session.isResolving(2));
        requests.close();
        assertFalse(session.isResolving(2));
        replies.forEach(Runnable::run);
        assertEquals(Collections.singletonList("0/false"), accepted);
    }
}
