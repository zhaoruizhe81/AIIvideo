package com.huangguo.mobile;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;

import org.json.JSONObject;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.Locale;

import static com.huangguo.mobile.VlcGestures.fmt;
import static com.huangguo.mobile.VlcProgress.singlePosition;

/** 单集播放会话。只持有本次装载的播放器，底层引擎由 Activity 统一释放。 */
final class VlcSinglePlayback implements VlcPlayback {
    interface Host {
        float rate();
        boolean finishing();
        String errorText();
        void bars(boolean visible);
        void hideLater();
        void error(String stage, String code, String message);
    }

    private final Host host;
    private final VlcPlaylist list;
    private final JSONObject payload;
    private final VlcSession session;
    private final VlcControlsView controls;
    private final StartTimer timer = new StartTimer();
    final SurfaceView surface;
    private boolean closed;
    private VlcMediaEngine engine;
    private RelayTrace trace;

    private int surfaceWidth;
    private int surfaceHeight;

    private MediaPlayer player;
    private long durationMs = 0;
    private final long tCreate;
    private long tVlcReady;
    private long tPlay;
    private boolean tLogged;
    private long startedAt = 0;      // 页面要求从哪开始（ms）
    private boolean ended = false;
    private long savedPosition = 0;
    private boolean resumed;
    private boolean paused;
    private boolean errorPending;
    private String lastMeta = "";
    private boolean persisted;

    /** 每条线路只累计前台等待时间，反复收起再打开不会重置超时。 */
    static final class StartTimer {
        private static final long LIMIT_MS = 15_000L;
        private final Handler ui = new Handler(Looper.getMainLooper());
        private Runnable timeout;
        private long remaining;
        private long deadline;

        void arm(Runnable task) {
            cancel();
            remaining = LIMIT_MS;
            timeout = () -> {
                timeout = null;
                deadline = 0;
                task.run();
            };
        }

        boolean pending() { return timeout != null; }

        void resume() {
            if (timeout == null || deadline != 0) return;
            deadline = SystemClock.uptimeMillis() + remaining;
            ui.postAtTime(timeout, deadline);
        }

        void pause() {
            if (timeout == null || deadline == 0) return;
            ui.removeCallbacks(timeout);
            remaining = Math.max(0, deadline - SystemClock.uptimeMillis());
            deadline = 0;
        }

        void cancel() {
            pause();
            timeout = null;
        }
    }

    VlcSinglePlayback(Context context, VlcPlaylist list, JSONObject payload, VlcSession session,
                      VlcControlsView controls, Host host, long createdAt) {
        this.list = list;
        this.payload = payload;
        this.session = session;
        this.controls = controls;
        this.host = host;
        tCreate = createdAt;
        startedAt = savedPosition = payload.optLong("start", 0L);
        surface = new SurfaceView(context);
        surface.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surface.getHolder().addCallback(surfaceCallback);
    }

