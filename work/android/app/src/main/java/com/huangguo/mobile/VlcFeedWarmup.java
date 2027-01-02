package com.huangguo.mobile;

/** 只按正片的实际推进时间放行预热。邻页回包、布局和纹理到达均不重置计时。 */
final class VlcFeedWarmup {
    private static final long STABLE_MS = 900;
    private static final long STALL_MS = 1500;
    private long first = -1, last = -1, mediaTime = -1;
    private boolean buffering;
    private int attempted = -1;

    void reset() {
        first = last = mediaTime = -1;
        attempted = -1;
        buffering = false;
    }

    void buffering(boolean value) {
        if (value) reset();
        buffering = value;
    }

    void progress(long now, long time) {
        if (buffering || time < 0 || time == mediaTime) return;
        if (first < 0 || time < mediaTime || now - last >= STALL_MS) first = now;
        last = now;
        mediaTime = time;
    }

    boolean ready(long now) {
        return !buffering && first >= 0 && last - first >= STABLE_MS && !stalled(now);
    }

    boolean stalled(long now) { return last >= 0 && now - last >= STALL_MS; }

    boolean beginAddress(int target) {
        if (target == attempted) return false;
        attempted = target;
        return true;
    }

    static boolean allowed(boolean dataSaver, boolean lowMemory, boolean unmetered, boolean online,
                           boolean offlineFile) {
        return !dataSaver && !lowMemory && unmetered && online && !offlineFile;
    }
}
