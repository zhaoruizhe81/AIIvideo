package com.huangguo.mobile;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.videolan.libvlc.MediaPlayer;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class VlcPreviewTest implements VlcControlsView.Host, VlcGestures.Host {
    private FrameLayout root;
    private VlcControlsView controls;
    private RecyclerView pager;
    private VlcGestures gestures;
    private int page, menu, taps, details, likes, bookmarks;
    private int duration, seeks, scrubs;
    private final ArrayList<Integer> pagerActions = new ArrayList<>();

    @Before public void setup() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().windowFocusChanged(true).get();
        root = new FrameLayout(activity);
        pager = new RecyclerView(activity) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                pagerActions.add(event.getActionMasked());
                return true;
            }
        };
        root.addView(pager);
        controls = new VlcControlsView(activity, this);
        gestures = new VlcGestures(activity, controls, this);
        controls.attach(root, "剧内标题", false, null);
        activity.setContentView(root);
        layout(360, 720);
    }

    private void layout(int width, int height) {
        for (int pass = 0; pass < 2; pass++) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, width, height);
        }
    }

    private TextView text(String label) {
        ArrayList<View> hits = new ArrayList<>();
        root.findViewsWithText(hits, label, View.FIND_VIEWS_WITH_TEXT);
        assertEquals(label, 1, hits.size());
        return (TextView) hits.get(0);
    }

    private Rect bounds(View v) {
        Rect r = new Rect(0, 0, v.getWidth(), v.getHeight());
        root.offsetDescendantRectToMyCoords(v, r);
        return r;
    }

    @Test public void 长拖按整段位移只切一页且不越界() {
        assertEquals(3, VlcFeedPager.dragTarget(2, 5, 1400, 2400));
        assertEquals(1, VlcFeedPager.dragTarget(2, 5, -1400, 2400));
        assertEquals(0, VlcFeedPager.dragTarget(0, 5, -800, 2400));
        assertEquals(4, VlcFeedPager.dragTarget(4, 5, 800, 2400));
        assertEquals(-1, VlcFeedPager.dragTarget(2, 5, 799, 2400));
        assertEquals(-1, VlcFeedPager.dragTarget(-1, 5, 1200, 2400));
    }

    @Test public void 常态保留片名与详情入口且锁屏隐藏并恢复() {
        controls.setMeta("硬解优先 · arm64");
        assertTrue(controls.titleView.isShown());
        assertTrue(controls.metaView.isShown());
        assertFalse(controls.rightRail.isShown());
        controls.setPreview("第一部", 18);
        controls.setMeta("1080p · 软解");
        layout(360, 720);
        assertFalse(controls.titleView.isShown());
        assertFalse(controls.metaView.isShown());
        TextView action = text("看全集");
        assertTrue(bounds(text("第一部")).top > 360);
        assertTrue(bounds(action).bottom <= bounds(controls.seekBar).top);
        action.performClick();
        controls.railDetailButton.performClick();
        controls.railLikeButton.performClick();
        controls.railBookmarkButton.performClick();
        assertEquals(2, details);
        assertEquals(1, likes);
        assertEquals(1, bookmarks);
        controls.setVisible(false);
        assertTrue(action.isShown());
        assertTrue(controls.rightRail.isShown());
        assertFalse(controls.isBarVisible());
        controls.setLocked(true);
        controls.setPreview("第二部", 1);
        assertFalse(action.isShown());
        assertFalse(controls.rightRail.isShown());
        controls.setLocked(false);
        assertTrue(controls.rightRail.isShown());
        assertSame(action, text("查看详情"));
        controls.setPreview("第三部", 0);
        assertSame(action, text("查看详情"));
    }

    @Test public void 长片名旋转后不挤占右栏和进度条() {
        String title = "这是一部很长的作品名，完整版的片名在小屏幕中应当被截断且不遮挡操作";
        controls.setPreview(title, 3);
        for (int[] size : new int[][]{{320, 568}, {720, 360}, {1080, 720}}) {
            layout(size[0], size[1]);
            Rect action = bounds(text("看全集"));
            Rect name = bounds(text(title));
            Rect rail = bounds(controls.rightRail);
            assertFalse(Rect.intersects(action, name));
            assertFalse(Rect.intersects(rail, name));
            assertFalse(Rect.intersects(rail, action));
            assertTrue(action.toString(), action.height() >= 48 && action.width() >= 48);
            assertTrue(action.bottom <= bounds(controls.seekBar).top);
            assertEquals(size[1] < 480 ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL,
                    controls.rightRail.getOrientation());
        }
    }

    @Test public void 按钮上的滑动交还分页器且不触发点击() {
        controls.setPreview("第一部", 18);
        layout(360, 720);
        for (View button : new View[]{controls.railLikeButton, controls.railBookmarkButton,
                controls.railDetailButton, text("看全集"), controls.playButton, controls.speedButton}) {
            pagerActions.clear();
            Rect bounds = bounds(button);
            touch(MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY());
            assertTrue(pagerActions.isEmpty());
            touch(MotionEvent.ACTION_MOVE, bounds.centerX(), bounds.centerY() - 18);
            touch(MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY() - 20);
            assertEquals(java.util.Arrays.asList(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
                    MotionEvent.ACTION_UP), pagerActions);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(0, likes + bookmarks + details);
    }

    private void touch(int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(0, 10, action, x, y, 0);
        try { root.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    @Test public void 进度条只提交当页完成的拖动() {
        controls.setPreview("一", 1);
        layout(360, 720);
        Rect bar = bounds(controls.seekBar);
        duration = 80000;
        for (int i = 0; i < 4; i++) {
            if (i == 2) duration = 0;
            touch(MotionEvent.ACTION_DOWN, bar.centerX(), bar.centerY());
            touch(MotionEvent.ACTION_MOVE, bar.centerX() + 40, bar.centerY());
            if (i == 0) page++;
            duration = 80000;
            touch(i == 1 ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP, bar.centerX() + 50, bar.centerY());
            assertEquals(i == 3 ? 1 : 0, seeks);
            assertEquals(0, scrubs);
        }
        assertTrue(pagerActions.isEmpty());
    }

    private boolean event(int action, int x, int y) {
        MotionEvent event = MotionEvent.obtain(0, 10, action, x, y, 0);
        try { return gestures.onInterceptTouchEvent(pager, event); }
        finally { event.recycle(); }
    }

    private void hold() {
        shadowOf(Looper.getMainLooper()).idleFor(ViewConfiguration.getLongPressTimeout() + 20, TimeUnit.MILLISECONDS);
    }

    @Test public void 长按只在刷视频当页触发一次并消费抬手() {
        event(MotionEvent.ACTION_DOWN, 100, 200);
        hold();
        assertEquals(0, menu);
        controls.setPreview("一", 1);
        event(MotionEvent.ACTION_DOWN, 100, 200);
        hold();
        assertEquals(1, menu);
        assertTrue(event(MotionEvent.ACTION_UP, 100, 200));
        assertEquals(0, taps);
        event(MotionEvent.ACTION_DOWN, 100, 200);
        event(MotionEvent.ACTION_UP, 100, 200);
        hold();
        assertEquals(1, taps);
        assertEquals(1, menu);
    }

    @Test public void 翻页取消或锁定不弹菜单且未起播横划不定位() {
        controls.setPreview("一", 1);
        event(MotionEvent.ACTION_DOWN, 100, 200);
        page++;
        hold();
        event(MotionEvent.ACTION_DOWN, 100, 200);
        assertFalse(event(MotionEvent.ACTION_MOVE, 101, 100));
        assertFalse(event(MotionEvent.ACTION_MOVE, 300, 199));
        hold();
        event(MotionEvent.ACTION_DOWN, 100, 200);
        event(MotionEvent.ACTION_CANCEL, 100, 200);
        hold();
        event(MotionEvent.ACTION_DOWN, 100, 200);
        assertTrue(event(MotionEvent.ACTION_MOVE, 200, 200));
        assertEquals(0, scrubs);
        assertFalse(controls.hintView.isShown());
        hold();
        controls.setLocked(true);
        assertTrue(event(MotionEvent.ACTION_DOWN, 100, 200));
        hold();
        assertEquals(0, menu);
        assertEquals(0, taps);
    }

    @Test public void 横划按起点计算并核对页播放器和本次媒体() {
        VlcGestures.FeedSeek seek = new VlcGestures.FeedSeek();
        Object player = new Object(), media = new Object();
        assertFalse(seek.start(0, player, media, -1, 100));
        assertFalse(seek.start(0, player, media, 0, 0));
        assertFalse(seek.start(-1, player, media, 0, 100));
        assertTrue(seek.start(0, player, media, 60000, 200000));
        assertEquals(150000, seek.target(50, 100));
        assertEquals(0, seek.target(-50, 100));
        assertEquals(200000, seek.target(100, 100));
        assertTrue(seek.matches(0, player, media));
        assertFalse(seek.matches(2, player, media));
        assertFalse(seek.matches(0, new Object(), media));
        assertFalse(seek.matches(0, player, new Object()));
        seek.clear();
        assertFalse(seek.matches(0, player, media));
    }

    @Override public void onBack() {}
    @Override public void onPlayPause() {}
    @Override public void onSeekBy(long delta) {}
    @Override public void onSeekTo(long progress) { seeks++; }
    @Override public void onSpeedToggle() {}
    @Override public void onScrubStart() { scrubs++; }
    @Override public void onScrubEnd() { scrubs--; }
    @Override public int durationMs() { return duration; }
    @Override public void onLockToggle() {}
    @Override public void onOpenDetail() { details++; }
    @Override public void onToggleBookmark() { bookmarks++; }
    @Override public void onToggleLike() { likes++; }
    @Override public boolean locked() { return controls.locked; }
    @Override public MediaPlayer currentPlayer() { return null; }
    @Override public long duration() { return 0; }
    @Override public void toggleBars() { taps++; }
    @Override public int gesturePosition() { return page; }
    @Override public void onFeedMenu() { menu++; }
}
