package com.huangguo.mobile;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class BridgeCommandsTest {
    private final BridgeCommands commands = new BridgeCommands(null, null, null, null, null);

    @Test public void contentStatusIsPublicWithoutServices() throws Exception {
        JSONObject status = (JSONObject) commands.dispatch("content-status", new JSONObject());
        assertEquals("hongguo", status.getString("source"));
        assertTrue(status.getBoolean("unlocked"));
        assertFalse(status.getBoolean("needsAgeConfirmation"));
    }

    @Test public void removedActionsRejectInsteadOfReportingSuccess() {
        for (String action : new String[]{"hot-ready", "apply-hot-update", "check-hot-update", "hot-update-status",
                "open-player", "proxy", "speed-test", "login", "logout", "register", "account", "change-password",
                "choose-avatar", "sync", "unknown"}) {
            IllegalArgumentException error = assertThrows(action, IllegalArgumentException.class,
                    () -> commands.dispatch(action, new JSONObject()));
            assertEquals("未知请求", error.getMessage());
        }
    }

    @Test public void callbacksPreserveArrayAndBooleanTypesAndEscapeStrings() {
        assertEquals("window.NativeCallbacks.resolve(\"a\\\"b\",[\"一\\n二\"])",
                BridgeCommands.resolveScript("a\"b", new JSONArray().put("一\n二")));
        assertEquals("window.NativeCallbacks.resolve(\"id\",false)", BridgeCommands.resolveScript("id", false));
        assertEquals("window.NativeCallbacks.resolve(\"id\",\"false\")", BridgeCommands.resolveScript("id", "false"));
    }
}
