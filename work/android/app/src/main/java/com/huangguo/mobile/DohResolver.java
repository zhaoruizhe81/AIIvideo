package com.huangguo.mobile;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** 同源同主机共享一轮查询。锁只保护内存状态，网络与磁盘都在锁外执行。 */
final class DohResolver {
    private static final long TOTAL_NS = TimeUnit.MILLISECONDS.toNanos(1200);
    private static final long SUCCESS_NS = TimeUnit.MINUTES.toNanos(10);
    private static final long FAILURE_NS = TimeUnit.MINUTES.toNanos(1);
    private static final long DISK_MS = TimeUnit.MINUTES.toMillis(30);
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1);
    static { TIMER.setRemoveOnCancelPolicy(true); }

    // 按持锁入队的顺序读写。切网前的写操作必在 clear 前执行，切网后的读取在其后。
    private static final Executor DISK = Executors.newSingleThreadExecutor(r -> new Thread(r, "aii-doh-cache"));
    private final Supplier<SharedPreferences> store;
    private final OkHttpClient client;
    private long generation;
    private final Map<String, Flight> flights = new HashMap<>();
    private final Map<String, Entry> cache = new LinkedHashMap<String, Entry>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, DohResolver.Entry> eldest) { return size() > 256; }
    };

    DohResolver(OkHttpClient client, Supplier<SharedPreferences> store) {
        this.client = client.newBuilder().followRedirects(false).build();
        this.store = store;
    }

    private static final class Entry {
        final List<InetAddress> addresses;
        final long expires;
        Entry(List<InetAddress> addresses) {
            this.addresses = Collections.unmodifiableList(addresses);
            expires = System.nanoTime() + (addresses.isEmpty() ? FAILURE_NS : SUCCESS_NS);
        }
    }

    private static final class Flight {
        final String key;
        final long generation;
        final long deadline = System.nanoTime() + TOTAL_NS;
        final CountDownLatch ready = new CountDownLatch(1);
        final List<Call> calls = new ArrayList<>();
        ScheduledFuture<?> alarm;
        List<InetAddress> result = Collections.emptyList();

        Flight(String key, long generation) {
            this.key = key;
            this.generation = generation;
        }

        void stop() {
            alarm.cancel(false);
            ready.countDown();
            for (Call call : calls) call.cancel();
        }
    }

    void networkChanged() {
        List<Flight> stale;
        synchronized (this) {
            generation++;
            cache.clear();
            stale = new ArrayList<>(flights.values());
            flights.clear();
            DISK.execute(this::clearDisk);
        }
        for (Flight flight : stale) flight.stop();
        client.connectionPool().evictAll();
    }

    List<InetAddress> lookup(String fingerprint, String host, JSONArray servers, boolean wait)
            throws UnknownHostException {
        CatalogBudget budget = CatalogBudget.current();
        if (Thread.currentThread().isInterrupted() || (budget != null && budget.remainingMs() == 0)) {
            throw new UnknownHostException("解析预算已耗尽");
        }
        String key = fingerprint + "|" + host;
        Flight flight;
        synchronized (this) {
            Entry entry = cache.get(key);
            if (entry != null && entry.expires > System.nanoTime()) return entry.addresses;
            flight = flights.get(key);
            if (flight == null) {
                Flight started = new Flight(key, generation);
                flights.put(key, started);
                started.alarm = TIMER.schedule(() -> finish(started, null, Collections.emptyList()),
                        TOTAL_NS, TimeUnit.NANOSECONDS);
                DISK.execute(() -> start(started, host, servers));
                flight = started;
            }
        }
        if (!wait) return Collections.emptyList();
        // 每个调用者按自己的截止时间离开，不让短预算提前结束其他人的查询。
        long until = budget == null ? flight.deadline : Math.min(flight.deadline, budget.deadline);
        try {
            if (flight.ready.await(until - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                synchronized (this) {
                    return flight.generation == generation ? flight.result : Collections.emptyList();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new UnknownHostException("解析被中断");
        }
        if (budget != null && budget.remainingMs() == 0) throw new UnknownHostException("解析预算已耗尽");
        return Collections.emptyList();
    }

    private void start(Flight flight, String host, JSONArray servers) {
        List<InetAddress> disk = recall(flight.key);
        synchronized (this) {
            if (flights.get(flight.key) != flight) return;
            if (!disk.isEmpty()) {
                Entry entry = new Entry(disk);
                cache.put(flight.key, entry);
                flight.result = entry.addresses;
                flight.ready.countDown();
            }
        }
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < servers.length() && System.nanoTime() < flight.deadline; i++) {
            JSONObject server = servers.optJSONObject(i);
            if (server == null) continue;
            try {
                HttpUrl url = HttpUrl.parse(server.optString("url", ""));
                List<InetAddress> ips = AiiHttpDns.addresses(server.optJSONArray("ips"));
                if (url == null || !url.isHttps() || ips.isEmpty()) continue;
                HttpUrl endpoint = url.newBuilder().addQueryParameter("name", host).addQueryParameter("type", "A").build();
                Request request = new Request.Builder().url(endpoint).header("accept", "application/dns-json").build();
                // HTTPS 经代理时，OkHttp 查询的可能是代理主机，不能把它指向解析器。
                calls.add(client.newBuilder().dns(name -> url.host().equalsIgnoreCase(name)
                        ? ips : okhttp3.Dns.SYSTEM.lookup(name)).build().newCall(request));
            } catch (IllegalArgumentException invalid) {
                AiiHttp.log("DoH 配置无效：" + invalid.getClass().getSimpleName());
            }
        }
        if (calls.isEmpty()) {
            finish(flight, null, Collections.emptyList());
            return;
        }
        synchronized (this) {
            if (flights.get(flight.key) != flight) return;
            flight.calls.addAll(calls);
        }
        for (Call call : calls) {
            long remaining = flight.deadline - System.nanoTime();
            if (call.isCanceled() || remaining <= 0) break;
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS);
            call.enqueue(new Answer(flight));
        }
    }

    private final class Answer implements Callback {
        private final Flight flight;
        Answer(Flight flight) { this.flight = flight; }

        @Override public void onFailure(Call call, IOException e) {
            if (!call.isCanceled()) AiiHttp.log("DoH 失败：" + e.getClass().getSimpleName());
            finish(flight, call, Collections.emptyList());
        }

        @Override public void onResponse(Call call, Response response) {
            List<InetAddress> addresses = Collections.emptyList();
            try (ResponseBody body = response.body()) {
                if (response.isSuccessful() && body != null) {
                    addresses = AiiHttpDns.addresses(new JSONArray(AiiHttpDns.parseAnswers(body.string())));
                }
            } catch (IOException e) {
                if (!call.isCanceled()) AiiHttp.log("DoH 读取失败：" + e.getClass().getSimpleName());
            }
            finish(flight, call, addresses);
        }
    }

    private void finish(Flight flight, Call completed, List<InetAddress> addresses) {
        synchronized (this) {
            // 同一个键在换网后可能已有新查询，旧回调不得删除它或写入缓存。
            if (flights.get(flight.key) != flight) return;
            if (completed != null) {
                flight.calls.remove(completed);
                if (addresses.isEmpty() && !flight.calls.isEmpty()) return;
            }
            flights.remove(flight.key);
            if (System.nanoTime() >= flight.deadline) addresses = Collections.emptyList();
            if (!addresses.isEmpty() || flight.result.isEmpty()) {
                Entry entry = new Entry(addresses);
                cache.put(flight.key, entry);
                flight.result = entry.addresses;
                if (!addresses.isEmpty()) DISK.execute(() -> remember(flight.key, entry.addresses));
            }
        }
        flight.stop();
    }

    private void clearDisk() {
        try {
            SharedPreferences prefs = store.get();
            if (prefs != null) prefs.edit().clear().apply();
        } catch (RuntimeException e) {
            AiiHttp.log("DoH 清缓存失败：" + e.getClass().getSimpleName());
        }
    }

    private void remember(String key, List<InetAddress> addresses) {
        try {
            SharedPreferences prefs = store.get();
            if (prefs == null) return;
            StringBuilder raw = new StringBuilder().append(System.currentTimeMillis());
            for (InetAddress address : addresses) raw.append(';').append(address.getHostAddress());
            prefs.edit().putString(key, raw.toString()).apply();
        } catch (RuntimeException e) {
            AiiHttp.log("DoH 写缓存失败：" + e.getClass().getSimpleName());
        }
    }

    private List<InetAddress> recall(String key) {
        try {
            SharedPreferences prefs = store.get();
            String raw = prefs == null ? null : prefs.getString(key, null);
            if (raw != null) {
                String[] parts = raw.split(";");
                long age = System.currentTimeMillis() - Long.parseLong(parts[0]);
                if (age >= 0 && age < DISK_MS) {
                    JSONArray ips = new JSONArray();
                    for (int i = 1; i < parts.length; i++) ips.put(parts[i]);
                    return AiiHttpDns.addresses(ips);
                }
            }
        } catch (RuntimeException e) {
            AiiHttp.log("DoH 读缓存失败：" + e.getClass().getSimpleName());
        }
        return Collections.emptyList();
    }
}
