package com.huangguo.mobile;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class ReportTest {
    @Test
    public void 忽略行为事件和不匹配的错误类型() {
        assertNull(Report.errorMessage("app", "app_open", null));
        assertNull(Report.errorMessage("play", "play_start", null));
        assertNull(Report.errorMessage("play", "play_first_frame", null));
        assertNull(Report.errorMessage("play", "play_end", null));
        assertNull(Report.errorMessage("spider", "host_start", null));
        assertNull(Report.errorMessage("cover", "cover_host_trusted", null));
        assertNull(Report.errorMessage("play", "js_error", null));
    }

    @Test
    public void 仅保留排错字段() throws Exception {
        JSONObject props = new JSONObject().put("stage", "resolve").put("code", "timeout")
                .put("msg", "请求超时").put("videoId", "private-id").put("route", "private-route");
        String play = Report.errorMessage("play", "play_error", props);
        assertTrue(play.contains("resolve") && play.contains("timeout") && play.contains("请求超时"));
        assertFalse(play.contains("private-"));
        props.put("trace", "at start(app.js:12)");
        String js = Report.errorMessage("js", "js_error", props);
        assertTrue(js.contains("at start(app.js:12)"));
        assertFalse(js.contains("private-"));
    }

    @Test
    public void 中断与断连不记为桥错误() {
        assertTrue(Report.isCancellation(new java.io.InterruptedIOException("Canceled")));
        assertTrue(Report.isCancellation(new java.io.InterruptedIOException("interrupted")));
        assertTrue(Report.isCancellation(new android.os.DeadObjectException()));
        assertFalse(Report.isCancellation(new java.io.IOException("封面不是图片")));
    }
}
