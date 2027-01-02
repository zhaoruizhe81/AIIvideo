package com.huangguo.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.MediaPlayer;

import java.util.ArrayList;
import java.util.Locale;

/** 内置播放器。每次启动更换整份播放列表和页面桥，按播放形态管理 libVLC 生命周期。 */
public class VlcPlayerActivity extends Activity {
    private VlcMediaEngine engine;
    private VlcPlayback playback;

    /** 页面传进来的那份 JSON。字段见 JS 侧 nativePayload()。 */
    public static final String EXTRA_PAYLOAD = "payload";

    private static final long HIDE_CONTROLS_MS = 3200;
    private JSONObject payload;
    private boolean resumed;
    private long playStartedAt;
    private boolean playErrorReported;
    private String errorText;
    private VlcControlsView controls;

    private float playbackRate = 1f;
    private static final float[] RATE_CHOICES = {2f, 1.5f, 1.25f, 1f, 0.75f, 0.5f};

    private VlcPlaylist list;
    private VlcPageBridge bridge;
    private VlcRail rail;
    private AlertDialog previewMenu;
    private final ArrayList<String> hiddenPreviews = new ArrayList<>();
    private final VlcSession session = new VlcSession();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable hideControls = new Runnable() {
        @Override public void run() {
            MediaPlayer current = currentPlayer();
            if (current != null && current.isPlaying()) setControlsVisible(false);
        }
    };

    // ── 起播入口 ─────────────────────────────────────────────────────

