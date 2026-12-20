package com.huangguo.mobile;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.Locale;

/** 错误只写本机 Logcat。 */
final class Report {
    private static final String TAG = "AIIvideo";
    private static final String[] CANCEL_WORDS = {
            "被更新的请求取代", "宿主已关闭", "排队超时", "被中断", "已取消", "取消了"
    };

    private Report() {}

    /** 覆盖安装后由主进程清理旧版设备标识和积压事件。 */
    static void install(Context context, boolean mainProcess) {
        if (!mainProcess) return;
        if (!context.deleteSharedPreferences("report")) {
            Log.w(TAG, "[清理] 旧版统计偏好删除失败");
        }
        StringBuilder failed = new StringBuilder();
        SourceConfig.wipe(new File(context.getFilesDir(), "reports"), failed);
        if (failed.length() > 0) Log.w(TAG, "[清理] 旧版事件删除失败 " + failed);
    }

    /** 缓存命中的重复错误无需再次记录。 */
    interface Once {}

    static boolean isOnce(Throwable error) {
        return error instanceof Once;
    }

    static boolean isCancellation(Throwable error) {
        if (error == null) return false;
        if (error instanceof InterruptedException) return true;
        String simple = error.getClass().getSimpleName();
        if ("DeadObjectException".equals(simple) || "ConnectionShutdownException".equals(simple)) {
            return true;
        }
        String message = error.getMessage() == null ? "" : error.getMessage().trim();
        // 包装文案可能同时包含取消词和真正的失败原因。网络超时也属于失败。
        if (message.contains("；原始失败") || error instanceof SocketTimeoutException) return false;
        if (error instanceof InterruptedIOException) {
            String lower = message.toLowerCase(Locale.US);
            return message.isEmpty() || lower.contains("interrupt")
                    || lower.contains("cancel") || lower.contains("socket closed");
        }
        for (String word : CANCEL_WORDS) {
            if (message.contains(word)) return true;
        }
        return false;
    }

    static void crash(Throwable error, String where) {
        Log.e(TAG, "[崩溃] " + where, error);
    }

    static void bridgeFailure(String command, Exception error, long elapsedMs) {
        if (!isCancellation(error)) Log.w(TAG, "[桥接] " + command + " " + elapsedMs + "ms", error);
    }

    static void fromFrontend(JSONObject payload) {
        if (payload == null) return;
        event(payload.optString("kind", "js"), payload.optString("name"), payload.optJSONObject("props"));
    }

    static void event(String kind, String name, JSONObject props) {
        String message = errorMessage(kind, name, props);
        if (message != null) Log.w(TAG, message);
    }

    static String errorMessage(String kind, String name, JSONObject props) {
        boolean js = "js".equals(kind) && "js_error".equals(name);
        boolean play = "play".equals(kind) && "play_error".equals(name);
        if (!js && !play) return null;
        String prefix = js ? "[JS]" : "[播放]";
        if (props == null) return prefix;
        String trace = props.optString("trace", "");
        return prefix + " " + props.optString("stage", "") + " " + props.optString("code", "")
                + " " + props.optString("msg", "") + (trace.isEmpty() ? "" : "\n" + trace);
    }
}
