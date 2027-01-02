package com.huangguo.mobile;

import android.content.Context;
import android.net.Uri;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import java.util.ArrayList;

/** 一次播放请求共用一个 libVLC 实例。装载媒体时同时更新中继诊断和事件代际。 */
final class VlcMediaEngine {
    interface Listener {
        void onEvent(VlcEventGate.Binding binding, MediaPlayer mp, MediaPlayer.Event event);
    }

    private final Context context;
    private final JSONObject payload;
    private final LibVLC libVLC;
    final boolean hwDecode;
    final VlcEventGate events = new VlcEventGate();
    private final java.util.IdentityHashMap<MediaPlayer, RelayTrace> traces = new java.util.IdentityHashMap<>();

    VlcMediaEngine(Context context, JSONObject payload) {
        this.context = context.getApplicationContext();
        this.payload = payload;
        ArrayList<String> options = new ArrayList<String>();
        options.add("--no-video-title-show");
        // Android 模拟器的 Fontconfig 建库会卡住预览首帧。真机及正片仍使用原有字幕渲染。
        if (payload.has("feedList") && ("ranchu".equals(android.os.Build.HARDWARE)
                || "goldfish".equals(android.os.Build.HARDWARE))) options.add("--text-renderer=none");
        options.add("--audio-time-stretch");
        options.add("--network-caching=" + payload.optInt("cache", 1500));

        String decode = payload.optString("decode", "auto");
        hwDecode = !"sw".equals(decode);
        if (!hwDecode) options.add("--avcodec-hw=none");

        LibVLC instance;
        try {
            instance = new LibVLC(context, options);
        } catch (Throwable e) {
            // 参数被 libvlc_new 拒掉时会走到这里（它只回 0，异常消息里没有原因）。
            // 退到默认参数再试一次：宁可少几个偏好项，也别让用户对着黑屏。
            android.util.Log.w("HG.Vlc", "带参数创建失败：" + e + "，改用默认参数重试");
            instance = new LibVLC(context);
        }
        libVLC = instance;
    }

    MediaPlayer newPlayer() { return new MediaPlayer(libVLC); }
    RelayTrace trace(MediaPlayer mp) { return traces.get(mp); }

    Media media(MediaPlayer mp, String url) {
        if (OfflinePlayback.isUrl(url)) {
            traces.remove(mp);
            Uri local = OfflinePlayback.media(context, url);
            if (local == null) return null;
            Media media = new Media(libVLC, local);
            media.setHWDecoderEnabled(hwDecode, false);
            return media;
        }
        if (!VlcPageBridge.isHttpUrl(url)) throw new IllegalArgumentException("无效的播放地址");
        RelayTrace trace = RelayTrace.open();
        traces.put(mp, trace);
        Media media = new Media(libVLC, Uri.parse(VlcRelay.playbackUrl(url, trace)));
        String referer = payload.optString("referer", "");
        String agent = payload.optString("ua", "");
        if (referer.length() > 0) media.addOption(":http-referrer=" + referer);
        if (agent.length() > 0) media.addOption(":http-user-agent=" + agent);
        media.setHWDecoderEnabled(hwDecode, false);
        return media;
    }

    VlcEventGate.Binding bind(MediaPlayer mp, Media media, int pos, int generation, Listener listener) {
        // 换流期间让旧流的收尾事件失效。libVLC 默认已在主线程回调，避免再排一次队。
        events.forget(mp);
        try {
            mp.setEventListener(null);
            mp.setMedia(media);
        } finally {
            media.release();
        }
        VlcEventGate.Binding binding = events.bind(mp, pos, generation);
        mp.setEventListener(event -> listener.onEvent(binding, mp, event));
        return binding;
    }

    /** 彻底关掉一个 player：先静音再停，stop 之后 VLC 还会吐几百毫秒的尾巴。 */
    void releasePlayer(MediaPlayer mp) {
        if (mp == null) return;
        events.forget(mp);
        try { mp.setVolume(0); } catch (Throwable ignored) {}
        try { mp.setEventListener(null); } catch (Throwable ignored) {}
        try { mp.stop(); } catch (Throwable ignored) {}
        try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
        traces.remove(mp);
        try { mp.release(); } catch (Throwable ignored) {}
    }

    void close() {
        try { libVLC.release(); } catch (Throwable ignored) {}
    }
}
