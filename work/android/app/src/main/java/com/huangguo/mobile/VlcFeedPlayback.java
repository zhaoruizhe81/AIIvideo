package com.huangguo.mobile;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import com.huangguo.mobile.VlcFeedPager.PageView;
import com.huangguo.mobile.VlcPageBridge.EpisodeResolution;
import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IVLCVout;

import static com.huangguo.mobile.VlcGestures.fmt;
import static com.huangguo.mobile.VlcPageBridge.resolutionError;

/** 一份列表对应一个实例。所有播放器、页面、桥回包和播放意图均在主线程交接。 */
class VlcFeedPlayback implements VlcPlayback, VlcFeedPager.Host {
    interface Host {
        float rate();
        void bars(boolean visible);
        void hideLater();
        void failure(String stage, String code, String message);
    }

    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final VlcFeedGate gate = new VlcFeedGate(ui);
    private final VlcPlaylist list;
    private final VlcPageBridge bridge;
    private final VlcRail rail;
    private final VlcControlsView controls;
    private final VlcSession session;
    private final JSONObject payload;
    private final VlcFeedRequests requests;
    private final VlcFeedWarmup warmup = new VlcFeedWarmup();
    private final int generation;
    final VlcFeedPager pager;
    private VlcMediaEngine engine;
    private boolean destroyed, activated, offlinePersisted, moreFailed;
    private long durationMs, snappedAt;
    private int curPos;
    private int failedWarm = -1;
    private int railPos = -1;
    private long lastNetworkCheck = -1;
    private boolean canWarm;
    private boolean frameLogged;

    // 槽位跟随媒体移动。隐藏条目和跨页吸附都可能让相邻可见页的原下标同奇偶。
    private final class Slot {
        MediaPlayer mp;
        int pos = -1;
        String id, source;
        int episode;
        VlcEventGate.Binding binding;
        PageView page;
        Object token;
        Surface surface;
        long pendingResume;
        boolean warming, promoted;
        final Runnable expire = () -> {
            if (warming && this != active) warmError(this);
            else if (this == active && promoted && valid() && !ready() && gate.active() && pager.settledAt(pos)) {
                // 提升时流还在起播，仍未出帧才允许冷开一次。
                String url = session.playingUrlOf(mp);
                if (url != null && attached()) load(this, pos, url, false);
            }
        };

        boolean valid() {
            return live() && binding != null && engine.events.matches(binding, mp, pos, generation)
                    && id.equals(list.pageVideoId(pos)) && source.equals(list.pageSource(pos))
                    && episode == list.pageEpisode(pos);
        }

        boolean attached() {
            return page != null && page == pager.pageAt(pos) && token == page.token && page.surfaceReady
                    && surface != null && surface.isValid() && mp.getVLCVout().areViewsAttached();
        }

        boolean ready() { return valid() && attached() && binding.hasFrame(token); }

        boolean attach(PageView view) {
            if (!valid() || view == null || !view.surfaceReady || view.pos != pos || pager.pageAt(pos) != view) return false;
            if (attached()) return true;
            detach();
            SurfaceTexture texture = view.texture.getSurfaceTexture();
            if (texture == null) return false;
            try {
                // setVideoView(TextureView) 会替换页面的 SurfaceTextureListener，首帧和销毁通知都会丢。
                surface = new Surface(texture);
                page = view;
                token = view.token;
                binding.attach(token, texture.getTimestamp());
                IVLCVout output = mp.getVLCVout();
                output.setVideoSurface(surface, null);
                output.attachViews();
                resizeOutput();
                return true;
            } catch (RuntimeException error) {
                Log.w("HG.Vlc", "feed-attach-failed page=" + pos);
                detach();
                return false;
            }
        }

        void resizeOutput() {
            if (page == null || page.getWidth() <= 0 || page.getHeight() <= 0) return;
            mp.getVLCVout().setWindowSize(page.getWidth(), page.getHeight());
            mp.updateVideoSurfaces();
        }

        void detach() {
            if (page != null && token == page.token) page.poster.setVisibility(View.VISIBLE);
            page = null;
            token = null;
            if (surface == null) return;
            try { mp.getVLCVout().detachViews(); }
            catch (RuntimeException error) { Log.w("HG.Vlc", "feed-detach-failed page=" + pos); }
            surface.release();
            surface = null;
        }