    @Override public MediaPlayer current() { return player; }
    @Override public long duration() { return durationMs; }
    @Override public int position() { return list.initialPosition; }
    @Override public RelayTrace currentTrace() { return trace; }

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override public void surfaceCreated(SurfaceHolder holder) {}
        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (closed || surface.getHolder() != holder) return;
            surfaceWidth = width;
            surfaceHeight = height;
            resize();
        }
        @Override public void surfaceDestroyed(SurfaceHolder holder) {
            if (closed || surface.getHolder() != holder) return;
            surfaceWidth = surfaceHeight = 0;
        }
    };

    @Override public void start(VlcMediaEngine engine) {
        this.engine = engine;
        tVlcReady = System.currentTimeMillis();
        try {
            player = engine.newPlayer();
            IVLCVout vout = player.getVLCVout();
            vout.setVideoView(surface);
            vout.attachViews();
            resize();
            playLine(currentUrl(), host.rate());
        } catch (Throwable failure) {
            closePlayer();
            throw failure;
        }
    }

    private void playLine(String url, float rate) {
        Media media = engine.media(player, url);
        if (media == null) {
            closePlayer();
            host.error("offline-error", "Missing", OfflinePlayback.MISSING);
            return;
        }
        VlcEventGate.Binding binding = engine.bind(player, media, list.initialPosition,
                session.generation(), this::onEvent);
        trace = engine.trace(player);

        if (rate > 0.1f && Math.abs(rate - 1.0f) > 0.01f) player.setRate(rate);

        tPlay = System.currentTimeMillis();
        player.play();
        android.util.Log.i("HG.Vlc", "play() 提交：libVLC " + (tVlcReady - tCreate)
                + "ms，建播放器到提交 " + (tPlay - tVlcReady) + "ms");
        timer.arm(() -> {
            if (!resumed || paused || closed || host.finishing() || ended
                    || !engine.events.matches(binding, player, list.initialPosition, session.generation())) return;
            android.util.Log.w("HG.Vlc", "单集起播超时，等待视频输出 " + StartTimer.LIMIT_MS + "ms");
            failLine(true);
        });
        resumeChecks();
        controls.setSpinnerVisible(true);
        controls.setMeta((engine.hwDecode ? "硬解优先" : "软解") + " · " + VlcPlayerActivity.abi());
        host.hideLater();
    }

    private void resumeChecks() {
        if (!resumed || paused || closed || host.finishing() || player == null) return;
        if (errorPending) {
            failLine(false);
        } else timer.resume();
    }

    private void failLine(boolean timeout) {
        if (closed || host.finishing() || ended || player == null) return;
        timer.cancel();
        engine.events.forget(player);
        // 后台或手动暂停时只记下失败，恢复前不消耗备选、不启动新的取流。
        errorPending = !resumed || paused;
        if (errorPending) return;
        savedPosition = singlePosition(startedAt, savedPosition, player.getTime());
        if (durationMs <= 0) durationMs = player.getLength();
        if (OfflinePlayback.isUrl(currentUrl())) {
            closePlayer();
            host.error("offline-error", timeout ? "StartTimeout" : "EncounteredError",
                    timeout ? "本地视频起播超时，请重新打开或重新下载。" : OfflinePlayback.FAILED);
            return;
        }
        String next = session.failOver(list.initialPosition);
        if (next == null) {
            closePlayer();
            if (timeout) host.error("vlc-error", "StartTimeout", "等待播放超时，请检查网络或更换来源。");
            else host.error("vlc-error", "EncounteredError", playbackFailureText());
            return;
        }
        android.util.Log.i("HG.Vlc", "换线：单集 → 备选 " + session.altCursor(position()) + "，续播 " + savedPosition + "ms");
        controls.showHint(timeout ? "起播超时，正在换线" : "正在切换备用线路");
        controls.hideHintSoon();
        restart(next, savedPosition);
    }

    /** libVLC 需要实际像素尺寸，否则画面会缩在 SurfaceView 一角。 */
    @Override public void resize() {
        try {
            if (player == null) return;
            int width = surfaceWidth > 0 ? surfaceWidth : surface.getWidth();
            int height = surfaceHeight > 0 ? surfaceHeight : surface.getHeight();
            if (width <= 0 || height <= 0) return;
            IVLCVout vout = player.getVLCVout();
            if (vout != null) vout.setWindowSize(width, height);
        } catch (RuntimeException e) {
            android.util.Log.w("HG.Vlc", "更新单集画面尺寸失败", e);
        }
    }

    @Override public void resume() {
        if (closed || resumed) return;
        resumed = true;
        if (!ended) persisted = false;
        resumeChecks();
    }

    @Override public void pause() {
        resumed = false;
        timer.pause();
        if (player != null && player.isPlaying()) pausePlayer();
    }

    @Override public void toggle(boolean playing) {
        if (player == null || !resumed) return;
        if (playing) {
            pausePlayer();
        } else if (ended) {
            restart(currentUrl(), 0);
        } else {
            paused = false;
            if (!errorPending) player.play();
            resumeChecks();
        }
    }

    private void pausePlayer() {
        paused = true;
        timer.pause();
        player.pause();
    }

    private String currentUrl() {
        String url = session.urlOf(position());
        return url == null ? payload.optString("url", "") : url;
    }

    /** 换线保留位置，播完重看从零开始，两者都重新绑定媒体和事件代际。 */
    private void restart(String url, long offset) {
        try {
            player.stop();
            ended = paused = persisted = tLogged = false;
            startedAt = savedPosition = offset;
            lastMeta = "";
            playLine(url, host.rate());
        } catch (Throwable e) {
            closePlayer();
            host.error("init-throw", e.getClass().getSimpleName(), "重新播放失败：" + AiiHttp.describe(e));
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        surface.getHolder().removeCallback(surfaceCallback);
        closePlayer();
    }

    private void closePlayer() {
        timer.cancel();
        errorPending = false;
        paused = false;
        if (engine != null) {
            engine.releasePlayer(player);
            engine = null;
        }
        player = null;
    }

    @Override public void persist() {
        // 返回、退后台和销毁可能紧接着发生，主界面取走记录后不能再把它写回。
        if (closed || persisted) return;
        try {
            long elapsed = singlePosition(startedAt, savedPosition, player == null ? 0 : player.getTime());
            if (durationMs <= 0 && player != null) durationMs = player.getLength();
            VlcProgress.save(surface.getContext(), VlcProgress.record(list, position(), currentUrl(),
                    Math.max(0, elapsed), Math.max(0, durationMs), ended, host.errorText()));
            persisted = true;
        } catch (Throwable e) {
            // 静默落盘失败 = 用户进度悄悄丢，至少留一行日志能对着查。
            android.util.Log.d("AIIvideo", "[player] 进度落盘失败：" + e);
        }
    }

    private void onEvent(VlcEventGate.Binding binding, MediaPlayer mp, MediaPlayer.Event event) {
        if (closed || host.finishing() || mp != player || engine == null
                || !engine.events.matches(binding, mp, list.initialPosition, session.generation())) return;
        final int type = event.type;
        if (type == MediaPlayer.Event.LengthChanged) {
            long length = player.getLength();
            if (length <= 0) return;
            durationMs = length;
            if (startedAt > 0) {
                if (VlcProgress.shouldSeek(currentUrl(), startedAt, durationMs)) player.setTime(startedAt);
                startedAt = 0;
            }
        } else if (type == MediaPlayer.Event.TimeChanged) {
            long time = player.getTime();
            savedPosition = singlePosition(startedAt, savedPosition, time);
            // 纯音频没有 Vout，时钟实际前进后也应解除起播超时。
            if (timer.pending() && time > 0 && player.getVideoTracksCount() == 0) timer.cancel();
            if (time % 1000 < 400) {
                updateClock(time);
                describeTrack();
            }
        } else if (type == MediaPlayer.Event.Playing) {
            if (!resumed || paused) {
                pausePlayer();
                return;
            }
            if (!tLogged) {
                tLogged = true;
                long now = System.currentTimeMillis();
                android.util.Log.i("HG.Vlc", "起播：onCreate→播放 " + (now - tCreate)
                        + "ms（其中 play() 之后 " + (now - tPlay) + "ms）");
            }
            controls.setSpinnerVisible(false);
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
            describeTrack();
        } else if (type == MediaPlayer.Event.Buffering) {
            if (event.getBuffering() < 100f && !player.isPlaying()) controls.setSpinnerVisible(true);
            else controls.setSpinnerVisible(false);
        } else if (type == MediaPlayer.Event.Paused) {
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            host.bars(true);
        } else if (type == MediaPlayer.Event.EndReached) {
            engine.events.forget(mp);
            finishEpisode();
        } else if (type == MediaPlayer.Event.Vout) {
            if (timer.pending() && event.getVoutCount() > 0) {
                timer.cancel();
                android.util.Log.i("HG.Vlc", "视频输出就绪：play() 之后 " + (System.currentTimeMillis() - tPlay) + "ms");
            }
        } else if (type == MediaPlayer.Event.EncounteredError) {
            failLine(false);
        }
    }

    void finishEpisode() {
        if (closed || ended) return;
        timer.cancel();
        ended = true;
        persisted = false;
        controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
        host.bars(true);
        persist();
    }

    private String playbackFailureText() {
        return trace == null ? "播放中断，请重新获取地址。" : trace.message();
    }

    private void describeTrack() {
        try {
            if (player == null) return;
            IMedia.VideoTrack track = player.getCurrentVideoTrack();
            if (track == null) return;
            String codec = track.codec == null ? "" : track.codec.toUpperCase(Locale.US);
            String text = track.width + "×" + track.height
                    + (codec.length() > 0 ? " " + codec : "")
                    + " · " + (engine.hwDecode ? "硬解优先" : "软解");
            if (!text.equals(lastMeta)) { lastMeta = text; controls.setMeta(text); }
        } catch (Throwable ignored) {}
    }

    private void updateClock(long time) {
        if (durationMs <= 0) durationMs = player == null ? 0 : player.getLength();
        controls.setClock(fmt(time) + " / " + (durationMs > 0 ? fmt(durationMs) : "--:--"));
        if (durationMs > 0) {
            int progress = (int) Math.min(1000, time * 1000 / durationMs);
            if (!controls.seekBar.isPressed()) controls.seekBar.setProgress(progress);
        }
    }

}
