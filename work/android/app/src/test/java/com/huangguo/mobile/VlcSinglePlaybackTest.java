package com.huangguo.mobile;

import android.app.Activity;
import android.os.Looper;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** 仅使用虚拟主线程和内存中的播放参数，不装载原生库。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class VlcSinglePlaybackTest {
    @Test public void onlyForegroundWaitingCountsTowardStartupTimeout() {
        ShadowLooper main = shadowOf(Looper.getMainLooper());
        VlcSinglePlayback.StartTimer timer = new VlcSinglePlayback.StartTimer();
        ArrayList<String> events = new ArrayList<>();
        timer.arm(() -> events.add("timeout"));
        main.idleFor(30, TimeUnit.SECONDS);
        timer.resume();
        main.idleFor(10, TimeUnit.SECONDS);
        timer.pause();
        timer.pause();
        main.idleFor(20, TimeUnit.SECONDS);
        timer.resume();
        main.idleFor(4999, TimeUnit.MILLISECONDS);
        timer.resume();
        assertTrue(events.isEmpty());
        main.idleFor(1, TimeUnit.MILLISECONDS);
        assertEquals(Collections.singletonList("timeout"), events);
        timer.pause();
        timer.resume();
        main.idleFor(16, TimeUnit.SECONDS);
        assertEquals(1, events.size());
    }

    @Test public void replacementAndOutputCancelThePreviousDeadline() {
        ShadowLooper main = shadowOf(Looper.getMainLooper());
        VlcSinglePlayback.StartTimer timer = new VlcSinglePlayback.StartTimer();
        timer.arm(() -> fail("旧线路不能触发换线"));
        timer.resume();
        main.idleFor(14, TimeUnit.SECONDS);
        timer.arm(() -> fail("输出就绪后不能触发换线"));
        timer.resume();
        main.idleFor(14, TimeUnit.SECONDS);
        timer.cancel();
        timer.resume();
        main.idleFor(20, TimeUnit.SECONDS);
        assertFalse(timer.pending());
    }

    @Test public void finalRecordIsConsumedOnlyOnceEvenAfterDelayedDestruction() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        JSONObject payload = new JSONObject().put("id", "fake").put("episode", 4).put("start", 12500);
        VlcSession session = new VlcSession();
        session.rememberUrl(0, "http://127.0.0.1/test");
        VlcSinglePlayback.Host host = new VlcSinglePlayback.Host() {
            @Override public float rate() { return 1f; }
            @Override public boolean finishing() { return false; }
            @Override public String errorText() { return ""; }
            @Override public void bars(boolean visible) { assertTrue(visible); }
            @Override public void hideLater() { fail(); }
            @Override public void error(String stage, String code, String message) { fail(message); }
        };
        VlcSinglePlayback single = new VlcSinglePlayback(activity, new VlcPlaylist(payload), payload,
                session, new VlcControlsView(activity, null), host, 0);
        single.resume();
        single.persist();
        single.pause();
        JSONObject first = VlcProgress.takeLastSession(activity);
        assertEquals(12500, first.getLong("position"));
        assertFalse(first.getBoolean("finished"));
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS);
        single.persist();
        assertNull(VlcProgress.takeLastSession(activity));
        single.resume();
        single.finishEpisode();
        JSONObject last = VlcProgress.takeLastSession(activity);
        assertTrue(last.getBoolean("finished"));
        assertEquals(4, last.getInt("episode"));
        assertEquals("http://127.0.0.1/test", last.getString("url"));
        single.finishEpisode();
        single.pause();
        single.persist();
        single.close();
        single.close();
        single.resume();
        single.persist();
        assertNull(VlcProgress.takeLastSession(activity));
    }
}
