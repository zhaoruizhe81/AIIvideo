package com.huangguo.mobile;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import com.huangguo.mobile.VlcFeedPager.PageView;
import com.huangguo.mobile.VlcPageBridge.EpisodeResolution;
import org.json.JSONObject;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;
import java.util.Locale;

import static com.huangguo.mobile.VlcGestures.fmt;
import static com.huangguo.mobile.VlcPageBridge.resolutionError;
import static com.huangguo.mobile.VlcPlayerActivity.abi;

/** 按页调度两个播放槽位。一个实例只服务一份列表，关闭后不再接收异步结果。 */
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
    final VlcFeedPager pager;
    private VlcMediaEngine engine;
    private boolean destroyed;
    private boolean offlinePersisted;
    private long durationMs;
    private int curPos;
    private MediaPlayer playerA, playerB;
    private int pageA = -1, pageB = -1;
    private MediaPlayer activeFeedPlayer;
    private final java.util.IdentityHashMap<MediaPlayer, android.view.TextureView> attachedTo =
            new java.util.IdentityHashMap<MediaPlayer, android.view.TextureView>();
    /** warmPos/warmUrl 是「已就绪」的账，warmingPos 是「正在等第一帧」。
     * 只有 Vout 事件真的来了才算就绪：没就绪就滑过去，仍然走完整重开，
     * 不能让 playPage 误以为手上有一条暖着的流。
     */

    private int warmPos = -1;
    private String warmUrl = "";
    private int warmingPos = -1;
    /** 防抖：等当前这一页的硬解实例建好再去抢第二份，见 prewarmNeighbor。 */
    private int prewarmPending = -1;
    /**
     * play() 之后欠着没落的续播点。play() 一回来 demuxer 还没建，setTime 会被
     * 直接丢掉 —— 等 LengthChanged 事件到了再落，和单集模式 startedAt 一套机制。
     */
    private long pendingResume;
    private final Runnable prewarmRunnable = new Runnable() {
        @Override public void run() {
            int pos = prewarmPending;
            prewarmPending = -1;
            if (pos >= 0) prewarmNeighborNow(pos);
        }
    };

    VlcFeedPlayback(Context context, VlcPlaylist list, JSONObject payload, VlcSession session,
                    VlcPageBridge bridge, VlcRail rail, VlcControlsView controls, Host host) {
        this.host = host;
        this.session = session;
        this.list = list;
        this.payload = payload;
        this.bridge = bridge;
        this.rail = rail;
        this.controls = controls;
        curPos = list.initialPosition;
        pager = new VlcFeedPager(context, list, this);
    }

    @Override public void start(VlcMediaEngine engine) {
        this.engine = engine;
        playerA = engine.newPlayer();
        playerB = engine.newPlayer();
        PageView initial = pager.pageAt(curPos);
        if (initial != null && initial.texture.isAvailable()) activate(curPos);
    }

    @Override public int position() { return curPos; }
    @Override public long duration() { return durationMs; }
    @Override public MediaPlayer current() { return activeFeedPlayer == playerFor(curPos) ? activeFeedPlayer : null; }
    @Override public RelayTrace currentTrace() { return engine == null ? null : engine.trace(playerFor(curPos)); }

    @Override public void toggle(boolean wasPlaying) {
        MediaPlayer mp = current();
        if (mp == null) return;
        if (wasPlaying) {
            gate.pauseManually();
            silence(mp);
        } else {
            gate.playManually(() -> {
                if (session.isFinished(curPos)) startCurrentPage();
                else if (!session.isResolving(curPos) && !session.hasFailed(curPos)) resumeCurrent();
            });
        }
    }

    @Override public void settled(int pos) {
        if (playerB == null) return;
        if (pos != curPos) activate(pos);
        else prewarmNeighbor(pos);
    }

    @Override public void available(PageView page) {
        if (destroyed || page.pos != curPos || playerB == null) return;
        if (session.hasFailed(curPos) && OfflinePlayback.isUrl(session.urlOf(curPos))) {
            showOfflineError(page, OfflinePlayback.FAILED);
        } else if (list.feedListMode && session.hasFailed(curPos)) showRetry(page);
        else if (activeFeedPlayer == null) activate(curPos);
        else attachVout(curPos, true);
    }

    @Override public void resized(PageView page) {
        if (page.pos != curPos) return;
        detached(page);
        available(page);
    }

    @Override public void detached(PageView page) {
        MediaPlayer mp = playerFor(page.pos);
        if (mp == null || attachedTo.get(mp) != page.texture) return;
        try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
        attachedTo.remove(mp);
    }

    @Override public void resize() {
        PageView page = pager.pageAt(curPos);
        if (page != null) setWindowSizeFor(playerFor(curPos), page.getWidth(), page.getHeight());
    }

    /** 窗口尺寸改完必须 updateVideoSurfaces，否则 vout 还按旧尺寸铺画面。 */
    private void setWindowSizeFor(MediaPlayer mp, int width, int height) {
        if (mp == null || width <= 0 || height <= 0) return;
        try {
            IVLCVout vout = mp.getVLCVout();
            if (vout == null) return;
            vout.setWindowSize(width, height);
            mp.updateVideoSurfaces();
        } catch (Throwable ignored) {}
    }

    private void resumeCurrent() {
        final MediaPlayer mp = current();
        if (mp == null || !gate.active()) return;
        // surface 还在的话这一下就够；不在了就等 onSurfaceTextureAvailable 那边补挂。
        attachVout(curPos, true);
        gate.awaitFrame(600, this::unmute);
        try { mp.setVolume(0); } catch (Throwable ignored) {}
        try { if (!mp.isPlaying()) mp.play(); } catch (Throwable ignored) {}
        // 刚回到前台时 View 可能还没量好（窗口尺寸是 0），等布局落定再挂一次。
        ui.postDelayed(new Runnable() {
            @Override public void run() { if (gate.active() && mp == current()) attachVout(curPos, true); }
        }, 150);
    }

    private static void silence(MediaPlayer mp) {
        if (mp == null) return;
        try { mp.setVolume(0); } catch (Throwable ignored) {}
        try { if (mp.isPlaying()) mp.pause(); } catch (Throwable ignored) {}
    }

    /** 起播请求可能已提交但还没有 Playing 回调。手动暂停和播完的页都不自动恢复。 */
    @Override public void pause() {
        MediaPlayer mp = current();
        boolean restore = mp != null && session.playingUrlOf(mp) != null && !session.isFinished(curPos);
        gate.pause(restore ? this::resumeCurrent : null);
        ui.removeCallbacks(prewarmRunnable);
        prewarmPending = -1;
        silence(playerA);
        silence(playerB);
    }

    @Override public void resume() {
        if (destroyed) return;
        if (!session.isFinished(curPos)) offlinePersisted = false;
        gate.resume();
    }

    private void onEvent(VlcEventGate.Binding binding, MediaPlayer mp, MediaPlayer.Event event) {
        if (destroyed) return;
        VlcEventGate.Route route = engine.events.feedRoute(binding, mp, pageOf(mp), session.generation(),
                activeFeedPlayer, curPos, warmingPos, warmPos);
        if (event.type == MediaPlayer.Event.Playing && !gate.active()) {
            silence(mp);
            return;
        }
        if (route == VlcEventGate.Route.ACTIVE) {
            handleFeedEvent(mp, event);
        } else if (route == VlcEventGate.Route.WARM) {
            // Playing 还没有画面。只认 Vout，预热失败也不消耗当前页的换线游标。
            if (event.type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) onWarmReady(binding.pos);
            else if (event.type == MediaPlayer.Event.EncounteredError) onWarmError(mp);
        }
    }

    private String playbackFailureText() {
        RelayTrace trace = currentTrace();
        return trace == null ? "播放中断，请重新获取地址。" : trace.message();
    }

    /**
     * 某一页固定用哪个 player：按奇偶绑死（偶数页 → A，奇数页 → B）。
     *
     * 上一版是「挑一个不在当前页的」，滑相邻两集时会挑到正在播的那个，
     * 于是 stop 掉用户正在看的流 —— 表现就是「上一集还有声音，新的一集黑屏」。
     * 奇偶绑定后相邻页永远落在两个不同的 player 上，互不干扰，滑回上一集
     * 还能从暂停的位置接着播。
     */
    private MediaPlayer slotFor(int pos) {
        if (playerA == null) return null;
        return (pos % 2 == 0) ? playerA : playerB;
    }

    private int pageOf(MediaPlayer mp) {
        if (mp == null) return -1;
        return mp == playerA ? pageA : (mp == playerB ? pageB : -1);
    }

    /** 认领着这一页的 player。没认领（或认领的是别的页）就给 null。 */
    private MediaPlayer playerFor(int pos) {
        MediaPlayer mp = slotFor(pos);
        return pageOf(mp) == pos ? mp : null;
    }

    /** 播某页。同一槽位换页时先停旧流，vout 拆了再接。 */
    void playPage(int pos, String url) {
        if (!gate.active() || pos != curPos) return;
        MediaPlayer mp = slotFor(pos);
        if (mp == null) return;
        int claimed = pageOf(mp);
        if (claimed >= 0 && claimed == warmingPos) {
            // 首帧还没到就滑入，不能把预热流当作暂停过的正片复用。
            warmingPos = -1;
            session.clearPlayingUrl(mp);
        }
        if (claimed == warmPos && (claimed != pos || !url.equals(warmUrl))) {
            warmPos = -1;
            warmUrl = "";
        }
        if (claimed != pos) {
            if (claimed >= 0) {
                // 这个槽位之前认领的是同奇偶的另一页（0↔2、1↔3）。必须停掉，
                // 否则 setMedia 会在旧流上叠加 —— VLC 会报 Cancellation 然后黑屏。
                try { mp.stop(); } catch (Throwable ignored) {}
            }
            try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
            session.clearPlayingUrl(mp);
            if (mp == playerA) pageA = pos; else pageB = pos;
        }
        // 预热已经就绪的那一页：demuxer、硬解、第一帧都在手上，play() 就能出画。
        // 这条必须排在幂等分支前面 —— 幂等分支是「暂停过的地方接着放」，
        // 预热是「从一开始放」，位置和音量都不一样。
        PageView warmPage = pager.pageAt(pos);
        boolean warmSurfaceOk = warmPage != null && warmPage.texture.isAvailable()
                && attachedTo.get(mp) == warmPage.texture && mp.getVLCVout().areViewsAttached();
        if (pos == warmPos && pageOf(mp) == pos && url.equals(warmUrl) && warmSurfaceOk) {
            try {
                long resume = resumeOf(pos);
                if (resume > 2000 && mp.getTime() < resume - 500) mp.setTime(resume);
                if (!mp.isPlaying()) mp.play();
                mp.setVolume(100);
            } catch (Throwable ignored) {}
            warmPos = -1;
            warmUrl = "";
            if (Math.abs(host.rate() - 1f) > 0.01f) {
                try { mp.setRate(host.rate()); } catch (Throwable ignored) {}
            }
            attachVout(pos, true);
            activeFeedPlayer = mp;
            MediaPlayer otherWarm = (mp == playerA) ? playerB : playerA;
            try { if (otherWarm.isPlaying()) otherWarm.pause(); } catch (Throwable ignored) {}
            controls.setSpinnerVisible(false);
            host.bars(false);
            updateEpisodeUi();
            return;
        }
        if (pos == warmPos && !warmSurfaceOk) {
            // 暖着的那一页的 TextureView 已经被回收了，暖的那份用不上。
            warmPos = -1;
            warmUrl = "";
            session.clearPlayingUrl(mp);
        }
        // 幂等：这一页就挂在这个 player 上、地址也没变。滑走又滑回来走这条。
        if (pos == claimed && warmSurfaceOk && url.equals(session.playingUrlOf(mp))) {
            try {
                if (!mp.isPlaying()) mp.play();
                mp.setVolume(100);
            } catch (Throwable ignored) {}
            if (Math.abs(host.rate() - 1f) > 0.01f) {
                try { mp.setRate(host.rate()); } catch (Throwable ignored) {}
            }
            attachVout(pos, true);
            activeFeedPlayer = mp;
            MediaPlayer otherQuiet = (mp == playerA) ? playerB : playerA;
            try { if (otherQuiet.isPlaying()) otherQuiet.pause(); } catch (Throwable ignored) {}
            controls.setSpinnerVisible(false);
            updateEpisodeUi();
            return;
        }
        if (claimed == pos) {
            // 同页换线或重开预热流也要先停旧输入，避免尾部事件进入新监听器。
            try { mp.stop(); } catch (Throwable e) {
                android.util.Log.d("HG.Vlc", "同页重开前停流失败：" + e);
            }
        }
        Media media = engine.media(mp, url);
        if (media == null) {
            offlineError(mp, OfflinePlayback.MISSING);
            return;
        }
        // 先接 surface 再起播。反过来的话 play() 一提交，音频输出立刻起来，
        // 而视频输出还在等 attach —— 声音先到、画面后到，中间那段就是黑屏。
        // 单集模式那条路（startVlc）一直是先 attach 再 play，这里对齐。
        attachVout(pos, true);
        engine.bind(mp, media, pos, session.generation(), this::onEvent);
        session.setPlayingUrl(mp, url);
        long resume = resumeOf(pos);
        // 先静音起播，等第一帧（Vout 事件）再把声音抬起来。
        mp.setVolume(0);
        // 兜底给到 3 秒：--network-caching 是 1500ms，首帧常常 1.5~2 秒才来，
        // 1.5 秒就抬音量等于没等。
        gate.awaitFrame(3000, this::unmute);
        mp.play();
        // play() 后立刻 setTime 会被丢（还没有 demuxer，见单集模式 startVlc 里
        // 那段注释），先记下来，等 LengthChanged 事件再落。
        pendingResume = resume;
        if (Math.abs(host.rate() - 1f) > 0.01f) mp.setRate(host.rate());
        // 兜底：setMedia 之后 VLC 有可能重建 vout，而页面此时可能才布局完。
        attachVout(pos, true);
        activeFeedPlayer = mp;
        // 另一个若在响，静下来（它认领着别的页，回滑时从原地继续）
        MediaPlayer other = (mp == playerA) ? playerB : playerA;
        try { if (other.isPlaying()) other.pause(); } catch (Throwable ignored) {}
        // 转圈留到真正出帧（Playing 事件）再撤。play() 一回来就撤掉的话，
        // 用户看到的是一块黑屏，而不是「正在加载」。
        controls.setSpinnerVisible(true);
        host.bars(false);
        updateEpisodeUi();
    }

    /**
     * 把某页的 vout 接到它那页的 TextureView 上（页面没就绪就等 surface 回调再接）。
     *
     * force=true 时无论当前挂没挂都先拆再挂。VLC 在已 attach 的状态下换 view 不会
     * 真正切到新 surface 上 —— 复用出来的 PageView 换个 position 之后画面就写进
     * 了旧的那个（已回收的）surface，屏上只剩黑。
     */
    private void attachVout(int pos, boolean force) {
        final MediaPlayer mp = playerFor(pos);
        if (mp == null) return;
        PageView pv = pager.pageAt(pos);
        if (pv == null || !pv.surfaceReady) return;
        try {
            IVLCVout vout = mp.getVLCVout();
            // 幂等：同一块 TextureView 上已经挂着，就别再拆一次。
            boolean sameView = attachedTo.get(mp) == pv.texture;
            if (sameView && vout.areViewsAttached()) {
                setWindowSizeFor(mp, pv.getWidth(), pv.getHeight());
                return;
            }
            if (force) {
                try { vout.detachViews(); } catch (Throwable ignored) {}
                attachedTo.remove(mp);
            }
            vout.setVideoView(pv.texture);
            if (!vout.areViewsAttached()) vout.attachViews();
            attachedTo.put(mp, pv.texture);
            setWindowSizeFor(mp, pv.getWidth(), pv.getHeight());
        } catch (Throwable e) {
            // 挂不上 vout 的表现是「有声无画」，黑屏又无日志最难查，留一行。
            android.util.Log.d("AIIvideo", "[player] 挂 vout 失败 pos=" + pos + "：" + e);
        }
    }

    /** 画面就绪了（或被兜底定时器叫醒）：把音量抬回正常。 */
    private void unmute() {
        MediaPlayer mp = current();
        try {
            if (mp != null) mp.setVolume(100);
        } catch (Throwable ignored) {}
    }

    /** 除了 keepPos 那一页自己的 player，别的都暂停。 */
    private void silenceOthers(int keepPos) {
        MediaPlayer keep = slotFor(keepPos);
        MediaPlayer first = (playerA != null && playerA != keep) ? playerA : null;
        MediaPlayer second = (playerB != null && playerB != keep) ? playerB : null;
        try { if (first != null && first.isPlaying()) first.pause(); } catch (Throwable ignored) {}
        try { if (second != null && second.isPlaying()) second.pause(); } catch (Throwable ignored) {}
    }

    private void activate(int pos) {
        if (pos < 0 || pos >= list.pageCount()) return;
        // startPlayback 会调一次，RecyclerView 首次布局的 scroll-idle 还会调一次。
        // 不去重的话第二次会对正在播的 player 再 setMedia 一遍 —— VLC 当场把
        // 输入流取消掉（日志是 Cancellation + Failed to create demuxer），黑屏。
        if (pos == curPos && playerFor(pos) != null && playerFor(pos) == activeFeedPlayer) return;
        if (pos != curPos) {
            // 在槽位和集号都还属于旧页时保存，下一页可能从未成功起播。
            if (OfflinePlayback.isUrl(session.urlOf(curPos))) persist();
            gate.changePage();
            durationMs = 0;
        }
        pendingResume = 0;
        curPos = pos;
        updateEpisodeUi();
        if (list.feedListMode) rail.bind(list.pageVideoId(curPos));
        ui.removeCallbacks(prewarmRunnable);
        prewarmPending = -1;
        // 滑走就闭嘴：上一集的声音不能跟着新的一页继续响。地址还没到之前
        // 屏幕上什么都没有，声音却还是上一集 —— 用户只会当成卡死。
        silenceOthers(pos);
        // 滑回一集失败过的页面时要重新给机会：上一次可能只是那会儿网络抖了。
        session.clearFailed(pos);
        // 滑到末条附近还有下一页就向前端要（去重 + listToken 校验在 requestMoreFeed 里）。
        maybeRequestMoreFeed(pos);
        gate.whenActive(this::startCurrentPage);
    }

    /** 从后台回来时重新检查有效期，避免复用等待期间过期的地址。 */
    private void startCurrentPage() {
        int pos = curPos;
        String url = session.reusableUrl(pos);
        if (url != null) {
            boolean offline = OfflinePlayback.isUrl(url);
            if (offline) {
                offlinePersisted = false;
                PageView page = pager.pageAt(pos);
                if (page != null) page.error.setVisibility(View.GONE);
            }
            session.beginPlayback(pos);
            playPage(pos, url);
            // 本地文件尚未读到时长，不能用启动现场覆盖下载进度，也不发起相邻集网络请求。
            if (offline) return;
            // 到这儿 activeFeedPlayer 已经指向新集了，落盘才是自洽的记录。
            persist();
            preloadAround(pos);
            prewarmNeighbor(pos);
            return;
        }
        resolvePage(pos);
    }

    private void resolvePage(int pos) {
        // 失败过的页不拉黑名单：AGE 那条 wasm 线路要十几秒，网络抖一下就失败，
        // 拉黑的话用户划走再回来也永远拿不到。重试交给 resolving 去重就行。
        PageView pv = pager.pageAt(pos);
        if (pv != null) { pv.spin.setVisibility(View.VISIBLE); pv.error.setVisibility(View.GONE); }
        requestEpisode(pos, false);
    }

    void requestEpisode(int pos, boolean prefetch) {
        if (!session.beginResolve(pos)) return;
        int generation = session.generation();
        String videoId = list.pageVideoId(pos);
        int episode = list.pageEpisode(pos);
        new Thread(() -> {
            EpisodeResolution result = bridge.resolveViaJs(videoId, episode);
            ui.post(() -> {
                // 过期回包也不能清掉新会话同一页的解析标记。
                if (destroyed || generation != session.generation()) return;
                session.endResolve(pos);
                onResolved(pos, prefetch, result);
            });
        }, "vlc-episode").start();
    }

    void onResolved(int pos, boolean prefetch, EpisodeResolution result) {
        if (result != null && !result.url.isEmpty() && session.accept(pos, result.url, result.alts, result.at)) {
            // 预取完成前用户可能已经滑到这一页，此时由这次回调负责起播。
            if (pos == curPos) gate.whenActive(this::startCurrentPage);
            else prewarmNeighbor(curPos);
            return;
        }
        if (prefetch && pos != curPos) return;
        session.markFailed(pos);
        if (pos != curPos) return;
        forgetEpisode(pos);
        if (list.feedListMode) {
            gate.whenActive(() -> skipDeadFeedItem(pos));
            return;
        }
        PageView page = pager.pageAt(pos);
        if (page != null) {
            page.spin.setVisibility(View.GONE);
            page.error.setVisibility(View.VISIBLE);
            page.error.setText(resolutionError(list.pageEpisode(pos), result));
        }
    }

    /** 连续失败时停在当前页。只有手动滑回或点重试才重新启用失败条目。 */
    private void skipDeadFeedItem(int pos) {
        PageView pv = pager.pageAt(pos);
        if (pv != null) { pv.spin.setVisibility(View.GONE); pv.error.setVisibility(View.GONE); }
        int next = session.skipTarget(pos, list.pageCount());
        if (next >= 0) pager.smoothScrollToPosition(next);
        else if (pv != null) showRetry(pv);
    }

    private void showRetry(PageView page) {
        int pos = page.pos;
        controls.setSpinnerVisible(false);
        page.showRetry(() -> {
            if (destroyed || !gate.active() || curPos != pos || pager.pageAt(pos) != page
                    || !session.hasFailed(pos) || session.isResolving(pos)) return;
            session.clearFailed(pos);
            forgetEpisode(pos);
            resolvePage(pos);
        });
    }

    /**
     * 把用户最可能滑到的那一页先起播、静音、停在第一帧上。
     *
     * 两个 player 按奇偶绑定，所以「另一个槽位」天然空着，不用第三个 player。
     * 代价是不能同时预两个邻居 —— 它们在同一个槽位上，谁后跑谁把谁挤掉。
     * 那就按滑动方向猜：手指往上推就预下一集，往下拉就预上一集，跟用户走。
     *
     * 只有 Vout 事件真的来了才算预热完成（见 onWarmReady）。没完成就滑过去，
     * playPage 会照旧走完整重开 —— 不能拿一条没出过画的黑流当暖的。
     */
    private void prewarmNeighbor(int pos) {
        if (!gate.active() || !list.feedMode || OfflinePlayback.isUrl(session.urlOf(pos))) return;
        prewarmPending = pos;
        ui.removeCallbacks(prewarmRunnable);
        // 等 900ms 再动手：刚切过来的那一页正在建硬解实例，这时候再去抢一份，
        // 有的机器只给两份硬件解码器，会把当前这一页挤掉（表现是刚出的画面又黑了）。
        ui.postDelayed(prewarmRunnable, 900);
    }

    private void prewarmNeighborNow(int pos) {
        if (destroyed || !gate.active() || !list.feedMode || pos != curPos) return;
        final int target = pos + pager.direction();
        if (target < 0 || target >= list.pageCount()) return;
        // 已经暖着/正在暖的同一页不重复折腾。
        if (target == warmingPos) return;
        String url = session.reusableUrl(target);
        // 地址还没取回来（preload 还在排队）。等它回来会再叫一次这个方法。
        if (url == null || url.length() == 0) return;
        if (target == warmPos && url.equals(warmUrl)) return;
        MediaPlayer mp = slotFor(target);
        if (mp == null || mp == activeFeedPlayer) return;
        // 这个槽位本来就停在目标页上（刚从那儿滑过来、被 pause 了）—— 它比新起
        // 一条更暖：解复用、缓冲、连最后一帧都还在。别再 restart 一遍，那样反而
        // 把进度和缓冲全扔掉，来回滑一下就要重开两次。
        if (pageOf(mp) == target && url.equals(session.playingUrlOf(mp))) {
            warmingPos = -1;
            warmPos = target;
            warmUrl = url;
            return;
        }
        PageView pv = pager.pageAt(target);
        // 没有可用的 TextureView 就挂不上 vout，起播只会得到一个浮空窗口。
        if (pv == null || !pv.surfaceReady) return;

        // 这个槽位可能还认领着同奇偶的旧页（隔了两页以上），停掉换人。
        try { mp.stop(); } catch (Throwable ignored) {}
        try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
        attachedTo.remove(mp);
        session.clearPlayingUrl(mp);
        warmPos = -1;
        warmUrl = "";
        if (mp == playerA) pageA = target; else pageB = target;

        Media media = engine.media(mp, url);
        if (media == null) {
            onWarmError(mp);
            return;
        }
        VlcEventGate.Binding binding = engine.bind(mp, media, target, session.generation(), this::onEvent);
        session.setPlayingUrl(mp, url);
        attachVout(target, true);
        mp.setVolume(0);
        warmingPos = target;
        try {
            mp.play();
        } catch (Throwable e) {
            onWarmError(mp);
            return;
        }
        // 长时间等不到 Vout（线路慢、或者这条流就是没有视频轨）就把「正在预热」
        // 的标记撤掉，别把这一页永久占住 —— 将来再滑到这儿还能重新试。
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!destroyed && warmingPos == target && mp != activeFeedPlayer
                        && engine.events.matches(binding, mp, pageOf(mp), session.generation())) {
                    onWarmError(mp);
                }
            }
        }, 6000);
        android.util.Log.d("HG.Vlc", "预热" + list.pageLabel(target) + "（方向 " + pager.direction() + "）");
    }

    /**
     * 预热出第一帧了：停在这一帧上，把声音继续压着。
     *
     * 停住而不是让它放，是为了不跟正在看的这一集抢解码和带宽；seek 到这一集
     * 自己的续播点会让 VLC 在暂停态下把那一帧解出来 —— 正好就是滑过去要的第一帧。
     */
    private void onWarmReady(int pos) {
        if (pos != warmingPos) return;
        warmingPos = -1;
        MediaPlayer mp = slotFor(pos);
        if (mp == null || pageOf(mp) != pos) return;
        try {
            long resume = resumeOf(pos);
            mp.setTime(resume > 2000 ? resume : 0);
            mp.pause();
            mp.setVolume(0);
        } catch (Throwable ignored) {}
        warmPos = pos;
        String url = session.playingUrlOf(mp);
        warmUrl = url == null ? "" : url;
        PageView pv = pager.pageAt(pos);
        if (pv != null) pv.spin.setVisibility(View.GONE);
        android.util.Log.d("HG.Vlc", "预热就绪：" + list.pageLabel(pos));
    }

    /**
     * 预热中的 player 在滑到这一页之前就报错了。
     *
     * <p>此时它还不是 activeFeedPlayer，不能直接走 {@link #tryNextAlt()} —— 那会提前
     * 消耗换线游标（用户还没看到这一页，备选就少了一条），而且失败时的 UI 也不对。
     * 但也不能什么都不做：留着 {@code playingUrl}/{@code warmPos} 会让之后 activate
     * 的 playPage 走「暖着/地址没变」分支直接重放一个已报错的 media，卡在黑屏或转圈。
     * 所以只清掉这份预热账本与地址对应，让用户滑过来时重新 setMedia；若那时再报错，
     * 才由 active 路径按固定顺序消耗下一条备选。
     */
    private void onWarmError(MediaPlayer mp) {
        int pos = pageOf(mp);
        if (pos < 0) return;
        engine.events.forget(mp);
        if (warmingPos == pos) warmingPos = -1;
        if (warmPos == pos) {
            warmPos = -1;
            warmUrl = "";
        }
        session.clearPlayingUrl(mp);
        try { mp.stop(); } catch (Throwable ignored) {}
        android.util.Log.d("HG.Vlc", "预热失败（保留换线游标）：" + list.pageLabel(pos));
    }

    /** 相邻两集的地址先要回来（只握手，不起播），滑动出去时基本是即时的。 */
    private void preloadAround(int pos) {
        preload(pos + 1);
        preload(pos - 1);
    }

    private void preload(final int pos) {
        if (pos < 0 || pos >= list.pageCount() || session.reusableUrl(pos) != null || session.hasFailed(pos)) return;
        requestEpisode(pos, true);
    }

    private void maybeRequestMoreFeed(int pos) {
        bridge.requestMore(list, pos, pager::itemsInserted);
    }

    private long resumeOf(int pos) {
        return session.resume(pos, pos == list.initialPosition ? payload.optLong("start", 0) : 0);
    }

    private void updateEpisodeUi() {
        if (list.feedListMode) {
            // 刷视频：一页一条独立视频，不写「第N集」，也不写剧内集数比。
            controls.setTitle(list.pageTitle(curPos).length() > 0 ? list.pageTitle(curPos) : "播放中");
            controls.setMeta((engine.hwDecode ? "硬解优先" : "软解") + " · " + abi()
                    + " · " + (curPos + 1) + "/" + list.pageCount() + " 条");
        } else {
            controls.setTitle(payload.optString("title", "播放中") + " · 第 " + list.pageEpisode(curPos) + " 集");
            controls.setMeta((engine.hwDecode ? "硬解优先" : "软解") + " · " + abi()
                    + " · " + (curPos + 1) + "/" + list.pageCount());
        }
    }
    /** 把当前这一集的现场写进 prefs。切集和退出都会调。 */
    @Override public void persist() {
        try {
            MediaPlayer mp = activeFeedPlayer;
            if (mp == null || pageOf(mp) != curPos) return;
            long position = Math.max(0, mp.getTime());
            if (position == 0 || pendingResume > 0) position = resumeOf(curPos);
            String url = session.urlOf(curPos);
            boolean offline = OfflinePlayback.isUrl(url);
            if (offline && offlinePersisted) return;
            long duration = mp.getLength();
            if (offline && duration <= 0) duration = durationMs;
            VlcProgress.save(pager.getContext(), VlcProgress.feedRecord(list, session, curPos,
                    url == null ? "" : url, position, duration));
            if (offline) offlinePersisted = true;
        } catch (Throwable e) {
            // 同 persist：落盘失败必须留痕，不能静默丢进度。
            android.util.Log.d("AIIvideo", "[player] feed 进度落盘失败：" + e);
        }
    }

    @Override public void close() {
        if (destroyed) return;
        destroyed = true;
        gate.changePage();
        pager.close();
        ui.removeCallbacksAndMessages(null);
        if (engine != null) {
            engine.releasePlayer(playerA);
            engine.releasePlayer(playerB);
        }
        attachedTo.clear();
        playerA = null;
        playerB = null;
        pageA = pageB = -1;
        activeFeedPlayer = null;
        session.forgetPlayers();
    }

    private void handleFeedEvent(MediaPlayer mp, MediaPlayer.Event event) {
        final int type = event.type;
        if (type == MediaPlayer.Event.LengthChanged) {
            durationMs = mp.getLength();
            // demuxer 就绪了，把 playPage 欠下的续播点补上；这时 setTime 才不会丢。
            if (pendingResume > 0 && (durationMs <= 0 || pendingResume < durationMs)) {
                try { mp.setTime(pendingResume); } catch (Throwable ignored) {}
            }
            pendingResume = 0;
        } else if (type == MediaPlayer.Event.TimeChanged) {
            long time = mp.getTime();
            if (pendingResume == 0) session.progress(curPos, time);
            if (durationMs <= 0) durationMs = mp.getLength();
            controls.setClock(fmt(time) + " / " + (durationMs > 0 ? fmt(durationMs) : "--:--"));
            if (durationMs > 0 && !controls.seekBar.isPressed()) {
                controls.seekBar.setProgress((int) Math.min(1000, time * 1000 / durationMs));
            }
            describeFeedTrack(mp);
        } else if (type == MediaPlayer.Event.Playing) {
            PageView pv = pager.pageAt(curPos);
            if (pv != null) pv.spin.setVisibility(View.GONE);
            // 出帧了才撤转圈。playPage 里不再提前撤，否则等 vout 的那几百毫秒
            // 是一块黑屏 —— 声音已经到了，画面还没到，看着像卡死。
            controls.setSpinnerVisible(false);
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
            // Playing 可能紧跟解码错误，换线次数只在装载新线路表时重置。
            describeFeedTrack(mp);
            host.hideLater();
        } else if (type == MediaPlayer.Event.Paused) {
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            host.bars(true);
        } else if (type == MediaPlayer.Event.EndReached) {
            // 回滑或点重播都要重新装载媒体，避免复用停在末帧的播放器。
            gate.cancelSound();
            engine.events.forget(mp);
            session.clearPlayingUrl(mp);
            session.finished(curPos);
            offlinePersisted = false;
            persist();
            gate.whenActive(this::advanceAfterEnd);
        } else if (type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) {
            // 视频输出就绪：这才是「画面能出来了」的时刻，把声音放开。
            gate.firstFrame();
        } else if (type == MediaPlayer.Event.EncounteredError) {
            gate.cancelSound();
            controls.setSpinnerVisible(false);
            gate.whenActive(this::tryNextAlt);
        }
    }

    private void advanceAfterEnd() {
        if (curPos + 1 < list.pageCount()) {
            pager.smoothScrollToPosition(curPos + 1);
        } else {
            if (list.feedListMode) maybeRequestMoreFeed(curPos);
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            host.bars(true);
        }
    }

    private void forgetEpisode(int pos) {
        bridge.forgetEpisode(list.pageVideoId(pos), list.pageEpisode(pos));
    }

    private void offlineError(MediaPlayer mp, String message) {
        gate.cancelSound();
        engine.events.forget(mp);
        session.clearPlayingUrl(mp);
        activeFeedPlayer = null;
        session.markFailed(curPos);
        controls.setSpinnerVisible(false);
        PageView page = pager.pageAt(curPos);
        if (page != null) showOfflineError(page, message);
        host.failure("offline-error", "LocalMedia", message);
    }

    private void showOfflineError(PageView page, String message) {
        page.spin.setVisibility(View.GONE);
        page.error.setText("第 " + list.pageEpisode(curPos) + " 集 · " + message);
        page.error.setVisibility(View.VISIBLE);
    }

    /** 一轮地址用完只重新解析一次，重复地址不再重播。 */
    private void tryNextAlt() {
        MediaPlayer mp = playerFor(curPos);
        if (mp == null || mp != activeFeedPlayer || session.isResolving(curPos) || !session.hasUrl(curPos)) return;
        if (pendingResume == 0) session.progress(curPos, mp.getTime());
        if (OfflinePlayback.isUrl(session.urlOf(curPos))) {
            persist();
            offlineError(mp, OfflinePlayback.FAILED);
            return;
        }
        engine.events.forget(mp);
        session.clearPlayingUrl(mp);
        forgetEpisode(curPos);
        String next = session.failOver(curPos);
        if (next == null) {
            if (session.requestRefresh(curPos)) {
                resolvePage(curPos);
                return;
            }
            session.markFailed(curPos);
            if (list.feedListMode) {
                skipDeadFeedItem(curPos);
                host.failure("feedlist-error", "EncounteredError",
                        "视频 " + list.pageVideoId(curPos) + playbackFailureText());
                return;
            }
            PageView pv = pager.pageAt(curPos);
            if (pv != null) {
                pv.spin.setVisibility(View.GONE);
                pv.error.setVisibility(View.VISIBLE);
                pv.error.setText("第 " + list.pageEpisode(curPos) + " 集" + playbackFailureText());
            }
            // feed 模式不走 showError（每一页有自己的错误文案），所以单独报一条。
            host.failure("alts-exhausted", "EncounteredError",
                    "第 " + list.pageEpisode(curPos) + " 集" + playbackFailureText());
            return;
        }
        android.util.Log.i("HG.Vlc", "换线：" + list.pageLabel(curPos) + " → 备选 " + session.altCursor(curPos));
        playPage(curPos, next);
    }

    private void describeFeedTrack(MediaPlayer mp) {
        try {
            IMedia.VideoTrack track = mp.getCurrentVideoTrack();
            if (track == null) return;
            String codec = track.codec == null ? "" : track.codec.toUpperCase(Locale.US);
            controls.setMeta(track.width + "×" + track.height
                    + (codec.length() > 0 ? " " + codec : "")
                    + " · " + (engine.hwDecode ? "硬解优先" : "软解")
                    + (list.feedListMode ? "" : " · 第 " + list.pageEpisode(curPos) + " 集"));
        } catch (Throwable ignored) {}
    }

}