        void silence() {
            if (mp == null) return;
            mp.setVolume(0);
            if (mp.isPlaying()) mp.pause();
        }

        void stop() {
            if (this == active) {
                gate.cancelFrameTimeout();
                active = null;
            }
            ui.removeCallbacks(expire);
            warming = promoted = false;
            if (mp != null && pos >= 0) {
                engine.events.forget(mp);
                session.clearPlayingUrl(mp);
                binding = null;
                mp.setVolume(0);
                try { mp.stop(); }
                catch (RuntimeException error) { Log.w("HG.Vlc", "feed-stop-failed page=" + pos); }
            }
            detach();
            pos = -1;
        }
    }

    private final Slot first = new Slot(), second = new Slot();
    private Slot active;
    private Slot spare() { return active == first ? second : first; }
    private Slot slotAt(int pos) { return first.pos == pos ? first : second.pos == pos ? second : null; }
    private boolean live() { return !destroyed && generation == session.generation(); }

    VlcFeedPlayback(Context context, VlcPlaylist list, JSONObject payload, VlcSession session,
                    VlcPageBridge bridge, VlcRail rail, VlcControlsView controls, Host host) {
        this.host = host;
        this.session = session;
        this.list = list;
        this.payload = payload;
        this.bridge = bridge;
        this.rail = rail;
        this.controls = controls;
        generation = session.generation();
        requests = new VlcFeedRequests(session, list, ui::post, bridge::resolveViaJs, this::onResolved);
        curPos = list.initialPosition;
        pager = new VlcFeedPager(context, list, this);
        if (!list.feedListMode) return;
        if (payload.optBoolean("previewPaused")) gate.pauseManually();
        JSONArray hidden = payload.optJSONArray("hidden");
        if (hidden != null) {
            for (int i = 0; i < hidden.length(); i++) {
                if (hidden.opt(i) instanceof String) pager.setHidden(hidden.optString(i), true);
            }
            if (pager.hidden(curPos)) curPos = pager.skipTarget(curPos, 1);
            pager.refreshVisible(curPos);
        }
    }

    @Override public void start(VlcMediaEngine engine) {
        this.engine = engine;
        if (pager.settledAt(curPos)) settled(curPos);
        else pager.scheduleSnap();
    }

    @Override public int position() { return curPos; }
    @Override public long duration() { return durationMs; }
    @Override public MediaPlayer current() {
        return active != null && active.pos == curPos && active.valid() ? active.mp : null;
    }
    @Override public RelayTrace currentTrace() { return engine == null ? null : engine.trace(current()); }
    boolean previewPaused() { return gate.pausedManually(); }
    long previewPosition() {
        if (session.isFinished(curPos)) return 0;
        MediaPlayer mp = current();
        if (mp == null || active.pendingResume > 0) return resumeOf(curPos);
        long time = mp.getTime();
        return time > 0 ? time : resumeOf(curPos);
    }

    void setHidden(String id, boolean hide) {
        if (!live() || !list.feedListMode || id == null || id.isEmpty()) return;
        pager.setHidden(id, hide);
        if (!hide) return;
        if (pager.hidden(curPos)) {
            gate.cancelMore();
            stopSpeculation();
            if (active != null) active.silence();
            return; // 菜单紧接着调用 skipPreview，方向由菜单指定。
        }
        pager.refreshVisible(curPos);
    }

    void skipPreview(int direction) {
        if (!live() || !list.feedListMode) return;
        int target = pager.skipTarget(curPos, direction);
        if (pager.hidden(curPos)) {
            if (target < 0) {
                gate.pauseManually();
                controls.showHint("没有其他作品了");
            }
            pager.refreshVisible(target);
        } else if (target >= 0) pager.goTo(target);
    }

    @Override public void toggle(boolean wasPlaying) {
        if (!live()) return;
        if (wasPlaying) {
            gate.pauseManually();
            stopSpeculation();
            if (active != null) active.silence();
        } else {
            gate.playManually(() -> {
                if (session.hasFailed(curPos)) retry(curPos);
                else if (current() != null) resumeCurrent();
                else if (!session.isResolving(curPos)) startCurrentPage();
            });
        }
    }

