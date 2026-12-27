package com.huangguo.mobile;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class VlcFeedPlaybackTest {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final VlcSession session = new VlcSession();
    private final ArrayList<String> played = new ArrayList<>();
    private final ArrayList<Integer> requests = new ArrayList<>();

    /** 只替换页面取址和原生播放两处外部调用。使用真实的回包、暂停、翻页和重试逻辑。 */
    private VlcFeedPlayback feed() throws Exception {
        return feed(new JSONObject("{\"feedList\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"index\":1}"));
    }

    private VlcFeedPlayback feed(JSONObject data) {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        return new VlcFeedPlayback(activity, new VlcPlaylist(data), data, session,
                new VlcPageBridge(ui), null, new VlcControlsView(activity, null), null) {
            @Override void playPage(int pos, String url) { played.add(pos + ":" + url); }
            @Override void requestEpisode(int pos, boolean prefetch) {
                requests.add(pos);
            }
        };
    }

    @Test public void 剧内离线回包只起播当前集且不预取在线邻集() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{\"id\":\"001\",\"eps\":[1,7,9],\"index\":1}"));
        String url = "offline:f09dd921-d288-4db0-8c02-e577f6eeaa10";
        feed.resume();
        feed.onResolved(1, false, VlcPageBridge.parseEpisodeResolution(url));
        assertEquals(Collections.singletonList("1:" + url), played);
        assertTrue(requests.isEmpty());
        assertFalse(session.hasFailed(1));
        feed.close();
    }

    private static VlcPageBridge.EpisodeResolution resolved(String name) {
        return new VlcPageBridge.EpisodeResolution("https://video.test/" + name, null, System.currentTimeMillis());
    }

    @Test public void 后台回包只在恢复时起播当前页一次() throws Exception {
        VlcFeedPlayback feed = feed();
        feed.resume();
        feed.pause();
        feed.onResolved(1, true, resolved("b"));
        feed.onResolved(0, false, resolved("a"));
        feed.pause();
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS);
        assertTrue(played.isEmpty());
        assertEquals("https://video.test/b", session.urlOf(1));
        feed.resume();
        feed.resume();
        assertEquals(Collections.singletonList("1:https://video.test/b"), played);
        feed.close();
    }

    @Test public void 后台回包在关闭后作废() throws Exception {
        VlcFeedPlayback feed = feed();
        feed.resume();
        feed.pause();
        feed.onResolved(1, false, resolved("b"));
        feed.close();
        feed.resume();
        assertTrue(played.isEmpty());
    }

    @Test public void 重播取址期间退后台直到正片起播才清除本集完播标记() throws Exception {
        VlcFeedPlayback feed = feed();
        feed.resume();
        session.finished(0);
        session.finished(1);
        feed.pause();
        feed.onResolved(1, false, resolved("replay"));
        feed.onResolved(0, true, resolved("neighbor"));
        assertTrue(played.isEmpty());
        assertTrue(session.isFinished(1));
        feed.resume();
        assertEquals(Collections.singletonList("1:https://video.test/replay"), played);
        assertTrue(session.isFinished(0));
        assertFalse(session.isFinished(1));
        assertEquals(0, session.resume(1, 45_000));
        feed.close();
    }

    @Test public void 退后台取消出声且手动暂停优先于自动恢复() {
        VlcFeedGate gate = new VlcFeedGate(ui);
        gate.resume();
        gate.awaitFrame(3000, () -> fail("后台超时出声"));
        gate.pause(() -> played.add("自动恢复"));
        gate.pause(null);
        gate.firstFrame();
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS);
        assertTrue(played.isEmpty());
        gate.resume();
        gate.awaitFrame(600, () -> fail("手动暂停后出声"));
        gate.pauseManually();
        gate.pause(() -> fail("手动暂停不应自动恢复"));
        gate.resume();
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS);
        assertFalse(gate.active());
        assertEquals(Collections.singletonList("自动恢复"), played);
        gate.playManually(() -> played.add("手动播放"));
        assertTrue(gate.active());
        gate.awaitFrame(600, () -> played.add("出声"));
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        gate.firstFrame();
        assertEquals(java.util.Arrays.asList("自动恢复", "手动播放", "出声"), played);
    }

    @Test public void 切页丢弃旧页延迟起播和解除静音() {
        VlcFeedGate gate = new VlcFeedGate(ui);
        gate.resume();
        gate.awaitFrame(3000, () -> fail("旧页出声"));
        gate.pause(() -> fail("旧页恢复"));
        gate.whenActive(() -> fail("旧页回包起播"));
        gate.changePage();
        gate.whenActive(() -> played.add("新页"));
        gate.resume();
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS);
        assertEquals(Collections.singletonList("新页"), played);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test public void 末尾两条失败停在重试入口且点击后能起播() throws Exception {
        VlcFeedPlayback feed = feed();
        RecyclerView.Adapter adapter = feed.pager.getAdapter();
        RecyclerView.ViewHolder holder = adapter.onCreateViewHolder(feed.pager, 0);
        adapter.onBindViewHolder(holder, 1);
        VlcFeedPager.PageView page = feed.pager.pageAt(1);
        feed.resume();
        feed.onResolved(0, false, null);
        feed.onResolved(1, true, null);
        assertTrue(session.hasFailed(0));
        assertTrue(session.hasFailed(1));
        assertEquals(View.VISIBLE, page.error.getVisibility());
        assertTrue(page.error.getText().toString().contains("重试"));
        assertTrue(page.error.performClick());
        page.error.performClick();
        assertEquals(Collections.singletonList(1), requests);
        assertFalse(session.hasFailed(1));
        assertTrue(session.hasFailed(0));
        assertEquals(View.GONE, page.error.getVisibility());
        feed.onResolved(1, false, resolved("fresh"));
        assertEquals(Collections.singletonList("1:https://video.test/fresh"), played);
        feed.close();
    }
}
