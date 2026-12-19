package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 播放器封面就绪信号与收藏回读。 */
public class VlcRightRailTest {

    // ── parseBool：前端同步返回的布尔字符串 ───────────────────────

    @Test public void 解析_true与false大小写都认() {
        assertTrue(VlcPlayerActivity.parseBool("true", false));
        assertTrue(VlcPlayerActivity.parseBool("TRUE", false));
        assertTrue(VlcPlayerActivity.parseBool(" True ", false));   // 带空白
        assertFalse(VlcPlayerActivity.parseBool("false", true));
        assertFalse(VlcPlayerActivity.parseBool("false", true));
    }

    /** 缺函数兜底字符串 'false' / 空 / 脏 → fallback。 */
    @Test public void 解析_脏输入走fallback() {
        assertFalse(VlcPlayerActivity.parseBool("false", false));
        assertFalse(VlcPlayerActivity.parseBool(null, false));
        assertTrue(VlcPlayerActivity.parseBool(null, true));         // fallback 生效
        assertEquals(false, VlcPlayerActivity.parseBool("", false));
        assertEquals(true, VlcPlayerActivity.parseBool("undefined", true));  // 认不出→fallback
        assertEquals(false, VlcPlayerActivity.parseBool("undefined", false));
    }

    @Test public void 写入未完成时继续回读_成功或超限后停止() {
        assertTrue(VlcPlayerActivity.bookmarkNeedsReread(false, 0));
        assertTrue(VlcPlayerActivity.bookmarkNeedsReread(false, 2));
        assertFalse(VlcPlayerActivity.bookmarkNeedsReread(true, 2));
        assertFalse(VlcPlayerActivity.bookmarkNeedsReread(false, 27));
    }
}