    @Override public void moving() {
        gate.cancelMore();
        ui.removeCallbacks(checkWarmup);
    }

    @Override public void settled(int pos) {
        if (!live() || engine == null || pos < 0 || pos >= list.pageCount() || pager.hidden(pos)) return;
        if (activated && pos == curPos) {
            if (active != null) {
                if (active.ready()) present(active);
                else resumeCurrent();
            }
            else if (session.hasFailed(pos) && list.feedListMode && pager.pageAt(pos) != null) showRetry(pager.pageAt(pos));
            else if (session.isFinished(pos)) showEnd();
            else if (gate.pausedManually()) showPaused();
            else if (!session.hasFailed(pos) && !session.isResolving(pos) && gate.active()) startCurrentPage();
            return;
        }
        if (activated) {
            if (OfflinePlayback.isUrl(session.urlOf(curPos))) persist();
            gate.changePage();
        }
        // 在改变页码、等待新地址之前撤销旧播放权，即便新旧页共用同一解码器。
        if (active != null) {
            session.progress(curPos, previewPosition());
            active.silence();
            if (!active.ready()) active.stop();
            active = null;
        }
        for (Slot slot : new Slot[]{first, second}) {
            if (slot.pos != pos && slot.warming) slot.stop();
        }
        requests.retain(pos);
        activated = true;
        curPos = pos;
        snappedAt = SystemClock.elapsedRealtime();
        frameLogged = false;
        durationMs = 0;
        failedWarm = -1;
        warmup.reset();
        session.clearFailed(pos);
        updateEpisodeUi();
        Log.i("HG.Vlc", "feed-snap page=" + pos);
        if (gate.pausedManually()) showPaused();
        gate.whenActive(this::startCurrentPage);
        bindRail();
    }

    private void bindRail() {
        if (activated && list.feedListMode && gate.foreground() && railPos != curPos) {
            railPos = curPos;
            PageView page = pager.pageAt(curPos);
            if (page != null && page.image.getDrawable() == null) cover(page);
            rail.bind(list.pageVideoId(curPos));
        }
    }

    @Override public void cover(PageView page) {
        if (live() && rail != null && gate.foreground() && (page.pos == curPos || networkAllowsWarmup())) {
            rail.cover(list.pageVideoId(page.pos), page.image);
        }
    }

    @Override public void available(PageView page) {
        if (!live() || engine == null) return;
        if (page.pos != curPos) {
            maybeWarm();
            return;
        }
        if (!activated || !pager.settledAt(curPos)) return;
        if (session.hasFailed(curPos)) {
            if (OfflinePlayback.isUrl(session.urlOf(curPos))) showOfflineError(page, OfflinePlayback.FAILED);
            else if (list.feedListMode) showRetry(page);
        } else if (session.isFinished(curPos)) showEnd();
        else if (gate.pausedManually()) showPaused();
        else if (current() != null) {
            if (!active.attached() && gate.active()) resumeCurrent();
        } else if (gate.active() && !session.isResolving(curPos)) startCurrentPage();
    }

    @Override public void resized(PageView page) {
        Slot slot = slotAt(page.pos);
        if (slot != null && slot.page == page) slot.resizeOutput();
    }

    @Override public void detached(PageView page) {
        Slot slot = slotAt(page.pos);
        if (slot == null || slot.page != page) return;
        if (slot != active) slot.stop();
        else {
            slot.silence();
            slot.detach();
        }
    }

    @Override public void resize() {
        if (active != null) active.resizeOutput();
    }

    @Override public void pause() {
        if (!live()) return;
        Runnable restore = null;
        if (current() != null && !session.isFinished(curPos)) restore = this::resumeCurrent;
        else if (session.isResolving(curPos)) restore = this::startCurrentPage;
        gate.pause(restore);
        stopSpeculation();
        requests.retain(-1);
        if (active != null) active.silence();
    }

    @Override public void resume() {
        if (!live()) return;
        lastNetworkCheck = -1;
        if (!session.isFinished(curPos)) offlinePersisted = false;
        gate.resume();
        bindRail();
        if (activated && session.isFinished(curPos)) showEnd();
    }

