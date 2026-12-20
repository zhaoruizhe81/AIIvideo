package com.huangguo.mobile;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.*;

/** 系统 DNS 和 DoH 均由进程内假源回答，拦截器不发出网络请求。 */
public class AiiHttpDnsPolicyTest {
    private static final String HOST = "age.test";
    private static final String SYSTEM = "192.0.2.10";
    private static final String FIRST = "192.0.2.11";
    private static final String SECOND = "192.0.2.12";

    private static SiteProfile profile(Boolean enabled, int servers, String... pins) throws Exception {
        JSONObject defaults = new JSONObject(new String(Files.readAllBytes(
                Paths.get("src/main/assets/site-default.json")), StandardCharsets.UTF_8));
        JSONArray fake = new JSONArray();
        for (int i = 0; i < servers; i++) {
            fake.put(new JSONObject().put("url", "https://resolver" + i + ".test/query")
                    .put("ips", new JSONArray().put("192.0.2.1")));
        }
        defaults.getJSONObject("doh").put("servers", fake);
        JSONObject config = new JSONObject().put("origin", "https://" + HOST);
        if (enabled != null) config.put("doh", new JSONObject().put("enabled", enabled));
        if (pins.length > 0) config.put("hosts", new JSONObject().put(HOST, new JSONArray(Arrays.asList(pins))));
        return new SiteProfile(defaults, config);
    }

    interface Reply { String answer(String server, int attempt) throws IOException; }

    private static final class Fake {
        final AtomicInteger queries = new AtomicInteger();
        final AtomicInteger system = new AtomicInteger();
        final CountDownLatch idle = new CountDownLatch(1);
        final DohResolver resolver;

        Fake(Reply reply) { this(reply, null); }

