package com.huangguo.mobile;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.Test;

public class UpdateManagerCachedTest {
    static String validManifest(long code, String version) {
        return "{\"versionCode\":" + code + ",\"versionName\":\"" + version + "\",\"tag\":\"v" + version
                + "\",\"apk\":\"AIIvideo-v" + version + "-release.apk\","
                + "\"sha256\":\"abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789\","
                + "\"size\":10485760,\"notes\":\"修复更新\"}";
    }

    private static JSONObject replay(String raw) throws Exception {
        return UpdateManager.replayCached(UpdateManager.parseCandidate(raw), 10024, "1.0.24");
    }

    @Test public void 缓存仅回放有效且高于本机的版本() throws Exception {
        JSONObject available = replay(validManifest(10025, "1.0.25"));
        assertEquals("available", available.getString("status"));
        assertEquals("1.0.25", available.getString("version"));
        assertEquals("1.0.24", available.getString("currentVersion"));
        for (String raw : new String[]{null, "not json", "{ broken", "{}", validManifest(10024, "1.0.24"),
                validManifest(10023, "1.0.23"), validManifest(10025, "1.0.25").replace("AIIvideo", "other")}) {
            assertEquals("none", replay(raw).getString("status"));
        }
    }

    @Test public void 手动失败保留缓存和原计划而自动失败半小时后重试() throws Exception {
        AtomicLong last = new AtomicLong(1234);
        long now = 86400000L;
        JSONObject cached = replay(validManifest(10025, "1.0.25"));
        JSONObject manual = UpdateManager.failedCheck(true, now, cached, last::set);
        assertEquals("unpublished", manual.getString("status"));
        assertSame(cached, manual.getJSONObject("available_manifest"));
        assertEquals(1234, last.get());
        assertSame(cached, UpdateManager.failedCheck(false, now, cached, last::set));
        assertEquals(now + 1800000, last.get() + 43200000);
        assertEquals("unpublished", UpdateManager.failedCheck(false, now, replay(null), last::set).getString("status"));
    }

    @Test public void 下载期间可回放且重复下载立即报忙异常后释放() throws Exception {
        for (String method : new String[]{"cached", "isDownloading", "downloadStatus"}) {
            assertFalse(Modifier.isSynchronized(UpdateManager.class.getDeclaredMethod(method).getModifiers()));
        }
        assertFalse(Modifier.isSynchronized(UpdateManager.class.getDeclaredMethod("download",
                UpdateManager.Progress.class).getModifiers()));
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        UpdateManager.Candidate target = UpdateManager.parseCandidate(validManifest(10025, "1.0.25"));
        UpdateManager.Candidate newer = UpdateManager.parseCandidate(validManifest(10026, "1.0.26"));
        AtomicLong received = new AtomicLong();
        FutureTask<File> active = new FutureTask<>(() -> UpdateManager.exclusiveDownload(target, received::set, progress -> {
            progress.onPercent(42);
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            throw new IOException("下载中断");
        }));
        new Thread(active).start();
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            JSONObject snapshot = UpdateManager.downloadStatus(newer, 10024, "1.0.24");
            assertTrue(snapshot.getBoolean("downloading"));
            assertEquals(42, snapshot.getInt("progress"));
            assertEquals(42, received.get());
            assertEquals("1.0.25", snapshot.getString("version"));
            assertEquals("available", replay(validManifest(10025, "1.0.25")).getString("status"));
            IllegalStateException busy = assertThrows(IllegalStateException.class,
                    () -> UpdateManager.exclusiveDownload(newer, received::set, progress -> null));
            assertEquals("已有更新在下载中", busy.getMessage());
        } finally {
            release.countDown();
        }
        assertTrue(assertThrows(java.util.concurrent.ExecutionException.class,
                () -> active.get(2, TimeUnit.SECONDS)).getCause() instanceof IOException);
        JSONObject stopped = UpdateManager.downloadStatus(newer, 10024, "1.0.24");
        assertFalse(stopped.getBoolean("downloading"));
        assertFalse(stopped.has("progress"));
        assertEquals("1.0.26", stopped.getString("version"));
        File next = new File("next.apk");
        assertSame(next, UpdateManager.exclusiveDownload(newer, received::set, progress -> {
            assertEquals(0, UpdateManager.downloadStatus(null, 10024, "1.0.24").getInt("progress"));
            return next;
        }));
        assertFalse(UpdateManager.downloadStatus(null, 10024, "1.0.24").getBoolean("downloading"));
    }

    @Test public void 旧页面进度通知失败不影响新页面查询和换源归零() throws Exception {
        UpdateManager.Candidate target = UpdateManager.parseCandidate(validManifest(10025, "1.0.25"));
        UpdateManager.exclusiveDownload(target, pct -> {
            throw new IllegalStateException("页面已销毁");
        }, progress -> {
            for (int pct : new int[]{42, 0, 17}) {
                progress.onPercent(pct);
                assertEquals(pct, UpdateManager.downloadStatus(null, 10024, "1.0.24").getInt("progress"));
            }
            return null;
        });
    }
}