    private void resumeCurrent() {
        if (!gate.active() || current() == null || !active.attach(pager.pageAt(curPos))) return;
        active.mp.setVolume(0);
        if (!active.mp.isPlaying()) active.mp.play();
        if (active.ready()) present(active);
        else watchFrame(active);
    }

    private void watchFrame(Slot slot) {
        VlcEventGate.Binding expected = slot.binding;
        gate.awaitFrame(15000, () -> {
            if (active != slot || expected != slot.binding || !slot.valid() || slot.ready()) return;
            if (!pager.settledAt(slot.pos)) return;
            Log.w("HG.Vlc", "feed-frame-timeout page=" + slot.pos);
            tryNextAlt();
        });
    }

    private void startCurrentPage() {
        if (!live() || !gate.active() || curPos < 0 || pager.hidden(curPos)) return;
        if (activated && !pager.settledAt(curPos)) return;
        PageView page = pager.pageAt(curPos);
        if (page != null) page.clearMessage();
        Slot existing = slotAt(curPos);
        // TTL 只约束新开流。正在播放或已暂停的同一份媒体无需重新取址。
        String url = existing != null && existing.valid() && existing.attached()
                ? session.playingUrlOf(existing.mp) : session.reusableUrl(curPos);
        if (url == null) {
            // 桥返回前还不知道是否命中本地下载。等取址完成再决定要不要请求目录。
            resolvePage(curPos);
            return;
        }
        session.beginPlayback(curPos);
        offlinePersisted = false;
        playPage(curPos, url);
        if (OfflinePlayback.isUrl(url)) return;
        persist();
        maybeRequestMoreFeed();
    }

    void playPage(int pos, String url) {
        if (!live() || !gate.active() || pos != curPos || !pager.settledAt(pos)) return;
        PageView page = pager.pageAt(pos);
        if (page == null || !page.surfaceReady) return;
        Slot slot = slotAt(pos);
        if (slot != null && slot.valid() && slot.attached() && url.equals(session.playingUrlOf(slot.mp))) {
            ui.removeCallbacks(slot.expire);
            slot.promoted = slot.warming || slot.ready();
            boolean inFlight = slot.warming;
            slot.warming = false;
            active = slot;
            try {
                durationMs = Math.max(0, slot.mp.getLength());
                slot.mp.setRate(host.rate());
                if (!inFlight && !slot.mp.isPlaying()) slot.mp.play();
                if (slot.ready()) present(slot);
                else {
                    page.spin.setVisibility(View.VISIBLE);
                    ui.postDelayed(slot.expire, 6000);
                }
                controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
                host.bars(false);
                Log.d("HG.Vlc", "feed-promote page=" + pos + " pending=" + inFlight);
                return;
            } catch (RuntimeException error) {
                slot.stop();
            }
        }
        if (slot == null) {
            if (!networkAllowsWarmup()) {
                stopSpeculation();
                slot = first;
            } else slot = first.pos < 0 ? first : second;
        }
        page.poster.setVisibility(View.VISIBLE);
        page.spin.setVisibility(View.VISIBLE);
        host.bars(false);
        load(slot, pos, url, false);
    }

    private void load(Slot slot, int pos, String url, boolean warm) {
        slot.stop();
        if (slot.mp == null) slot.mp = engine.newPlayer();
        slot.pos = pos;
        slot.id = list.pageVideoId(pos);
        slot.source = list.pageSource(pos);
        slot.episode = list.pageEpisode(pos);
        slot.warming = warm;
        slot.pendingResume = resumeOf(pos);
        if (!warm) active = slot;
        try {
            Media media = engine.media(slot.mp, url);
            if (media == null) {
                if (warm) warmError(slot);
                else offlineError(OfflinePlayback.MISSING);
                return;
            }
            slot.binding = engine.bind(slot.mp, media, pos, generation,
                    (binding, mp, event) -> onEvent(slot, binding, event));
            session.setPlayingUrl(slot.mp, url);
            slot.mp.setVolume(0);
            if (!slot.attach(pager.pageAt(pos))) {
                if (warm) warmError(slot);
                else {
                    slot.stop();
                    session.markFailed(pos);
                    PageView page = pager.pageAt(pos);
                    if (page != null) showRetry(page);
                }
                return;
            }
            slot.mp.play();
            slot.mp.setRate(warm ? 1f : host.rate());
            if (warm) ui.postDelayed(slot.expire, 6000);
            else watchFrame(slot);
            Log.d("HG.Vlc", "feed-load page=" + pos + " warm=" + warm);
        } catch (RuntimeException error) {
            if (warm) warmError(slot);
            else tryNextAlt();
        }
    }