        Fake(Reply reply, SharedPreferences prefs) {
            OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
                String server = chain.request().url().host();
                String ip = reply.answer(server, queries.incrementAndGet());
                String body = "{\"Answer\":[{\"type\":1,\"data\":\"" + ip + "\"}]}";
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(ResponseBody.create(body, null)).build();
            }).build();
            client.dispatcher().setIdleCallback(idle::countDown);
            resolver = new DohResolver(client, () -> prefs);
        }

        Dns dns(SiteProfile profile) {
            return new AiiHttpDns.SmartDns(profile, name -> {
                system.incrementAndGet();
                return Collections.singletonList(InetAddress.getByName(SYSTEM));
            }, resolver);
        }
    }

    private static String lookup(Dns dns) throws UnknownHostException {
        return dns.lookup(HOST).get(0).getHostAddress();
    }

    private static FutureTask<String> async(Dns dns) {
        FutureTask<String> result = new FutureTask<>(() -> lookup(dns));
        new Thread(result, "fake-dns-caller").start();
        return result;
    }

    private static void await(CountDownLatch gate) throws IOException {
        try {
            if (!gate.await(3, TimeUnit.SECONDS)) throw new IOException("假源等待超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @Test public void proxyLiteralsAndLoopbackNeverTriggerDoh() throws Exception {
        Fake fake = new Fake((server, n) -> FIRST);
        Dns dns = fake.dns(profile(true, 2));
        for (String host : Arrays.asList("localhost", "localhost.", "127.0.0.1", "::1", "192.0.2.2", "2001:db8::1")) {
            assertEquals(SYSTEM, dns.lookup(host).get(0).getHostAddress());
        }
        assertEquals(0, fake.queries.get());
        assertEquals(6, fake.system.get());
    }

    @Test public void onlyExplicitOptInQueriesDoh() throws Exception {
        Fake fake = new Fake((server, n) -> FIRST);
        assertEquals(SYSTEM, lookup(fake.dns(null)));
        assertEquals(SYSTEM, lookup(fake.dns(profile(null, 1))));
        assertEquals(SYSTEM, lookup(fake.dns(profile(false, 1))));
        assertEquals(SYSTEM, lookup(fake.dns(profile(true, 0))));
        assertEquals(0, fake.queries.get());
        assertEquals(FIRST, lookup(fake.dns(profile(true, 1))));
        assertEquals(1, fake.queries.get());
    }

    @Test public void firstValidAnswerWinsWithoutWaitingForSlowPeer() throws Exception {
        CountDownLatch slow = new CountDownLatch(1), release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> {
            if (server.equals("resolver0.test")) {
                slow.countDown();
                await(release);
                return SECOND;
            }
            await(slow);
            return server.equals("resolver1.test") ? "0.0.0.0" : FIRST;
        });
        Dns dns = fake.dns(profile(true, 3));
        try {
            FutureTask<String> result = async(dns);
            await(slow);
            assertEquals(FIRST, result.get(750, TimeUnit.MILLISECONDS));
        } finally { release.countDown(); }
        await(fake.idle);
        assertEquals(FIRST, lookup(dns));
        assertEquals(0, fake.system.get());
    }

    @Test public void oneDeadlineForAllServersEvenWithLongCatalogBudget() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> { await(release); return FIRST; });
        Dns dns = fake.dns(profile(true, 2));
        long start = System.nanoTime();
        try {
            assertEquals(SYSTEM, CatalogBudget.start(5000).run(() -> lookup(dns)));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("耗时 " + elapsed, elapsed >= 1000 && elapsed < 1800);
            assertEquals(2, fake.queries.get());
        } finally { release.countDown(); }
        await(fake.idle);
        assertEquals(SYSTEM, lookup(dns));
        assertEquals(2, fake.queries.get());
    }

    @Test public void shortWaiterLeavesSharedQueryAlive() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> { started.countDown(); await(release); return FIRST; });
        Dns dns = fake.dns(profile(true, 1));
        FutureTask<String> owner = async(dns);
        try {
            await(started);
            assertThrows(UnknownHostException.class, () -> CatalogBudget.start(80).run(() -> lookup(dns)));
            assertFalse(owner.isDone());
        } finally { release.countDown(); }
        assertEquals(FIRST, owner.get(1, TimeUnit.SECONDS));
        assertEquals(1, fake.queries.get());
        assertEquals(0, fake.system.get());
    }

    @Test public void pinIsImmediateAndWarmCandidatesFollowIt() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> { await(release); return SECOND; });
        Dns dns = fake.dns(profile(true, 1, "localhost", "0.0.0.0", FIRST, FIRST));
        try {
            assertEquals(FIRST, async(dns).get(500, TimeUnit.MILLISECONDS));
        } finally { release.countDown(); }
        await(fake.idle);
        List<InetAddress> addresses = dns.lookup(HOST);
        assertEquals(Arrays.asList(InetAddress.getByName(FIRST), InetAddress.getByName(SECOND)), addresses);
        assertEquals(1, fake.queries.get());
        assertEquals(0, fake.system.get());
    }

    @Test public void failuresBackOffPerProfileAndResetOnNetworkChange() throws Exception {
        Fake fake = new Fake((server, n) -> n == 1 ? "127.0.0.1" : FIRST);
        Dns dns = fake.dns(profile(true, 1));
        assertEquals(SYSTEM, lookup(dns));
        assertEquals(SYSTEM, lookup(dns));
        assertEquals(1, fake.queries.get());
        assertEquals(FIRST, lookup(fake.dns(profile(true, 2))));
        assertEquals(SYSTEM, lookup(dns));
        fake.resolver.networkChanged();
        assertEquals(FIRST, lookup(dns));
    }

    @Test public void networkChangeWakesWaiterAndIsolatesLateAnswer() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> {
            if (n != 1) return SECOND;
            started.countDown();
            await(release);
            return FIRST;
        });
        Dns dns = fake.dns(profile(true, 1));
        FutureTask<String> old = async(dns);
        try {
            await(started);
            fake.resolver.networkChanged();
            assertEquals(SYSTEM, old.get(500, TimeUnit.MILLISECONDS));
            assertEquals(SECOND, lookup(dns));
        } finally { release.countDown(); }
        await(fake.idle);
        assertEquals(SECOND, lookup(dns));
        assertEquals(2, fake.queries.get());
        fake.resolver.networkChanged();
        assertEquals(SECOND, lookup(dns));
        assertEquals(3, fake.queries.get());
    }

    @Test public void diskHitRefreshCannotRestoreOldNetworkAfterClear() throws Exception {
        ConcurrentHashMap<String, String> disk = new ConcurrentHashMap<>();
        CountDownLatch saved = new CountDownLatch(1);
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{SharedPreferences.class, SharedPreferences.Editor.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getString": return disk.get(args[0]);
                        case "edit": return proxy;
                        case "clear": disk.clear(); return proxy;
                        case "putString":
                            disk.put((String) args[0], (String) args[1]);
                            saved.countDown();
                            return proxy;
                        case "apply": return null;
                        default: throw new AssertionError(method.getName());
                    }
                });
        SiteProfile profile = profile(true, 1);
        String key = profile.fingerprint + "|" + HOST;
        disk.put(key, System.currentTimeMillis() + ";127.0.0.1;" + FIRST);
        CountDownLatch refreshing = new CountDownLatch(1), release = new CountDownLatch(1);
        Fake fake = new Fake((server, n) -> {
            if (n > 1) return SECOND;
            refreshing.countDown();
            await(release);
            return FIRST;
        }, prefs);
        Dns dns = fake.dns(profile);
        try {
            assertEquals(FIRST, lookup(dns));
            await(refreshing);
            fake.resolver.networkChanged();
            assertEquals(SECOND, lookup(dns));
            await(saved);
        } finally { release.countDown(); }
        await(fake.idle);
        // 以独立实例模拟冷启动，等待上一实例的磁盘队列排空，再核对读到的地址。
        Fake cold = new Fake((server, n) -> "0.0.0.0", prefs);
        assertEquals(SECOND, lookup(cold.dns(profile)));
        await(cold.idle);
        assertEquals(SECOND, lookup(cold.dns(profile)));
        assertTrue(disk.get(key).endsWith(";" + SECOND));
    }

    @Test public void addressesMustBeValidPublicLiterals() {
        for (String bad : Arrays.asList("0.0.0.0", "localhost", "other.test", "999.1.2.3", "127.1", "010.0.0.1",
                "127.0.0.1", "10.0.0.2", "169.254.1.1", "192.168.1.1", "224.0.0.1", "::1", "fc00::1")) {
            assertFalse(bad, AiiHttpDns.usable(bad));
        }
        assertTrue(AiiHttpDns.parseAnswers("{\"Status\":3,\"Answer\":[{\"type\":1,\"data\":\"192.0.2.1\"}]}").isEmpty());
    }
}
