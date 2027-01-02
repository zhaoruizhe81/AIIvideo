package com.huangguo.mobile;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import androidx.recyclerview.widget.RecyclerView;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import java.util.Locale;

/** 分页模式保留纵向翻页；单集模式将纵向手势分配给音量和亮度。 */
final class VlcGestures extends RecyclerView.SimpleOnItemTouchListener {
    interface Host {
        boolean locked();
        MediaPlayer currentPlayer();
        long duration();
        void onScrubStart();
        void onScrubEnd();
        void toggleBars();
        int gesturePosition();
        void onFeedMenu();
    }
    private static final long SEEK_SPAN_MS = 180000;   // 横划满屏 = 3 分钟
    private static final float TOUCH_SLOP_DP = 14f;
    private final Activity activity;
    private final VlcControlsView controls;
    private final Host host;
    private boolean tap, menuShown, blocked;
    private int downPage;
    private RecyclerView pressPager;
    private final Runnable longPress = this::openMenu;
    private final FeedSeek seek = new FeedSeek();
    private long gestureTarget;

    VlcGestures(Activity activity, VlcControlsView controls, Host host) {
        this.activity = activity;
        this.controls = controls;
        this.host = host;
    }

    /** 点击留给浮层按钮，明显滑动则取消点击并交回下方分页器。进度条保留原生拖动。 */
    static void passSwipes(View button, RecyclerView pager) {
        if (button instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) button;
            for (int i = 0; i < group.getChildCount(); i++) passSwipes(group.getChildAt(i), pager);
            return;
        }
        if (!button.isClickable() || button instanceof android.widget.SeekBar) return;
        button.setOnTouchListener(new View.OnTouchListener() {
            private final int[] origin = new int[2];
            private float startX, startY;
            private boolean passing;

            @Override public boolean onTouch(View view, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    passing = false;
                    startX = event.getRawX(); startY = event.getRawY();
                    return false;
                }
                if (!passing) {
                    if (action != MotionEvent.ACTION_MOVE || event.getPointerCount() != 1) return false;
                    float distance = Math.max(Math.abs(event.getRawX() - startX), Math.abs(event.getRawY() - startY));
                    if (distance < TOUCH_SLOP_DP * view.getResources().getDisplayMetrics().density) return false;
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    view.onTouchEvent(cancel);
                    cancel.recycle();
                    passing = true;
                    pager.getLocationOnScreen(origin);
                    MotionEvent down = MotionEvent.obtain(event.getDownTime(), event.getDownTime(), MotionEvent.ACTION_DOWN,
                            startX - origin[0], startY - origin[1], 0);
                    pager.dispatchTouchEvent(down);
                    down.recycle();
                }
                MotionEvent copy = MotionEvent.obtain(event);
                copy.setLocation(event.getRawX() - origin[0], event.getRawY() - origin[1]);
                pager.dispatchTouchEvent(copy);
                copy.recycle();
                return true;
            }
        });
    }

    @Override public boolean onInterceptTouchEvent(RecyclerView rv, MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelPress();
            endSeek();
            downX = e.getX(); downY = e.getY(); downAt = e.getEventTime();
            downPage = host.gesturePosition();
            blocked = host.locked();
            menuShown = false;
            tap = rv.getScrollState() == RecyclerView.SCROLL_STATE_IDLE;
            if (!blocked && tap && controls.isFeedList() && downPage >= 0) {
                pressPager = rv;
                rv.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
            }
            return blocked;
        }
        if (menuShown || blocked || host.locked()) {
            cancelPress();
            return true;
        }
        float dx = e.getX() - downX, dy = e.getY() - downY;
        if (action != MotionEvent.ACTION_MOVE || !nearDown(dx, dy)) cancelPress();
        if (action == MotionEvent.ACTION_UP) {
            if (tap && nearDown(dx, dy) && e.getEventTime() - downAt < 300) host.toggleBars();
            tap = false;
        } else if (action != MotionEvent.ACTION_MOVE || rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
            tap = false;
            cancelPress();
        } else if (tap && !nearDown(dx, dy)) {
            tap = false;
            // 方向只判一次。首个越界 MOVE 可能不会再投递给 onTouchEvent。
            if (Math.abs(dx) > Math.abs(dy) * 1.4f) {
                MediaPlayer player = host.currentPlayer();
                if (downPage >= 0 && downPage == host.gesturePosition() && canSeek(player)
                        && seek.start(downPage, player, mediaIdentity(player), player.getTime(), player.getLength())) {
                    host.onScrubStart();
                    previewSeek(dx, rv.getWidth());
                }
                return true;
            }
        }
        return false;
    }

    private boolean nearDown(float dx, float dy) {
        return Math.max(Math.abs(dx), Math.abs(dy)) < controls.dp(TOUCH_SLOP_DP);
    }

    private void cancelPress() {
        if (pressPager != null) pressPager.removeCallbacks(longPress);
        pressPager = null;
    }

    private void openMenu() {
        RecyclerView rv = pressPager;
        pressPager = null;
        if (rv == null || !tap || !rv.isAttachedToWindow() || !rv.hasWindowFocus()
                || rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE || host.locked()
                || !controls.isFeedList() || host.gesturePosition() != downPage) return;
        tap = false;
        menuShown = true;
        host.onFeedMenu();
    }

    @Override public void onTouchEvent(RecyclerView rv, MotionEvent e) {
        int action = e.getActionMasked();
        float dx = e.getX() - downX;
        if (blocked || host.locked() || menuShown || action == MotionEvent.ACTION_CANCEL || e.getPointerCount() != 1) {
            if (blocked && host.locked() && action == MotionEvent.ACTION_UP
                    && nearDown(dx, e.getY() - downY)) controls.flashLockPrompt();
            endSeek();
            return;
        }
        if (!seek.active()) return;
        MediaPlayer player = host.currentPlayer();
        if (!canSeek(player) || !seek.matches(host.gesturePosition(), player, mediaIdentity(player))) {
            endSeek();
        } else if (action == MotionEvent.ACTION_MOVE) {
            previewSeek(dx, rv.getWidth());
        } else if (action == MotionEvent.ACTION_UP) {
            player.setTime(seek.target(dx, rv.getWidth()));
            endSeek();
        }
    }

    private static boolean canSeek(MediaPlayer player) {
        if (player == null || player.isReleased() || !player.isSeekable()) return false;
        int state = player.getPlayerState();
        return state == IMedia.State.Playing || state == IMedia.State.Paused;
    }

    private static IMedia mediaIdentity(MediaPlayer player) {
        // getMedia 会 retain。仅比较 Java 对象身份，不持有额外的原生引用。
        IMedia media = player.getMedia();
        if (media != null) media.release();
        return media;
    }

    private void previewSeek(float dx, int width) {
        long target = seek.target(dx, width);
        controls.showHint((target >= seek.start ? "快进 " : "回退 ")
                + Math.abs((target - seek.start) / 1000) + " 秒 · " + fmt(target) + " / " + fmt(seek.duration));
    }

    private void endSeek() {
        if (!seek.active()) return;
        seek.clear();
        controls.hideHintSoon();
        host.onScrubEnd();
    }

    /** 两页后可能复用同一播放器，换线也会替换同页的媒体。 */
    static final class FeedSeek {
        private int page;
        private Object player, media;
        private long start, duration;

        boolean start(int page, Object player, Object media, long time, long duration) {
            clear();
            if (page < 0 || player == null || media == null || time < 0 || duration <= 0) return false;
            this.page = page;
            this.player = player;
            this.media = media;
            this.start = time;
            this.duration = duration;
            return true;
        }

        boolean active() { return player != null; }
        void clear() { player = media = null; }
        boolean matches(int page, Object player, Object media) {
            return active() && this.page == page && this.player == player && this.media == media;
        }
        long target(float dx, int width) {
            long delta = (long) (dx / Math.max(1, width) * SEEK_SPAN_MS);
            return Math.max(0, Math.min(duration, start + delta));
        }
    }

    private float downX, downY;
    private long downAt, gestureStartMs;
    private int gesture = 0;              // 0 未定 / 1 拖进度 / 2 亮度 / 3 音量
    private float downBrightness;
    private int downVolume, maxVolume;

    boolean onRootTouch(View root, MotionEvent event) {
        MediaPlayer player = host.currentPlayer();
        long durationMs = host.duration();
        // root（父 FrameLayout）的 OnTouchListener 在 dispatch 阶段先于子 View 收到事件；
        // 对 DOWN 返回 true 会消费掉整条事件，子按钮（右侧头像/收藏、左上锁）就点不到。
        // 所以 DOWN 先做命中判断：按在某个「可见的 overlay 按钮」上就 return false 放行。
        // 坐标口径统一：getRawX/Y（屏幕）配 getGlobalVisibleRect（屏幕）。
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                && controls.hitOverlayButton((int) event.getRawX(), (int) event.getRawY())) {
            // 不消费、不记手势状态 —— 让子 View 正常拿到这次点击。
            return false;
        }
        if (host.locked()) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getX(); downY = event.getY(); downAt = System.currentTimeMillis();
                gesture = 0;
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                float dx = event.getX() - downX, dy = event.getY() - downY;
                if (Math.abs(dx) < controls.dp(TOUCH_SLOP_DP) && Math.abs(dy) < controls.dp(TOUCH_SLOP_DP)
                        && System.currentTimeMillis() - downAt < 300) {
                    controls.flashLockPrompt();
                }
            }
            return true;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX(); downY = event.getY(); downAt = System.currentTimeMillis();
                gesture = 0;
                try { downBrightness = activity.getWindow().getAttributes().screenBrightness; } catch (Throwable ignored) {}
                if (downBrightness < 0) downBrightness = 0.5f;
                try {
                    AudioManager audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                    maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    downVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
                } catch (Throwable ignored) { maxVolume = 0; }
                if (player != null) gestureStartMs = player.getTime();
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (gesture == 0) {
                    if (Math.abs(dx) < controls.dp(TOUCH_SLOP_DP) && Math.abs(dy) < controls.dp(TOUCH_SLOP_DP)) return true;
                    if (Math.abs(dx) > Math.abs(dy)) gesture = 1;
                    else gesture = event.getX() < root.getWidth() / 2f ? 2 : 3;
                    if (gesture == 1) host.onScrubStart();
                }
                if (gesture == 1) {
                    long target = gestureStartMs + (long) (dx / Math.max(1, root.getWidth()) * SEEK_SPAN_MS);
                    if (durationMs > 0) target = Math.max(0, Math.min(durationMs, target));
                    gestureTarget = Math.max(0, target);
                    long delta = (gestureTarget - gestureStartMs) / 1000;
                    controls.showHint((delta >= 0 ? "快进 " : "回退 ") + Math.abs(delta) + " 秒 · "
                            + fmt(gestureTarget) + (durationMs > 0 ? " / " + fmt(durationMs) : ""));
                } else if (gesture == 2) {
                    float value = downBrightness - dy / Math.max(1, root.getHeight());
                    value = Math.max(0.02f, Math.min(1f, value));
                    WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
                    attrs.screenBrightness = value;
                    activity.getWindow().setAttributes(attrs);
                    controls.showHint("亮度 " + Math.round(value * 100) + "%");
                } else if (gesture == 3 && maxVolume > 0) {
                    float ratio = downVolume - dy / Math.max(1f, root.getHeight()) * maxVolume;
                    int value = Math.max(0, Math.min(maxVolume, Math.round(ratio)));
                    try {
                        AudioManager audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
                    } catch (Throwable ignored) {}
                    controls.showHint("音量 " + Math.round(value * 100f / maxVolume) + "%");
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                long spent = System.currentTimeMillis() - downAt;
                if (gesture == 1) {
                    if (player != null) player.setTime(gestureTarget);
                    host.onScrubEnd();
                } else if (gesture == 0 && spent < 260) {
                    host.toggleBars();
                }
                controls.hideHintSoon();
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                controls.hideHintSoon();
                return true;
            default:
                return false;
        }
    }

    static String fmt(long ms) {
        if (ms <= 0) return "00:00";
        long total = ms / 1000;
        long hour = total / 3600;
        long minute = (total % 3600) / 60;
        long second = total % 60;
        if (hour > 0) return String.format(Locale.US, "%d:%02d:%02d", hour, minute, second);
        return String.format(Locale.US, "%02d:%02d", minute, second);
    }
}