    @Override public void updated(PageView page) {
        Slot slot = slotAt(page.pos);
        if (slot == null || slot.page != page || !slot.valid() || slot.token != page.token
                || slot.binding.hasFrame(page.token)) return;
        SurfaceTexture texture = page.texture.getSurfaceTexture();
        if (texture == null || !slot.attached() || !slot.binding.update(page.token, texture.getTimestamp())) return;
        if (slot == active) present(slot);
        else if (slot.warming) {
            ui.removeCallbacks(slot.expire);
            slot.warming = false;
            slot.silence();
            Log.d("HG.Vlc", "feed-warm-frame page=" + slot.pos);
        }
    }

    /** 已预热的纹理到吸附时才展示。Playing、Vout 和超时均无权单独撤封面或开声。 */
    private void present(Slot slot) {
        if (slot != active || slot.pos != curPos || !gate.active() || !pager.settledAt(curPos)
                || pager.hidden(curPos) || !slot.ready()) return;
        ui.removeCallbacks(slot.expire);
        gate.cancelFrameTimeout();
        slot.page.poster.setVisibility(View.GONE);
        slot.page.spin.setVisibility(View.GONE);
        slot.page.clearMessage();
        controls.setSpinnerVisible(false);
        slot.mp.setVolume(100);
        if (!frameLogged) {
            frameLogged = true;
            Log.i("HG.Vlc", "feed-frame page=" + curPos + " ms=" + (SystemClock.elapsedRealtime() - snappedAt)
                    + " promoted=" + slot.promoted);
        }
        ui.removeCallbacks(checkWarmup);
        if (!payload.optBoolean("dataSaver") && !OfflinePlayback.isUrl(session.urlOf(curPos))) {
            ui.postDelayed(checkWarmup, 500);
        }
    }

    private void onEvent(Slot slot, VlcEventGate.Binding binding, MediaPlayer.Event event) {
        if (binding != slot.binding || !slot.valid()) return;
        int type = event.type;
        MediaPlayer mp = slot.mp;
        if (type == MediaPlayer.Event.Playing && (!gate.active() || !slot.attached()
                || (slot != active && !slot.warming))) {
            slot.silence();
            return;
        }
        if (type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) {
            binding.outputReady();
            if (slot == active) Log.d("HG.Vlc", "feed-vout page=" + slot.pos + " ms="
                    + (SystemClock.elapsedRealtime() - snappedAt));
            return;
        }
        if (type == MediaPlayer.Event.LengthChanged || type == MediaPlayer.Event.TimeChanged) {
            long length = mp.getLength();
            if (slot == active && length > 0) durationMs = length;
            if (slot.pendingResume > 0 && length > 0) {
                if (slot.pendingResume < length) mp.setTime(slot.pendingResume);
                slot.pendingResume = 0;
                return;
            }
        }
        if (slot != active || slot.pos != curPos) {
            if (type == MediaPlayer.Event.EncounteredError || type == MediaPlayer.Event.EndReached) warmError(slot);
            else if (type == MediaPlayer.Event.Playing) mp.setVolume(0);
            return;
        }
        if (type == MediaPlayer.Event.EndReached) {
            session.finished(curPos);
            offlinePersisted = false;
            persist();
            slot.stop();
            ui.removeCallbacks(checkWarmup);
            advanceAfterEnd();
        } else if (type == MediaPlayer.Event.EncounteredError) {
            slot.silence();
            stopSpeculation();
            if (gate.active()) tryNextAlt();
            else {
                slot.stop();
                gate.whenActive(this::startCurrentPage);
            }
        } else if (type == MediaPlayer.Event.Buffering) {
            boolean buffering = event.getBuffering() < 100f;
            if (buffering) stopSpeculation();
            warmup.buffering(buffering);
        } else if (type == MediaPlayer.Event.TimeChanged && gate.active()) {
            long time = Math.max(0, mp.getTime());
            if (slot.pendingResume == 0) session.progress(curPos, time);
            if (slot.ready()) warmup.progress(SystemClock.elapsedRealtime(), time);
            controls.setClock(fmt(time) + " / " + (durationMs > 0 ? fmt(durationMs) : "--:--"));
            if (durationMs > 0 && !controls.seekBar.isPressed()) {
                controls.seekBar.setProgress((int) Math.min(1000, time * 1000 / durationMs));
            }
        } else if (type == MediaPlayer.Event.Playing) {
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
            if (!slot.ready()) mp.setVolume(0);
            else present(slot);
            host.hideLater();
        } else if (type == MediaPlayer.Event.Paused && !mp.isPlaying()) {
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            if (gate.foreground()) host.bars(true);
        }
    }

