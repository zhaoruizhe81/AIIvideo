package com.huangguo.mobile;

import android.os.Handler;

/** 主线程上的播放意图。退后台保留当前页最后一个动作，换页、关闭则作废。 */
final class VlcFeedGate {
    private final Handler ui;
    private boolean foreground;
    private boolean manualPause;
    private int waitingEnd = -1;
    private Runnable pending;
    private Runnable frameTimeout;

    VlcFeedGate(Handler ui) { this.ui = ui; }

    boolean active() { return foreground && !manualPause; }
    boolean pausedManually() { return manualPause; }
    boolean foreground() { return foreground; }

    void awaitMore(int page) { waitingEnd = active() ? page : -1; }
    boolean waitingFor(int page) { return waitingEnd >= 0 && waitingEnd == page; }
    void cancelMore() { waitingEnd = -1; }

    /** 每次自然完播只消费一次回执。离开后即便又回到同一页也不补播。 */
    boolean takeMore(int page, boolean finished, boolean settled) {
        boolean advance = waitingFor(page) && active() && finished && settled;
        cancelMore();
        return advance;
    }

    void changePage() {
        cancelMore();
        cancelFrameTimeout();
        pending = null;
        manualPause = false;
    }

    void whenActive(Runnable action) {
        if (active()) action.run();
        else pending = action;
    }

    void pause(Runnable restore) {
        cancelMore();
        if (active() && pending == null) pending = restore;
        foreground = false;
        cancelFrameTimeout();
    }

    void pauseManually() {
        cancelMore();
        manualPause = true;
        cancelFrameTimeout();
    }

    void resume() {
        foreground = true;
        if (active() && pending != null) runPending();
    }

    void playManually(Runnable play) {
        if (!foreground) return;
        cancelMore();
        manualPause = false;
        if (pending != null) runPending();
        else play.run();
    }

    private void runPending() {
        Runnable action = pending;
        pending = null;
        action.run();
    }

    // 超时只能走失败或换线处理。出声必须等实际纹理更新。
    void awaitFrame(long delayMs, Runnable failure) {
        cancelFrameTimeout();
        if (!active()) return;
        frameTimeout = () -> {
            frameTimeout = null;
            if (active()) failure.run();
        };
        ui.postDelayed(frameTimeout, delayMs);
    }

    void cancelFrameTimeout() {
        if (frameTimeout != null) ui.removeCallbacks(frameTimeout);
        frameTimeout = null;
    }
}
