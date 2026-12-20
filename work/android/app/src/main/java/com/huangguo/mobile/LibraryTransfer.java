package com.huangguo.mobile;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;
import org.json.JSONTokener;

/** 系统文档选择器只授予本次文件的访问权，文件处理和数据库操作都在后台执行。 */
final class LibraryTransfer {
    private static final int EXPORT = 7101, IMPORT = 7102;
    static final int LIMIT = 16 * 1024 * 1024;
    private final MainActivity activity;
    private final AppStore store;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String pending;
    private int picker;
    private boolean closed;

    LibraryTransfer(MainActivity activity, AppStore store) {
        this.activity = activity;
        this.store = store;
    }

    boolean request(String id, String action) {
        boolean export = "export-data".equals(action);
        if (!export && !"import-data".equals(action)) return false;
        activity.runOnUiThread(() -> {
            if (closed || !activity.pageReady()) return;
            if (pending != null) {
                activity.finishTransfer(id, false, "请先完成当前备份或恢复");
                return;
            }
            pending = id;
            picker = export ? EXPORT : IMPORT;
            Intent intent = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
            if (export) intent.putExtra(Intent.EXTRA_TITLE, "AIIvideo.json");
            try {
                activity.startActivityForResult(intent, picker);
            } catch (RuntimeException e) {
                finish(false, "无法打开系统文件选择器");
            }
        });
        return true;
    }

    boolean onActivityResult(int code, int result, Intent data) {
        if (code != EXPORT && code != IMPORT) return false;
        if (closed || picker != code || pending == null) return true;
        picker = 0;
        Uri uri = data == null ? null : data.getData();
        if (result != Activity.RESULT_OK) finish(false, null);
        else if (uri == null || !"content".equals(uri.getScheme())) finish(false, "请选择有效的文档");
        else io.execute(() -> {
            try {
                Object outcome;
                if (code == EXPORT) {
                    byte[] bytes = encodeBackup(store.exportData());
                    try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) throw new IOException();
                        out.write(bytes);
                    }
                    outcome = true;
                } else {
                    JSONObject backup;
                    try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                        backup = readBackup(in);
                    }
                    if (Thread.currentThread().isInterrupted()) return;
                    outcome = store.importData(backup);
                }
                activity.runOnUiThread(() -> finish(outcome, null));
            } catch (BackupTooLarge e) {
                activity.runOnUiThread(() -> finish(false, "备份文件超过 16 MiB 上限"));
            } catch (Exception e) {
                activity.runOnUiThread(() -> finish(false, code == EXPORT
                        ? "请检查存储空间和文件写入权限" : "请选择完整的 AIIvideo 备份"));
            }
        });
        return true;
    }

    static final class BackupTooLarge extends IOException {}

    static byte[] encodeBackup(JSONObject backup) throws IOException {
        byte[] bytes = backup.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new BackupTooLarge();
        return bytes;
    }

    static JSONObject readBackup(InputStream in) throws Exception {
        if (in == null) throw new IOException();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (bytes.size() + n > LIMIT) throw new BackupTooLarge();
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            bytes.write(buffer, 0, n);
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        if (text.indexOf('\0') >= 0) throw new IOException();
        JSONTokener parser = new JSONTokener(text);
        Object value;
        try {
            value = parser.nextValue();
        } catch (StackOverflowError e) {
            // Android 的 JSONTokener 递归解析，文件大小限制挡不住极深的嵌套。
            throw new IOException("备份嵌套过深", e);
        }
        if (!(value instanceof JSONObject) || parser.nextClean() != 0) throw new IOException();
        return (JSONObject) value;
    }

    private void finish(Object outcome, String error) {
        String id = pending;
        pending = null;
        picker = 0;
        if (!closed && id != null) activity.finishTransfer(id, outcome, error);
    }

    void close() {
        closed = true;
        pending = null;
        io.shutdownNow();
    }
}
