package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 播放器封面就绪信号与点赞、收藏回读。 */
public class VlcRightRailTest {

    // ── parseBool：前端同步返回的布尔字符串 ───────────────────────

    @Test public void 解析_true与false大小写都认() {
        assertTrue(VlcRail.parseBool("true", false));
        assertTrue(VlcRail.parseBool("TRUE", false));
        assertTrue(VlcRail.parseBool(" True ", false));   // 带空白
        assertFalse(VlcRail.parseBool("false", true));
        assertFalse(VlcRail.parseBool("false", true));
    }

    /** 缺函数兜底字符串 'false' / 空 / 脏 → fallback。 */
    @Test public void 解析_脏输入走fallback() {
        assertFalse(VlcRail.parseBool("false", false));
        assertFalse(VlcRail.parseBool(null, false));
        assertTrue(VlcRail.parseBool(null, true));         // fallback 生效
        assertEquals(false, VlcRail.parseBool("", false));
        assertEquals(true, VlcRail.parseBool("undefined", true));  // 认不出→fallback
        assertEquals(false, VlcRail.parseBool("undefined", false));
    }

    @Test public void 写入未完成时继续回读_成功或超限后停止() {
        assertTrue(VlcRail.markNeedsReread(false, 0));
        assertTrue(VlcRail.markNeedsReread(false, 26));
        assertFalse(VlcRail.markNeedsReread(true, 2));
        assertFalse(VlcRail.markNeedsReread(false, 27));
    }

    @Test public void 点赞和收藏分别查询自己的就绪状态_回读不写入() {
        checkBridge(VlcRail.RailMark.LIKE, "Like", "Bookmark");
        checkBridge(VlcRail.RailMark.BOOKMARK, "Bookmark", "Like");
    }

    private static void checkBridge(VlcRail.RailMark mark, String key, String other) {
        for (boolean toggle : new boolean[]{true, false}) {
            String script = mark.script("007\"集", toggle);
            assertTrue(script.contains("window.__hgFeed" + key + "Ready(id)"));
            assertTrue(script.contains("window.__hgFeed" + (toggle ? "Toggle" + key : key + "State") + "(id)"));
            assertEquals(toggle, script.contains("Toggle"));
            assertFalse(script.contains(other));
            assertTrue(script.endsWith("(\"007\\\"集\")"));
        }
    }
}
