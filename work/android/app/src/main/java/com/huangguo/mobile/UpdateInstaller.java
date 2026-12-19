package com.huangguo.mobile;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;
import androidx.core.content.FileProvider;
import java.io.File;

/** 下载在更新线程执行，权限页和系统安装器的状态只在主线程处理。 */
final class UpdateInstaller {
    private static final int INSTALL_PACKAGE = 7102;
    private final MainActivity activity;
    private File awaitingPermission;

    UpdateInstaller(MainActivity activity) {
        this.activity = activity;
    }

    void download(UpdateManager updates) throws Exception {
        File apk = updates.download(percent -> activity.postScript(
                "window.hgUpdateProgress && window.hgUpdateProgress(" + percent + ")"));
        activity.runOnUiThread(() -> install(apk, false));
    }

    void onResume() {
        if (awaitingPermission == null) return;
        File apk = awaitingPermission;
        awaitingPermission = null;
        install(apk, true);
    }

    private void install(File apk, boolean returningFromSettings) {
        if (!activity.pageReady()) return;
        if (apk == null) {
            activity.evaluateScript("window.hgUpdateFailed && window.hgUpdateFailed()");
            return;
        }
        try {
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                if (returningFromSettings) {
                    activity.evaluateScript("window.hgUpdateInstallPermissionDenied && window.hgUpdateInstallPermissionDenied()");
                    return;
                }
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
                awaitingPermission = apk;
                return;
            }
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
            Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(Intent.EXTRA_RETURN_RESULT, true);
            activity.startActivityForResult(intent, INSTALL_PACKAGE);
        } catch (RuntimeException error) {
            Log.e("AIIvideo", "打开安装权限页或系统安装程序失败", error);
            installError();
        }
    }

    boolean onActivityResult(int requestCode, int resultCode) {
        if (requestCode != INSTALL_PACKAGE) return false;
        if (resultCode == Activity.RESULT_CANCELED) {
            activity.evaluateScript("window.hgUpdateInstallCancelled && window.hgUpdateInstallCancelled()");
        } else if (resultCode != Activity.RESULT_OK) {
            installError();
        }
        return true;
    }

    private void installError() {
        activity.evaluateScript("window.hgUpdateInstallError && window.hgUpdateInstallError()");
    }
}
