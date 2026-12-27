package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

/** 用实际返回记录检查逐集完播状态，覆盖同一会话内的切集和重播。 */
public class VlcFeedFinishedTest {
    private final VlcSession session = new VlcSession();

    private JSONObject record(int pos, long time) throws Exception {
        VlcPlaylist list = new VlcPlaylist(new JSONObject("{\"id\":\"001\",\"eps\":[1,2,7]}"));
        return VlcProgress.feedRecord(list, session, pos, "", time, 120_000);
    }

    @Test public void 连播第二集三十秒退出保留续播点() throws Exception {
        session.beginPlayback(0);
        session.finished(0);
        assertTrue(record(0, 120_000).getBoolean("finished"));
        session.beginPlayback(1);
        session.progress(1, 30_000);
        JSONObject next = record(1, session.resume(1, 0));
        assertEquals("feed", next.getString("mode"));
        assertEquals(2, next.getInt("episode"));
        assertEquals(30_000, next.getLong("position"));
        assertFalse(next.getBoolean("finished"));
        assertTrue(session.isFinished(0));
    }

    @Test public void 手动滑回已完播起始集从零重播且不丢邻集进度() throws Exception {
        assertEquals(45_000, session.resume(0, 45_000));
        session.finished(0);
        session.progress(0, 119_900);
        session.progress(1, 30_000);
        assertEquals(0, session.resume(0, 45_000));
        session.beginPlayback(0);
        assertEquals(0, session.resume(0, 45_000));
        session.progress(0, 12_000);
        assertFalse(record(0, session.resume(0, 0)).getBoolean("finished"));
        assertEquals(12_000, session.resume(0, 45_000));
        assertEquals(30_000, session.resume(1, 0));
    }

    @Test public void 末集看完后退出再落盘不被覆盖成没看完() throws Exception {
        session.finished(2);
        assertTrue(record(2, 120_000).getBoolean("finished"));
        JSONObject last = record(2, 0);
        assertEquals(7, last.getInt("episode"));
        assertTrue(last.getBoolean("finished"));
        session.beginPlayback(2);
        assertFalse(record(2, 0).getBoolean("finished"));
        assertEquals(0, session.resume(2, 60_000));
        session.finished(2);
        session.reset();
        assertFalse(record(2, 0).getBoolean("finished"));
        assertEquals(60_000, session.resume(2, 60_000));
    }
}