    private void resolvePage(int pos) {
        PageView page = pager.pageAt(pos);
        if (page != null) {
            page.spin.setVisibility(View.VISIBLE);
            page.clearMessage();
        }
        requestEpisode(pos, false);
    }

    void requestEpisode(int pos, boolean prefetch) { requests.request(pos, prefetch); }

    void onResolved(int pos, boolean prefetch, EpisodeResolution result) {
        if (!live() || pager.hidden(pos)) return;
        if (result != null && !result.url.isEmpty() && session.accept(pos, result.url, result.alts, result.at)) {
            if (pos == curPos) {
                Log.d("HG.Vlc", "feed-address page=" + pos + " ms=" + (SystemClock.elapsedRealtime() - snappedAt));
                gate.whenActive(this::startCurrentPage);
            } else maybeWarm();
            return;
        }
        if (prefetch && pos != curPos) return;
        session.markFailed(pos);
        if (pos != curPos) return;
        if (list.feedListMode) {
            // 末条地址坏了仍可向上滑到下一页，点选的作品则留在原地供重试。
            maybeRequestMoreFeed();
            skipDeadFeedItem(pos);
        } else {
            PageView page = pager.pageAt(pos);
            if (page != null) page.message(resolutionError(list.pageEpisode(pos), result), () -> retry(pos));
        }
    }

    private void skipDeadFeedItem(int pos) {
        PageView page = pager.pageAt(pos);
        if (page != null) showRetry(page);
        int next = pager.neighbor(pos, 1);
        if (gate.active() && pager.settledAt(pos)
                && session.maySkip(pos, list.initialPosition, pager.neighbor(pos, -1), next)) {
            pager.goTo(next);
        }
    }

    private void showRetry(PageView page) {
        int pos = page.pos;
        controls.setSpinnerVisible(false);
        page.poster.setVisibility(View.VISIBLE);
        page.message("这一条播放失败，点此重试", () -> retry(pos));
    }

    private void retry(int pos) {
        if (!live() || !gate.active() || curPos != pos || !session.hasFailed(pos)
                || session.isResolving(pos) || (activated && !pager.settledAt(pos))) return;
        session.clearFailed(pos);
        if (OfflinePlayback.isUrl(session.urlOf(pos))) startCurrentPage();
        else {
            forgetEpisode(pos);
            resolvePage(pos);
        }
    }

    private void showPaused() {
        PageView page = pager.pageAt(curPos);
        controls.setSpinnerVisible(false);
        controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
        host.bars(true);
        if (page != null) page.message("点按继续播放", () -> {
            if (live() && gate.pausedManually() && pager.settledAt(page.pos) && page.pos == curPos) toggle(false);
        });
    }

    private void maybeRequestMoreFeed() {
        if (!live() || !gate.active() || !list.moreAvailable() || moreFailed
                || OfflinePlayback.isUrl(session.urlOf(curPos))) return;
        int last = curPos;
        for (int n = 0; n <= 3; n++) {
            last = pager.neighbor(last, 1);
            if (last < 0) {
                // 隐藏项不计入可刷库存。桥仍根据原列表长度生成 fromIndex。
                requestMore(Math.max(curPos, list.pageCount() - 4));
                return;
            }
        }
    }

