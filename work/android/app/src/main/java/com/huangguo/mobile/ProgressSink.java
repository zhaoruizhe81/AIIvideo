package com.huangguo.mobile;

import org.json.JSONObject;

final class ProgressSink {

    private ProgressSink() {}

    static JSONObject report(String body, JSONObject out) {
        try {
            String query = body;
            int mark = body.indexOf('?');
            if (mark >= 0) query = body.substring(mark + 1);
            String payload = UserSource.param(query, "payload");
            if (payload.length() == 0) return UserSource.fail(out, "进度指令没有 payload");

            JSONObject record = new JSONObject(payload);
            String id = record.optString("id", "").trim();
            if (id.isEmpty()) return UserSource.fail(out, "缺少视频 ID");

            MainActivity host = MainActivity.host;
            if (host == null) return UserSource.fail(out, "Activity 不在，进度没地方存");
            AppStore store = host.store();
            if (store == null) return UserSource.fail(out, "拿不到 AppStore");

            store.recordProgress(record);
            out.put("ok", true);
            return out;
        } catch (Throwable e) {
            return UserSource.fail(out, "记进度失败：" + AiiHttp.describe(e));
        }
    }
}
