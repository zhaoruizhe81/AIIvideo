package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class BridgeCommandsTest {
    // 兼容指令必须可以在没有内容服务、账号和窗口的情况下独立应答。
    private final BridgeCommands commands = new BridgeCommands(null, null, null, null, null, null, null);

    @Test public void contentStatusIsPublicWithoutServices() throws Exception {
        JSONObject status = (JSONObject) commands.dispatch("content-status", new JSONObject());
        assertEquals("hongguo", status.getString("source"));
        assertTrue(status.getBoolean("unlocked"));
        assertFalse(status.getBoolean("needsAgeConfirmation"));
    }

    @Test public void legacyAndUnknownActionsHaveDistinctResponses() throws Exception {
        JSONObject args = new JSONObject();
        assertEquals(true, commands.dispatch("hot-ready", args));
        assertEquals(true, commands.dispatch("apply-hot-update", args));
        assertFalse(((JSONObject) commands.dispatch("check-hot-update", args)).getBoolean("enabled"));
        assertFalse(((JSONObject) commands.dispatch("hot-update-status", args)).getBoolean("enabled"));
        assertEquals(true, commands.dispatch("open-player", args));
        assertEquals("hongguo", args.getString("source"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> commands.dispatch("unknown", args));
        assertEquals("未知请求", error.getMessage());
    }
}
