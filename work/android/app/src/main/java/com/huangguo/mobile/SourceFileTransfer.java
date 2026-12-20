package com.huangguo.mobile;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import java.io.*;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** 选择文档和预览状态归主线程。确认时只安装刚才读到的字节，不重新打开外部文档。 */
final class SourceFileTransfer {
    private static final int OPEN = 7201, EXPORT = 7202, SCAN = 7203, SHOW = 7204;
    private final MainActivity activity;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String pending, token;
    private SourcePackage.Data preview;
    private int picker;
    private boolean closed;

    SourceFileTransfer(MainActivity activity) { this.activity = activity; }

    boolean request(String id, String action, JSONObject args) {
        switch (action) {
            case "source-file-open": case "source-file-export":
            case "source-file-scan": case "source-file-show":
            case "source-file-install": case "source-file-cancel":
                activity.runOnUiThread(() -> start(id, action, args));
                return true;
            default: return false;
        }
    }

    private void start(String id, String action, JSONObject args) {
        if (closed || !activity.pageReady()) return;
        if (pending != null) {
            activity.finishTransfer(id, false, "请先完成当前源文件操作");
            return;
        }
        pending = id;
        if (action.equals("source-file-install") || action.equals("source-file-cancel")) {
            if (preview == null || !args.optString("token").equals(token)) {
                finish(false, "预览已失效，请重新选择源文件");
                return;
            }
            SourcePackage.Data selected = preview;
            clearPreview();
            if (action.equals("source-file-cancel")) finish(true, null);
            else io.execute(() -> {
                try {
                    JSONObject outcome = SourcePackageStore.install(activity, selected);
                    activity.runOnUiThread(() -> finish(outcome, null));
                } catch (Exception e) { failed(e, "安装源文件失败"); }
            });
            return;
        }
        clearPreview();
        if (action.equals("source-file-scan")) {
            launch(new Intent(activity, SourceQrScanActivity.class), SCAN);
            return;
        }
        if (action.equals("source-file-show")) {
            io.execute(() -> share(args));
            return;
        }
        boolean export = action.equals("source-file-export");
        Intent intent = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType(export ? "application/octet-stream" : "*/*");
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "AIIvideo.aiisource");
        launch(intent, export ? EXPORT : OPEN);
    }

    private void launch(Intent intent, int code) {
        if (closed || !activity.pageReady()) return;
        picker = code;
        try { activity.startActivityForResult(intent, code); }
        catch (RuntimeException error) { finish(false, code == SHOW || code == SCAN
                ? "无法打开二维码页面" : "无法打开系统文件选择器"); }
    }

    private void share(JSONObject args) {
        try {
            Intent intent = new Intent(activity, SourceQrShowActivity.class);
            if (args.has("url")) {
                String url = SourceQr.checkedUrl(args.optString("url"));
                if (!url.equals(SourceConfig.activeUrl(activity))) throw new IOException("当前源已变化，请刷新后重试");
                intent.putExtra("url", url);
            } else {
                byte[] file = SourcePackage.encode(SourcePackageStore.current(activity));
                SourceQr.checkSize(file.length);
                intent.putExtra("bytes", file);
            }
            activity.runOnUiThread(() -> launch(intent, SHOW));
        } catch (Exception e) { failed(e, "生成二维码失败，请使用文件分享"); }
    }

    boolean onActivityResult(int code, int result, Intent data) {
        if (code != OPEN && code != EXPORT && code != SCAN && code != SHOW) return false;
        if (closed || code != picker || pending == null) return true;
        picker = 0;
        if (code == SHOW) { finish(true, null); return true; }
        if (result != Activity.RESULT_OK) { finish(false, null); return true; }
        if (code == SCAN) {
            io.execute(() -> scanned(data));
            return true;
        }
        Uri uri = data == null ? null : data.getData();
        if (uri == null || !"content".equals(uri.getScheme())) finish(false, "请选择有效的文档");
        else io.execute(() -> process(code, uri));
        return true;
    }

    private void scanned(Intent result) {
        try {
            if (result != null && result.hasExtra("url")) {
                String url = SourceQr.checkedUrl(result.getStringExtra("url"));
                JSONObject link = new JSONObject().put("url", url);
                activity.runOnUiThread(() -> finish(link, null));
                return;
            }
            byte[] file = result == null ? null : result.getByteArrayExtra("bytes");
            SourceQr.checkSize(file == null ? 0 : file.length);
            inspect(SourcePackage.read(new ByteArrayInputStream(file)));
        } catch (StackOverflowError e) {
            activity.runOnUiThread(() -> finish(false, "源配置嵌套过深"));
        } catch (Exception e) { failed(e, "二维码中的源文件无效"); }
    }

    private void inspect(SourcePackage.Data source) throws Exception {
        String key = UUID.randomUUID().toString();
        JSONObject info = SourcePackageStore.inspect(activity, source).put("token", key);
        activity.runOnUiThread(() -> {
            if (closed) return;
            preview = source;
            token = key;
            finish(info, null);
        });
    }

    private void process(int code, Uri uri) {
        try {
            if (code == EXPORT) {
                byte[] file = SourcePackage.encode(SourcePackageStore.current(activity));
                try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException();
                    out.write(file);
                }
                activity.runOnUiThread(() -> finish(true, null));
                return;
            }
            SourcePackage.Data source;
            try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                source = SourcePackage.read(in);
            }
            inspect(source);
        } catch (StackOverflowError e) {
            activity.runOnUiThread(() -> finish(false, "源配置嵌套过深"));
        } catch (Exception e) { failed(e, code == EXPORT ? "导出失败，请检查当前源和文件权限" : "请选择有效的 .aiisource 文件"); }
    }

    private void failed(Exception e, String fallback) {
        String reason = e instanceof IllegalArgumentException || e.getClass() == IOException.class ? e.getMessage() : null;
        activity.runOnUiThread(() -> finish(false, reason == null || reason.isEmpty() ? fallback : reason));
    }

    private void finish(Object outcome, String error) {
        String id = pending;
        pending = null;
        picker = 0;
        if (!closed && id != null) activity.finishTransfer(id, outcome, error);
    }

    private void clearPreview() { preview = null; token = null; }

    void close() {
        closed = true;
        pending = null;
        clearPreview();
        io.shutdownNow();
    }
}