    void requestMore(int pos) { bridge.requestMore(list, pos, this::moreResult); }

    void moreResult(int start, int added) {
        if (!live()) return;
        moreFailed = added < 0;
        if (added > 0) {
            pager.itemsInserted(start, added);
            updateEpisodeUi();
            maybeWarm();
        }
        boolean advance = gate.takeMore(curPos, session.isFinished(curPos), pager.settledAt(curPos));
        if (advance && added > 0) advanceAfterEnd();
        else if (session.isFinished(curPos) && gate.foreground()) showEnd();
    }

    void advanceAfterEnd() {
        if (!live() || !gate.active() || !session.isFinished(curPos) || !pager.settledAt(curPos)) return;
        int next = pager.neighbor(curPos, 1);
        if (next >= 0) {
            pager.goTo(next);
            return;
        }
        if (list.moreAvailable() && !moreFailed && !OfflinePlayback.isUrl(session.urlOf(curPos))) {
            gate.awaitMore(curPos);
            maybeRequestMoreFeed();
        }
        showEnd();
    }

    private void showEnd() {
        controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
        controls.setSpinnerVisible(false);
        if (host != null) host.bars(true);
        int pos = curPos;
        PageView page = pager.pageAt(pos);
        if (page == null || !list.feedListMode) return;
        if (gate.waitingFor(pos)) {
            page.clearMessage();
            page.spin.setVisibility(View.VISIBLE);
            return;
        }
        boolean tail = pager.neighbor(pos, 1) < 0;
        boolean canRetry = tail && list.moreAvailable() && moreFailed && !OfflinePlayback.isUrl(session.urlOf(pos));
        String message = canRetry ? "加载失败，点按重试" : tail && !list.moreAvailable()
                ? "已到最后一部，点按重播" : "播放结束，点按重播";
        page.message(message, () -> {
            if (!live() || !gate.active() || !pager.settledAt(pos) || curPos != pos || !session.isFinished(pos)) return;
            if (canRetry && moreFailed) {
                moreFailed = false;
                advanceAfterEnd();
            } else toggle(false);
        });
    }

    private final Runnable checkWarmup = new Runnable() {
        @Override public void run() {
            if (!live() || !gate.active() || active == null || !active.ready() || !pager.settledAt(curPos)) return;
            maybeWarm();
            ui.postDelayed(this, 500);
        }
    };

    private boolean networkAllowsWarmup() {
        if (payload.optBoolean("dataSaver") || OfflinePlayback.isUrl(session.urlOf(curPos))) return false;
        long now = SystemClock.elapsedRealtime();
        if (lastNetworkCheck >= 0 && now - lastNetworkCheck < 1000) return canWarm;
        lastNetworkCheck = now;
        canWarm = checkNetwork();
        return canWarm;
    }