    /** 页面桥调这里。context 通常是 MainActivity。 */
    public static void start(Context context, JSONObject config) {
        Intent intent = new Intent(context, VlcPlayerActivity.class);
        intent.putExtra(EXTRA_PAYLOAD, config.toString());
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /** 只探测一次，避免反复加载原生库。 */
    private static Boolean nativeReady;
    /** 直接试加载，不能依赖 APK 是否已解压 so 文件。 */
    public static boolean available(Context context) {
        if (nativeReady != null) return nativeReady.booleanValue();
        boolean ok = false;
        try {
            ok = supportsAbi();
            if (ok) {
                LibVLC.loadLibraries();
            }
        } catch (Throwable e) {
            ok = false;
        }
        nativeReady = Boolean.valueOf(ok);
        return ok;
    }

    private static boolean supportsAbi() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis == null) return false;
            for (int i = 0; i < abis.length; i++) {
                if ("arm64-v8a".equals(abis[i])) return true;
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String abi() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            return abis != null && abis.length > 0 ? abis[0] : "";
        } catch (Throwable e) {
            return "";
        }
    }

    /** 页面回到前台时读走一次，读完就清 —— 同一条记录不能被算了两次。 */
    public static JSONObject takeLastSession(Context context) {
        return VlcProgress.takeLastSession(context);
    }

    // ── 生命周期 ─────────────────────────────────────────────────────

    @Override protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);

        JSONObject initial = readPayload(getIntent());
        openSession(initial != null ? initial : new JSONObject());
    }

    private static JSONObject readPayload(Intent intent) {
        String raw = intent.getStringExtra(EXTRA_PAYLOAD);
        if (raw == null) return null;
        try { return new JSONObject(raw); }
        catch (org.json.JSONException invalid) { return null; }
    }

    /** 首次进入和 singleTask 复用走同一路径，单集和翻页模式各自创建视图树。 */
    private void openSession(JSONObject next) {
        playStartedAt = System.currentTimeMillis();
        payload = next;
        locked = false;
        errorText = "";
        list = new VlcPlaylist(payload);
        hiddenPreviews.clear();
        JSONArray hidden = payload.optJSONArray("hidden");
        if (list.feedListMode && hidden != null) {
            for (int i = 0; i < hidden.length(); i++) hiddenPreviews.add(hidden.optString(i));
        }
        // 剧内滑动仍可能切到在线集。下载页单集无需读取当前源。
        if (list.feedMode || !OfflinePlayback.isUrl(payload.optString("url"))) {
            try { VlcRelay.setSourceProfile(SiteProfile.current(this)); }
            catch (RuntimeException error) { android.util.Log.w("HG.Vlc", "读取播放来源失败", error); }
        }
        bridge = new VlcPageBridge(ui);
        if (!list.feedListMode) VlcPageBridge.seedEpisode(session, list.initialPosition, payload);
        playbackRate = (float) payload.optDouble("rate", 1.0);
        if (!Float.isFinite(playbackRate) || playbackRate <= 0.1f) playbackRate = 1f;

        buildUi();
        VlcControlsView.applyImmersive(this);
        startPlayback();
    }

    private void startPlayback() {
        playErrorReported = false;
        if (!list.feedMode && payload.optString("url", "").isEmpty()) {
            showError("no-url", "没有获取到播放地址。");
            return;
        }
        if (!available(this)) {
            showError("unavailable", "内置播放器加载失败，请确认设备支持 arm64-v8a。");
            return;
        }
        try {
            engine = new VlcMediaEngine(this, payload);
            playback.start(engine);
            if (resumed) playback.resume();
        } catch (Throwable e) {
            // libVLC 在加载 so 或建实例时抛的都是 native 的错，能读到的只有消息。
            showError("init-throw", e.getClass().getSimpleName(), "内置播放器起不来："
                    + AiiHttp.describe(e));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        playback.resume();
    }

    @Override protected void onPause() {
        resumed = false;
        playback.persist();
        playback.pause();
        super.onPause();
    }

    @Override protected void onStop() {
        // 部分设备在 onPause 后仍会收到开始播放的回调。
        playback.pause();
        super.onStop();
    }

    @Override protected void onDestroy() {
        closeSession();
        super.onDestroy();
    }

    /** 先读取进度，再解绑回调，最后释放播放器和共享引擎。 */
    private void closeSession() {
        if (previewMenu != null) previewMenu.dismiss();
        playback.persist();
        playback.close();
        rail.close();
        bridge.close();
        controls.close();
        ui.removeCallbacksAndMessages(null);
        if (engine != null) {
            engine.close();
            engine = null;
        }
        session.reset();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        ui.post(playback::resize);
        ui.postDelayed(playback::resize, 320);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        JSONObject next = readPayload(intent);
        if (next == null) return;
        closeSession();
        setIntent(intent);
        openSession(next);
    }

    @Override public void onBackPressed() {
        // 锁着的时候返回键不退出 —— 误触锁的一大半用途就是防这个。
        if (locked) {
            controls.flashLockPrompt();
            return;
        }
        playback.persist();
        super.onBackPressed();
    }

    // ── 界面 ─────────────────────────────────────────────────────────

    private final class ControlsHost implements VlcControlsView.Host, VlcGestures.Host,
            VlcSinglePlayback.Host, VlcFeedPlayback.Host {
        @Override public float rate() { return playbackRate; }
        @Override public void failure(String stage, String code, String message) {
            reportPlayFailure(stage, code, message);
        }
        @Override public boolean finishing() { return isFinishing(); }
        @Override public String errorText() { return errorText; }
        @Override public void bars(boolean visible) { setControlsVisible(visible); }
        @Override public void hideLater() { scheduleHide(); }
        @Override public void error(String stage, String code, String message) { showError(stage, code, message); }
        @Override public boolean locked() { return locked; }
        @Override public MediaPlayer currentPlayer() { return VlcPlayerActivity.this.currentPlayer(); }
        @Override public long duration() { return currentDuration(); }
        @Override public void toggleBars() { setControlsVisible(!controls.isBarVisible()); }
        @Override public void onBack() { finish(); }
        @Override public void onPlayPause() { togglePlay(); }
        @Override public void onSeekBy(long deltaMs) { seekBy(deltaMs); }
        @Override public void onSeekTo(long permille) {
            MediaPlayer target = currentPlayer();
            long duration = currentDuration();
            if (target != null && duration > 0) target.setTime(duration * permille / 1000);
        }
        @Override public void onSpeedToggle() { toggleSpeedPanel(); }
        @Override public void onScrubStart() { ui.removeCallbacks(hideControls); }
        @Override public void onScrubEnd() { scheduleHide(); }
        @Override public int durationMs() { return (int) currentDuration(); }
        @Override public void onLockToggle() { setLocked(!locked); }
        @Override public int gesturePosition() {
            int pos = playback.position();
            if (playback instanceof VlcFeedPlayback && !((VlcFeedPlayback) playback).pager.settledAt(pos)) return -1;
            return pos;
        }
        @Override public void onFeedMenu() { showPreviewMenu(gesturePosition()); }
        @Override public void onOpenDetail() {
            int pos = gesturePosition();
            if (list.feedListMode && pos >= 0 && playback instanceof VlcFeedPlayback) {
                VlcFeedPlayback feed = (VlcFeedPlayback) playback;
                bridge.openDetail(list.pageVideoId(pos), list.pageEpisode(pos), feed.previewPosition(),
                        feed.previewPaused(), payload.optString("feedGeneration"), VlcPlayerActivity.this::leaveToWebDetail);
            }
        }
        @Override public void onToggleBookmark() { rail.requestMark(VlcRail.RailMark.BOOKMARK, true); }
        @Override public void onToggleLike() { rail.requestMark(VlcRail.RailMark.LIKE, true); }
    }

    private void showPreviewMenu(int pos) {
        if (pos < 0 || !list.feedListMode || locked || !resumed || previewMenu != null
                || !(playback instanceof VlcFeedPlayback)) return;
        VlcFeedPlayback feed = (VlcFeedPlayback) playback;
        String id = list.pageVideoId(pos);
        boolean canHide = feed.pager.skipTarget(pos, 1) >= 0;
        if (!canHide && hiddenPreviews.isEmpty()) {
            controls.showHint("列表中只剩这一部");
            controls.hideHintSoon();
            return;
        }
        ArrayList<String> labels = new ArrayList<>();
        if (canHide) labels.add("本次隐藏这部作品");
        if (!hiddenPreviews.isEmpty()) labels.add("撤销上次隐藏");
        previewMenu = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(list.pageTitle(pos))
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (!resumed || playback != feed || !feed.pager.settledAt(pos) || feed.position() != pos) return;
                    if (canHide && which == 0) {
                        hiddenPreviews.add(id);
                        feed.setHidden(id, true);
                        feed.skipPreview(1);
                    } else {
                        feed.setHidden(hiddenPreviews.remove(hiddenPreviews.size() - 1), false);
                        controls.showHint("已恢复上次隐藏的作品");
                        controls.hideHintSoon();
                    }
                    MainActivity host = MainActivity.host;
                    if (host != null) host.evaluateScript("window.__hgFeedHidden && window.__hgFeedHidden("
                            + JSONObject.quote(payload.optString("feedGeneration")) + "," + new JSONArray(hiddenPreviews) + ")");
                })
                .setNegativeButton("取消", null).create();
        previewMenu.setOnDismissListener(dialog -> previewMenu = null);
        previewMenu.show();
    }

    /**
     * 防误触锁。
     *
     * 锁上之后：单击不再出控制栏（只提示怎么解）、横划不再拖进度、竖划不再切集、
     * 系统返回键也不退出。屏幕上只留左边缘那个锁，点它才解开。
     *
     * 为什么不只藏控件：藏了控件，手势还在 —— 兜里蹭一下照样跳进度、切到下一集，
     * 这才是用户真正被咬到的地方。
     */
    private boolean locked;

    private void setLocked(boolean value) {
        if (locked == value) return;
        locked = value;
        controls.setLocked(value);
        ui.removeCallbacks(hideControls);
        if (value) {
            // 锁上：立刻浮现小锁+提示，约 2 秒后自动淡出（屏幕平时干净）。
            controls.flashLockPrompt();
        } else {
            controls.showHint("已解锁");
            setControlsVisible(true);
            // 解锁后把右侧竖排入口放回来（刷视频才显示）。
            controls.showRightRail(list.feedListMode);
        }
        controls.hideHintAfter(1800);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        ControlsHost host = new ControlsHost();
        controls = new VlcControlsView(this, host);
        rail = new VlcRail(controls, ui, bridge);
        VlcGestures gestures = new VlcGestures(this, controls, host);
        root.setBackgroundColor(0xFF000000);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (list.feedMode) {
            VlcFeedPlayback feed = new VlcFeedPlayback(this, list, payload, session, bridge, rail, controls, host);
            playback = feed;
            feed.pager.addOnItemTouchListener(gestures);
            root.addView(feed.pager);
        } else {
            VlcSinglePlayback single = new VlcSinglePlayback(this, list, payload, session, controls, host, playStartedAt);
            playback = single;
            root.addView(single.surface);
        }

        // 控制层：顶栏/底栏/进度条/倍速面板/提示/错误块 —— 全在 VlcControlsView。
        controls.attach(root, payload.optString("title", ""), !list.feedMode, gestures::onRootTouch);
        if (list.feedListMode) controls.setPreview(list.pageTitle(list.initialPosition), list.pageEpisodeCount(list.initialPosition));
        controls.setSpeedLabel(trimRate(playbackRate) + "×");
        setContentView(root);
        controls.setVisible(true);
        // 右侧竖排入口只在刷视频（FEED_LIST）形态出现；单集/SERIES 不显示。
        controls.showRightRail(list.feedListMode);
    }

    private void scheduleHide() {
        ui.removeCallbacks(hideControls);
        ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
    }

    private void setControlsVisible(boolean visible) {
        controls.setVisible(visible);
        ui.removeCallbacks(hideControls);
        MediaPlayer current = currentPlayer();
        if (visible && current != null && current.isPlaying()) scheduleHide();
    }

    private MediaPlayer currentPlayer() {
        return playback.current();
    }

    private long currentDuration() {
        return playback.duration();
    }

    private void seekBy(long delta) {
        MediaPlayer player = currentPlayer();
        if (player == null) return;
        long target = Math.max(0, player.getTime() + delta);
        long duration = currentDuration();
        if (duration > 0) target = Math.min(duration, target);
        player.setTime(target);
        controls.showHint((delta > 0 ? "快进 " : "回退 ") + Math.abs(delta / 1000) + " 秒");
        controls.hideHintSoon();
    }

    private void togglePlay() {
        MediaPlayer player = currentPlayer();
        if (player == null) {
            if (playback instanceof VlcFeedPlayback) playback.toggle(false);
            return;
        }
        boolean wasPlaying = player.isPlaying();
        playback.toggle(wasPlaying);
        if (currentPlayer() == null) return;
        controls.setPlayIcon(wasPlaying ? VlcControlsView.IconButton.PLAY : VlcControlsView.IconButton.PAUSE);
        setControlsVisible(true);
    }

    private void toggleSpeedPanel() {
        MediaPlayer player = currentPlayer();
        float current = player == null ? playbackRate : player.getRate();
        if (current <= 0.01f) current = playbackRate;
        // 面板的搭建（选项、高亮、显隐）归控制层；这边只说「现在是多少倍速」。
        controls.toggleSpeedPanel(current, RATE_CHOICES, new VlcControlsView.RatePicker() {
            @Override public void onPick(float rate) { chooseRate(rate); }
        });
        ui.removeCallbacks(hideControls);
    }

    private void chooseRate(float rate) {
        playbackRate = rate;
        MediaPlayer player = currentPlayer();
        if (player != null) player.setRate(rate);
        controls.setSpeedLabel(trimRate(rate) + "×");
        controls.hideSpeedPanel();
        controls.showHint("倍速 " + trimRate(rate) + "×");
        controls.hideHintSoon();
        scheduleHide();
    }

    private static String trimRate(float rate) {
        String text = String.format(Locale.US, "%.2f", rate);
        if (text.endsWith("0")) text = text.substring(0, text.length() - 1);
        if (text.endsWith(".0")) text = text.substring(0, text.length() - 2);
        return text;
    }

    /**
     * 播放失败的唯一收口。
     *
     * stage 说明死在哪一环，是这些报错里唯一能拿来做归因的东西：
     *   no-url          没有地址（上游解析链就没拿到）
     *   unavailable     这个包没带内置播放器（32 位机 / so 缺失）
     *   init-throw      libVLC 起不来（so 加载、建实例时 native 抛错）
     *   vlc-error       起来了但解不了（EncounteredError）
     *   alts-exhausted  feed 模式备选线路全试完了
     */
    private void showError(String stage, String code, String text) {
        errorText = text;
        controls.setSpinnerVisible(false);
        controls.setError(OfflinePlayback.isUrl(payload.optString("url")) ? text : text + "\n\n点返回可以换一个源试试。");
        controls.setMeta("播放失败");
        reportPlayFailure(stage, code, text);
    }

    private void showError(String stage, String text) {
        showError(stage, "", text);
    }

    private void reportPlayFailure(String stage, String code, String text) {
        if (playErrorReported) return;
        playErrorReported = true;
        JSONObject props = new JSONObject();
        try {
            props.put("stage", stage);
            if (code != null && code.length() > 0) props.put("code", code);
            props.put("msg", text == null ? "" : text);
            props.put("mode", VlcProgress.progressMode(list.feedMode, list.feedListMode));
            props.put("ms", (int) Math.min(Math.max(0, System.currentTimeMillis() - playStartedAt), 600000L));
            RelayTrace trace = playback.currentTrace();
            int up = trace == null ? 0 : trace.status();
            if (up > 0) props.put("up", up);
        } catch (Throwable ignored) {}
        Report.event("play", "play_error", props);
    }

    private void leaveToWebDetail() {
        if (!canLeaveToWebDetail(isFinishing(), isDestroyed())) return;
        playback.persist();
        playback.pause();
        finish();
    }

    static boolean canLeaveToWebDetail(boolean finishing, boolean destroyed) {
        return !finishing && !destroyed;
    }
}
