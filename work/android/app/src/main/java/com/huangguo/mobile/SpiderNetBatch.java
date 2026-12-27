package com.huangguo.mobile;

import com.huangguo.mobile.SpiderRuntime.Session;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 同步桥的一次批量请求。限制并发，按输入顺序收集结果。 */
final class SpiderNetBatch {
    private SpiderNetBatch() {}

    /**
     * 一次 netAll 最多带多少个子请求。一页 24 条，30 留余量。
     * 上限存在的理由和白名单一样：源能要多少资源该有个明确的数。
     */
    private static final int NETALL_MAX_REQUESTS = 30;

    /** 默认并发。8 是实测出来的：24 条详情 3 轮走完，站点没有触发限流。 */
    static final int NETALL_MAX_CONCURRENCY = 8;

    /** 复用线程池。只在 :spider 进程里，最多 8 条线程，不值得每次调用重建。 */
    private static final ExecutorService NETALL_POOL =
            Executors.newFixedThreadPool(NETALL_MAX_CONCURRENCY);

    static JSONArray fetch(Session s, JSONArray requests, int concurrency) throws Exception {
        final int count = Math.min(requests.length(), NETALL_MAX_REQUESTS);
        final Semaphore gate = new Semaphore(Math.min(concurrency, NETALL_MAX_CONCURRENCY));

        final List<Future<JSONObject>> futures = new ArrayList<>(count);
        // 整批里第一个撞盾的信号：netAll 结束时统一上抛，走与 net 相同的
        // 「主进程过盾 → 回填 → 重跑」链路（见 call() 里 shieldUrl 的重建）。
        final AtomicReference<ShieldSignal> shieldHit = new AtomicReference<>();
        for (int i = 0; i < count; i++) {
            final JSONObject one = requests.optJSONObject(i);
            futures.add(NETALL_POOL.submit(() -> fetchOne(s, one, gate, shieldHit)));
        }

        final JSONArray results = new JSONArray();
        for (Future<JSONObject> future : futures) {
            try {
                // 单项超时给得比 net 自己宽 5 秒：先让 net 自己报超时，它那句更具体。
                results.put(future.get(s.waitMs((SpiderNet.NET_TIMEOUT_S + 5L) * 1000), TimeUnit.MILLISECONDS));
            } catch (Throwable e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (s.catalog != null && (s.catalog.remainingMs() == 0 || e instanceof InterruptedException
                        || e instanceof java.util.concurrent.TimeoutException)) {
                    for (Future<?> pending : futures) pending.cancel(true);
                    throw s.catalog.expired();
                }
                // 等不到（或等待被打断）就把任务取消掉：池子一共 8 条线程，
                // 只放弃等待不 cancel 的话，僵尸任务会把池占满，拖死后续整批请求。
                // 已完成的 future cancel 是无害空操作。
                future.cancel(true);
                try {
                    results.put(new JSONObject().put("ok", false).put("error", "netAll 单项超时"));
                } catch (Throwable ignored) {
                    results.put(JSONObject.NULL);
                }
            }
        }
        // 有任何一项撞了盾就整批作废：半批结果没人接得住（spider 拿到 ok:false
        // 也补不回被挡的正文），抛回去让 call() 重建 ShieldSignal 交主进程，
        // 回填后整次调用重跑 —— 与 net 单发撞盾时的语义一致。
        final ShieldSignal shield = shieldHit.get();
        if (shield != null) throw shield;
        return results;
    }

    private static JSONObject fetchOne(Session s, JSONObject one, Semaphore gate,
                                       AtomicReference<ShieldSignal> shieldHit) {
        try {
            if (s.catalog == null) gate.acquire();
            else if (!gate.tryAcquire(s.catalog.remainingMs(), TimeUnit.MILLISECONDS)) {
                return new JSONObject();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 未拿到许可，不能执行请求，也不能在 finally 里多还一次。
            return failure("netAll 单项已取消");
        }
        try {
            // 在工作线程绑定会话预算，沿用单发路径的权限校验和回填。
            return SpiderRuntime.net(s, one == null ? new JSONObject() : one);
        } catch (Throwable e) {
            if (e instanceof ShieldSignal) shieldHit.compareAndSet(null, (ShieldSignal) e);
            return failure(e.getMessage() == null ? String.valueOf(e) : e.getMessage());
        } finally {
            gate.release();
        }
    }

    private static JSONObject failure(String why) {
        try {
            return new JSONObject().put("ok", false).put("error", why);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }
}
