package com.huangguo.mobile;

import android.content.Context;
import android.net.Uri;

import java.io.File;

/** 页面只持有下载编号，文件位置和完成状态由下载仓库决定。 */
final class OfflinePlayback {
    static final String MISSING = "下载文件已失效，请重新下载。";
    static final String FAILED = "本地视频播放失败，请检查下载文件或重新下载。";

    private OfflinePlayback() {}

    static boolean isUrl(String url) {
        return OfflineStore.key(url) != null;
    }

    static Uri media(Context context, String url) {
        File file = OfflineStore.media(context, url);
        if (file == null || !file.isAbsolute()) return null;
        String name = file.getName();
        if (!"video.mp4".equals(name) && !"index.m3u8".equals(name)) return null;
        // 保留清单所在目录，供 VLC 解析下载器生成的相对分片地址。
        return Uri.fromFile(file);
    }
}
