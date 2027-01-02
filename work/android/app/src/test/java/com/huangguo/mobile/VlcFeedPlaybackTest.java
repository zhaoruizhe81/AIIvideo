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
    private final ArrayList<Integer> more = new ArrayList<>();
    private VlcPlaylist list;

    /** 只替换页面取址和原生播放两处外部调用。使用真实的回包、暂停、翻页和重试逻辑。 */
    private VlcFeedPlayback feed() throws Exception {
        return feed(new JSONObject("{\"feedList\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"index\":1}"));
    }

    private VlcFeedPlayback feed(JSONObject data) {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        list = new VlcPlaylist(data);
        return new VlcFeedPlayback(activity, list, data, session,
                new VlcPageBridge(ui), null, new VlcControlsView(activity, null), null) {
            @Override void requestMore(int pos) { if (list.beginMore(pos)) more.add(pos); }
            @Override void playPage(int pos, String url) { played.add(pos + ":" + url); }
            @Override void requestEpisode(int pos, boolean prefetch) {
                requests.add(pos);
            }
        };
    }

    private void layout(VlcFeedPager pager) {
        pager.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY));
        pager.layout(0, 0, 480, 800);
        pager.commitSnap();
    }

    @Test public void 跨两页吸附和隐藏撤销始终返回原列表下标() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'001'},{id:'1'},{id:'abc-002'},{id:'z'}],hidden:['z']}"));
        VlcFeedPager pager = feed.pager;
        layout(pager);
        assertTrue(pager.settledAt(0));
        pager.scrollBy(0, 1600);
        pager.commitSnap();
        assertTrue(pager.settledAt(2));
        assertFalse(pager.settledAt(0));
        assertEquals(1, pager.skipTarget(2, 1));
        feed.setHidden("1", true);
        layout(pager);
        assertEquals(2, pager.getAdapter().getItemCount());
        assertEquals(2, pager.neighbor(0, 1));
        assertEquals(0, pager.skipTarget(2, 1));
        feed.setHidden("1", false);
        layout(pager);
        assertEquals(3, pager.getAdapter().getItemCount());
        assertEquals(1, pager.neighbor(0, 1));
        feed.close();
        assertFalse(pager.settledAt(0));
    }

    @Test public void 点名中间一部解析失败保留片名且不跳到正常邻居() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'a'},{id:'b',title:'作品乙'},{id:'c'}],index:1}"));
        feed.resume();
        layout(feed.pager);
        assertTrue(feed.pager.settledAt(1));
        feed.onResolved(1, false, null);
        VlcFeedPager.PageView page = feed.pager.pageAt(1);
        assertTrue(feed.pager.settledAt(1));
        assertEquals("作品乙", page.title.getText());
        assertEquals(View.VISIBLE, page.poster.getVisibility());
        assertTrue(page.error.performClick());
        assertEquals(Collections.singletonList(1), requests);
        feed.close();
    }

    @Test public void 暂停预览返回保留毫秒且点击前不取流() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'a'}],start:1234,previewPaused:true}"));
        feed.resume();
        feed.onResolved(0, false, resolved("a"));
        feed.pause();
        feed.resume();
        assertTrue(feed.previewPaused());
        assertEquals(1234, feed.previewPosition());
        assertTrue(played.isEmpty());
        feed.toggle(false);
        assertFalse(feed.previewPaused());
        assertEquals(Collections.singletonList("0:https://video.test/a"), played);
        feed.close();
    }

    private VlcFeedPlayback endedFeed() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'a'}],hasMore:true,nextPage:2}"));
        feed.resume();
        layout(feed.pager);
        session.finished(0);
        feed.advanceAfterEnd();
        assertEquals(Collections.singletonList(0), more);
        return feed;
    }

    private void appendOne(VlcFeedPlayback feed) {
        VlcPlaylist.MoreRequest request = list.moreRequest();
        VlcPlaylist.MorePage page = request.read("{listToken:'',generation:'',requestId:" + request.id
                + ",fromIndex:1,page:2,status:'added',items:[{id:'b'}],hasMore:false}");
        int count = list.finishMore(request, page);
        assertEquals(1, count);
        feed.moreResult(1, count);
        assertEquals(2, feed.pager.getAdapter().getItemCount());
    }

    @Test public void 自然播完续页失败可点击原游标重试并接播() throws Exception {
        VlcFeedPlayback feed = endedFeed();
        feed.moreResult(1, list.finishMore(list.moreRequest(), VlcPlaylist.MorePage.FAILED));
        VlcFeedPager.PageView page = feed.pager.pageAt(0);
        assertTrue(page.error.getText().toString().contains("重试"));
        assertTrue(page.error.performClick());
        assertEquals(2, more.size());
        assertEquals(2, list.moreRequest().page);
        appendOne(feed);
        // 暂停的 Looper 尚未执行动画帧，此时 LayoutManager 已接收滚动目标。
        assertTrue(feed.pager.getLayoutManager().isSmoothScrolling());
        feed.close();
    }

    @Test public void 自然完播后退后台再回来迟到增量只追加不抢播() throws Exception {
        VlcFeedPlayback feed = endedFeed();
        feed.pause();
        feed.resume();
        appendOne(feed);
        assertTrue(feed.pager.settledAt(0));
        assertFalse(feed.pager.getLayoutManager().isSmoothScrolling());
        assertTrue(played.isEmpty());
        feed.close();
    }

    @Test public void 完播等待仅消费一次且重播暂停拖动切页会取消() {
        VlcFeedGate gate = new VlcFeedGate(ui);
        gate.resume();
        gate.awaitMore(7);
        assertTrue(gate.takeMore(7, true, true));
        assertFalse(gate.takeMore(7, true, true));
        gate.awaitMore(7);
        gate.pauseManually();
        gate.playManually(() -> {});
        assertFalse(gate.takeMore(7, true, true));
        gate.awaitMore(7);
        gate.playManually(() -> {});
        assertFalse(gate.takeMore(7, true, true));
        gate.awaitMore(7);
        assertFalse(gate.takeMore(7, true, false));
        gate.awaitMore(7);
        gate.changePage();
        assertFalse(gate.takeMore(7, true, true));
    }

    @Test public void 末条取址失败仍能续页但不自动跳走() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'a'}],hasMore:true,nextPage:2}"));
        feed.resume();
        layout(feed.pager);
        feed.onResolved(0, false, null);
        assertEquals(Collections.singletonList(0), more);
        appendOne(feed);
        assertTrue(feed.pager.settledAt(0));
        assertTrue(session.hasFailed(0));
        assertTrue(played.isEmpty());
        feed.close();
    }

    @Test public void 尾条取址命中本地下载时全程不拉下一页() throws Exception {
        VlcFeedPlayback feed = feed(new JSONObject("{feedList:[{id:'a'}],hasMore:true,nextPage:2}"));
        feed.resume();
        layout(feed.pager);
        feed.toggle(false);
        assertEquals(Collections.singletonList(0), requests);
        assertTrue(more.isEmpty());
        String url = "offline:f09dd921-d288-4db0-8c02-e577f6eeaa10";
        feed.onResolved(0, false, VlcPageBridge.parseEpisodeResolution(url));
        assertEquals(Collections.singletonList("0:" + url), played);
        session.finished(0);
        feed.advanceAfterEnd();
        assertTrue(more.isEmpty());
        assertTrue(feed.pager.pageAt(0).error.getText().toString().contains("重播"));
        feed.close();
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

    @Test public void 退后台取消首帧超时且手动暂停优先于自动恢复() {
        VlcFeedGate gate = new VlcFeedGate(ui);
        gate.resume();
        gate.awaitFrame(3000, () -> fail("后台不应换线"));
        gate.pause(() -> played.add("自动恢复"));
        gate.pause(null);
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS);
        assertTrue(played.isEmpty());
        gate.resume();
        gate.awaitFrame(600, () -> fail("手动暂停后换线"));
        gate.pauseManually();
        gate.pause(() -> fail("手动暂停不应自动恢复"));
        gate.resume();
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS);
        assertFalse(gate.active());
        assertEquals(Collections.singletonList("自动恢复"), played);
        gate.playManually(() -> played.add("手动播放"));
        assertTrue(gate.active());
        gate.awaitFrame(600, () -> fail("已有首帧"));
        gate.cancelFrameTimeout();
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        gate.awaitFrame(600, () -> played.add("超时"));
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertEquals(java.util.Arrays.asList("自动恢复", "手动播放", "超时"), played);
    }

    @Test public void 切页丢弃旧页延迟起播和超时() {
        VlcFeedGate gate = new VlcFeedGate(ui);
        gate.resume();
        gate.awaitFrame(3000, () -> fail("旧页超时"));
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
