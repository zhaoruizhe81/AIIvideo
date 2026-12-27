package com.huangguo.mobile;

import org.videolan.libvlc.MediaPlayer;

/** 每份播放参数只有一个活动会话。关闭时释放本会话的播放器，最后由宿主释放引擎。 */
interface VlcPlayback {
    void start(VlcMediaEngine engine);
    void resume();
    void pause();
    void resize();
    void toggle(boolean wasPlaying);
    void persist();
    void close();

    MediaPlayer current();
    long duration();
    int position();
    RelayTrace currentTrace();
}
