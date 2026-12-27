package com.huangguo.mobile;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import androidx.recyclerview.widget.RecyclerView;
import org.videolan.libvlc.MediaPlayer;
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
    }
    private static final long SEEK_SPAN_MS = 180000;   // 横划满屏 = 3 分钟
    private static final float TOUCH_SLOP_DP = 14f;
    private final Activity activity;
    private final VlcControlsView controls;
    private final Host host;
    private boolean seekMode;
    private long gestureTarget;

    VlcGestures(Activity activity, VlcControlsView controls, Host host) {
        this.activity = activity;
        this.controls = controls;
        this.host = host;
    }

    @Override public boolean onInterceptTouchEvent(RecyclerView rv, MotionEvent e) {
        if (host.locked()) {
            // 全吃掉：翻页、横划拖进度、单击出控件都不该发生。
            // 只留一句提示告诉用户怎么解开。
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dx) < controls.dp(TOUCH_SLOP_DP) && Math.abs(dy) < controls.dp(TOUCH_SLOP_DP)) {
                    controls.flashLockPrompt();
                }
            }
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = e.getX(); downY = e.getY(); downAt = System.currentTimeMillis();
                seekMode = false;
            }
            return true;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = e.getX(); downY = e.getY(); downAt = System.currentTimeMillis();
            seekMode = false;
            return false;
        }
        // 单击（没挪、够快）= 出/收控件。RecyclerView 自己会吞 DOWN，
        // OnClickListener 收不到，所以 tap 的识别只能放在这里。
        if (e.getActionMasked() == MotionEvent.ACTION_UP && !seekMode
                && System.currentTimeMillis() - downAt < 300) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            if (Math.abs(dx) < controls.dp(TOUCH_SLOP_DP) && Math.abs(dy) < controls.dp(TOUCH_SLOP_DP)) {
                host.toggleBars();
            }
        }
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            // 横向够长就归 seek；竖向还给翻页器
            if (!seekMode && Math.abs(dx) > controls.dp(TOUCH_SLOP_DP) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                seekMode = true;
            }
            if (seekMode) return true;
        }
        return false;
    }

    @Override public void onTouchEvent(RecyclerView rv, MotionEvent e) {
        if (host.locked()) {
            // 锁定时 DOWN 已经被 intercept 吃掉，后续的 MOVE/UP 走到这里。
            // 提示只能在这儿给 —— 拦到 intercept 之后不会再回调它。
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dx) < controls.dp(TOUCH_SLOP_DP) && Math.abs(dy) < controls.dp(TOUCH_SLOP_DP)) {
                    controls.flashLockPrompt();
                }
            }
            return;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && seekMode) {
            float dx = e.getX() - downX;
            MediaPlayer mp = host.currentPlayer();
            long time = mp == null ? 0 : Math.max(0, mp.getTime());
            long dur = mp == null ? 0 : mp.getLength();
            long target = time + (long) (dx / Math.max(1, rv.getWidth()) * SEEK_SPAN_MS);
            if (dur > 0) target = Math.max(0, Math.min(dur, target));
            controls.showHint((target >= time ? "快进 " : "回退 ")
                    + Math.abs((target - time) / 1000) + " 秒 · "
                    + fmt(target) + (dur > 0 ? " / " + fmt(dur) : ""));
            gestureTarget = target;
            return;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && seekMode) {
            MediaPlayer mp = host.currentPlayer();
            if (mp != null && gestureTarget >= 0) mp.setTime(gestureTarget);
            controls.hideHintSoon();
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
