package com.huangguo.mobile;

import org.junit.Test;
import static org.junit.Assert.*;

public class VlcFeedWarmupTest {
    @Test public void 只有持续推进才能预热且缓冲或卡顿立即降级() {
        VlcFeedWarmup warm = new VlcFeedWarmup();
        warm.progress(0, 100);
        warm.progress(900, 100);
        assertFalse(warm.ready(900));
        warm.progress(1000, 1100);
        assertTrue(warm.ready(1000));
        assertTrue(warm.beginAddress(3));
        assertFalse(warm.beginAddress(3));
        assertTrue(warm.ready(1100));
        assertFalse(warm.ready(2500));
        warm.progress(2700, 1200);
        assertFalse(warm.ready(2700));
        warm.progress(3700, 2200);
        assertTrue(warm.ready(3700));
        warm.buffering(true);
        assertFalse(warm.ready(3700));
        warm.progress(4700, 2300);
        warm.buffering(false);
        warm.progress(5700, 2400);
        assertFalse(warm.ready(5700));
        warm.progress(6700, 3400);
        assertTrue(warm.ready(6700));
        assertTrue(warm.beginAddress(3));
    }

    @Test public void 省流低内存计费断网或本地文件均不拉邻页() {
        assertTrue(VlcFeedWarmup.allowed(false, false, true, true, false));
        assertFalse(VlcFeedWarmup.allowed(true, false, true, true, false));
        assertFalse(VlcFeedWarmup.allowed(false, true, true, true, false));
        assertFalse(VlcFeedWarmup.allowed(false, false, false, true, false));
        assertFalse(VlcFeedWarmup.allowed(false, false, true, false, false));
        assertFalse(VlcFeedWarmup.allowed(false, false, true, true, true));
    }
}
