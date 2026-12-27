package com.huangguo.mobile;

import android.os.Handler;

/** 主线程上的播放意图。退后台保留当前页最后一个动作，换页、关闭则作废。 */
final class VlcFeedGate {
    private final Handler ui;
    private boolean foreground;
    private boolean manualPause;
    private Runnable pending;
    private Runnable sound;
    private final Runnable timeout = this::firstFrame;

    VlcFeedGate(Handler ui) { this.ui = ui; }

    boolean active() { return foreground && !manualPause; }

    void changePage() {
        cancelSound();
        pending = null;
        manualPause = false;
    }

    void whenActive(Runnable action) {
        if (active()) action.run();
        else pending = action;
    }

    void pause(Runnable restore) {
        if (active() && pending == null) pending = restore;
        foreground = false;
        cancelSound();
    }

    void pauseManually() {
        manualPause = true;
        cancelSound();
    }

    void resume() {
        foreground = true;
        if (active() && pending != null) runPending();
    }

    void playManually(Runnable play) {
        if (!foreground) return;
        manualPause = false;
        if (pending != null) runPending();
        else play.run();
    }

    private void runPending() {
        Runnable action = pending;
        pending = null;
        action.run();
    }

    void awaitFrame(long delayMs, Runnable unmute) {
        cancelSound();
        if (!active()) return;
        sound = unmute;
        ui.postDelayed(timeout, delayMs);
    }

    void firstFrame() {
        Runnable action = sound;
        cancelSound();
        if (active() && action != null) action.run();
    }

    void cancelSound() {
        ui.removeCallbacks(timeout);
        sound = null;
    }
}
