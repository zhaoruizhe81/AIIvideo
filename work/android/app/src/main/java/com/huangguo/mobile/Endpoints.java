package com.huangguo.mobile;

import java.util.ArrayList;
import java.util.List;

/** APK 更新清单和安装包的公开下载地址。 */
final class Endpoints {
    private Endpoints() {}

    private static final String AKAMS_A = "https://gh.dpik.top";
    private static final String AKAMS_B = "https://gh-proxy.com";
    // 2.x 与 3.x 的发布证书不同，旧版继续读取原清单，避免提示无法覆盖的更新。
    private static final String RAW_UPDATE =
            "https://raw.githubusercontent.com/zhaoruizhe81/AIIvideo/main/android-update-v3.json";
    static final String UPDATE_MANIFEST = "[\""
            + AKAMS_A + "/" + RAW_UPDATE + "\",\""
            + AKAMS_B + "/" + RAW_UPDATE + "\",\""
            + RAW_UPDATE + "\"]";

    /** 清单未指定下载地址时，从 GitHub Releases 派生候选地址。 */
    static String releaseUrl(String tag, String apkName) {
        return "https://github.com/zhaoruizhe81/AIIvideo/releases/download/" + tag + "/" + apkName;
    }

    static List<String> mirrorsOf(String url) {
        List<String> urls = new ArrayList<>(3);
        if (url == null || url.isEmpty()) return urls;
        if (url.startsWith("https://raw.githubusercontent.com/") || url.startsWith("https://github.com/")) {
            urls.add(AKAMS_A + "/" + url);
            urls.add(AKAMS_B + "/" + url);
        }
        urls.add(url);
        return urls;
    }
}