    private boolean checkNetwork() {
        Context context = pager.getContext();
        ActivityManager memory = context.getSystemService(ActivityManager.class);
        ConnectivityManager network = context.getSystemService(ConnectivityManager.class);
        if (memory == null || network == null || memory.isLowRamDevice()) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        memory.getMemoryInfo(info);
        NetworkCapabilities caps = network.getNetworkCapabilities(network.getActiveNetwork());
        return caps != null && VlcFeedWarmup.allowed(payload.optBoolean("dataSaver"), info.lowMemory,
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), OfflinePlayback.isUrl(session.urlOf(curPos)));
    }

    private void maybeWarm() {
        if (!live() || !gate.active() || active == null || !active.ready() || !pager.settledAt(curPos)) return;
        long now = SystemClock.elapsedRealtime();
        if (warmup.stalled(now) || !networkAllowsWarmup()) {
            stopSpeculation();
            return;
        }
        Slot other = spare();
        if (!warmup.ready(now)) {
            if (other.warming) other.stop();
            return;
        }
        int target = pager.neighbor(curPos, pager.direction());
        if (target < 0 || session.hasFailed(target) || target == failedWarm) return;
        if (other.pos == target && other.valid() && other.attached()
                && session.playingUrlOf(other.mp).equals(session.urlOf(target))) return;
        String url = session.reusableUrl(target);
        if (url == null) {
            if (warmup.beginAddress(target)) requestEpisode(target, true);
            return;
        }
        PageView page = pager.pageAt(target);
        if (page == null || !page.surfaceReady || OfflinePlayback.isUrl(url)) return;
        load(other, target, url, true);
    }

    private void stopSpeculation() {
        warmup.reset();
        requests.retain(curPos);
        if (first != active) first.stop();
        if (second != active) second.stop();
    }

    private void warmError(Slot slot) {
        failedWarm = slot.pos;
        Log.d("HG.Vlc", "feed-warm-failed page=" + slot.pos);
        slot.stop();
    }

    private long resumeOf(int pos) {
        return session.resume(pos, pos == list.initialPosition ? Math.max(0, payload.optLong("start")) : 0);
    }

    private void updateEpisodeUi() {
        if (list.feedListMode) {
            controls.setTitle(list.pageTitle(curPos));
            controls.setPreview(list.pageTitle(curPos), list.pageEpisodeCount(curPos));
            controls.setMeta("");
        } else {
            controls.setTitle(payload.optString("title", "播放中") + " · 第 " + list.pageEpisode(curPos) + " 集");
            controls.setMeta((curPos + 1) + "/" + list.pageCount());
        }
    }

    @Override public void persist() {
        try {
            MediaPlayer mp = current();
            if (mp == null) return;
            String url = session.urlOf(curPos);
            boolean offline = OfflinePlayback.isUrl(url);
            if (offline && offlinePersisted) return;
            long duration = mp.getLength();
            if (offline && duration <= 0) duration = durationMs;
            VlcProgress.save(pager.getContext(), VlcProgress.feedRecord(list, session, curPos,
                    url == null ? "" : url, previewPosition(), duration));
            if (offline) offlinePersisted = true;
        } catch (Exception error) {
            Log.w("HG.Vlc", "feed-persist-failed page=" + curPos);
        }
    }

    @Override public void close() {
        if (destroyed) return;
        destroyed = true;
        gate.changePage();
        requests.close();
        pager.close();
        ui.removeCallbacksAndMessages(null);
        if (engine != null) {
            for (Slot slot : new Slot[]{first, second}) {
                engine.releasePlayer(slot.mp);
                if (slot.surface != null) slot.surface.release();
            }
        }
        active = null;
        session.forgetPlayers();
    }

    private void forgetEpisode(int pos) {
        bridge.forgetEpisode(list.pageVideoId(pos), list.pageEpisode(pos));
    }

    private void offlineError(String message) {
        if (active != null) active.stop();
        session.markFailed(curPos);
        controls.setSpinnerVisible(false);
        PageView page = pager.pageAt(curPos);
        if (page != null) showOfflineError(page, message);
        host.failure("offline-error", "LocalMedia", message);
    }

    private void showOfflineError(PageView page, String message) {
        int pos = page.pos;
        page.message("第 " + list.pageEpisode(pos) + " 集 · " + message, () -> retry(pos));
    }

    private void tryNextAlt() {
        if (active == null || active.pos != curPos || session.isResolving(curPos) || !session.hasUrl(curPos)) return;
        if (active.pendingResume == 0) session.progress(curPos, active.mp.getTime());
        if (OfflinePlayback.isUrl(session.urlOf(curPos))) {
            persist();
            offlineError(OfflinePlayback.FAILED);
            return;
        }
        RelayTrace trace = currentTrace();
        String message = trace == null ? "播放中断，请重新获取地址。" : trace.message();
        active.stop();
        forgetEpisode(curPos);
        String next = session.failOver(curPos);
        if (next != null) {
            Log.d("HG.Vlc", "feed-retry page=" + curPos + " attempt=" + session.altCursor(curPos));
            playPage(curPos, next);
        } else if (session.requestRefresh(curPos)) resolvePage(curPos);
        else {
            int pos = curPos;
            session.markFailed(pos);
            if (list.feedListMode) skipDeadFeedItem(pos);
            else {
                PageView page = pager.pageAt(pos);
                if (page != null) page.message("第 " + list.pageEpisode(pos) + " 集" + message, () -> retry(pos));
            }
            host.failure(list.feedListMode ? "feedlist-error" : "alts-exhausted", "EncounteredError", message);
        }
    }
}
