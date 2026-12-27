package com.huangguo.mobile;

import android.content.Context;

import java.io.IOException;

import static com.huangguo.mobile.SiteFetchDocument.quote;
import static com.huangguo.mobile.SiteFetchWebView.hostOf;
import static com.huangguo.mobile.SiteFetchWebView.log;
import static com.huangguo.mobile.SiteFetchWebView.looksLikeChallenge;

/** 一次导航的空白页确认、目标地址校验和稳定采样必须一起执行。 */
final class SiteFetchPage {
    private SiteFetchPage() {}

    /** 导航抓页面的上限。挑战 + 400KB 页面，走远程节点要给够。 */
    private static final long NAV_TIMEOUT_MS = 35_000L;

    /**
     * 页面「稳定」的下限：complete 之后至少还要静这么一小段时间才收工。
     *
     * <p>站点在 complete 之后才灌内容（Alpine x-init、懒加载换图），一到 complete
     * 就抄 outerHTML 拿到的是壳 —— 见下方 read 的采样说明。
     */
    private static final long SETTLE_MS = 1_200L;

    /** 等「稳定」的上限：一直在变的页面也得交出去，不能拖满整个导航预算。 */
    private static final long SETTLE_MAX_MS = 10_000L;

    /**
     * 发 target 前等 about:blank 落地的上限。
     *
     * <p>2026-10-31 审查发现：连发两条 loadUrl 时，第二条会把还没 commit 的第一条
     * 顶掉 —— 从发 target 到目标页 commit 的整个窗口里，当前文档仍是上一份（往往
     * 就是 warmup 列表页：complete、长度稳定），下面的 settle 采样按「4 次长度
     * 不变」约 2 秒就把它当成目标内容收走。所以发 target 前先轮询确认 outerHTML
     * 缩到 512 以下；等不到就不往下走 —— 空白没确认，后面的 URL 校验也分不清
     * 「没清干净的旧文档」和「站内跳转后的文档」（两者都是同 host 不同 path）。
     */
    private static final long BLANK_WAIT_MS = 5_000L;

    /** 跳转后的文档算「稳定」的下限（跟主采样同一个节奏：4 次 × 400ms）。 */
    private static final int FOREIGN_STABLE_HITS = 4;

    /**
     * 盾后站点抓页面的主路：<b>导航过去，把 document 的 HTML 读回来</b>。
     *
     * <p>为什么不再用页面内 XHR（2026-10-19 真机，连续三轮实测）：过盾之后
     * 页面自己还在拉 12 张封面和一堆广告脚本，主线程和下行都被占着；紧接着
     * 发的那次同源 XHR 抢不到执行机会，{@code onload}/{@code onerror}/
     * {@code ontimeout} 一个都不回，30 秒硬超时 —— 日志里就是「页面内那一次
     * 请求超时了」。而 {@code onPageFinished} 恰好在超时之后才来，说明页面
     * 根本没闲着。
     *
     * <p>导航这条路把问题反过来了：浏览器会<b>取消</b>当前页的其它加载去导航，
     * 目标文档加载完 {@code readyState} 就是 {@code complete}，直接读
     * {@code document.documentElement.outerHTML} 即可。clearance 是 cookie，
     * 导航过去照样带着，所以目标页不会再要一次挑战。
     */
    static String read(SiteFetchDocument page, String absoluteUrl) throws Exception {
        page.load("about:blank");
        // 等 about:blank 真的落地再发 target（理由见 BLANK_WAIT_MS 的注释：
        // 第二条 loadUrl 会顶掉还没 commit 的第一条，旧文档会被 settle 采样
        // 当成目标内容收走 —— 那正是「抓回来的页面解析不出卡片」的一类根因）。
        long blankDeadline = System.currentTimeMillis() + BLANK_WAIT_MS;
        boolean blankConfirmed = false;
        while (System.currentTimeMillis() < blankDeadline) {
            page.pause(200);
            String len = page.eval(
                    "(function(){var h=document.documentElement;"
                            + "return h?String(h.outerHTML.length):'';})()");
            int n = parseIntSafe(len, -1);
            if (n >= 0 && n < 512) {
                blankConfirmed = true;
                break;
            }
        }
        if (!blankConfirmed) {
            throw new IOException("上一份文档没有卸载干净（"
                    + (BLANK_WAIT_MS / 1000) + " 秒没等到空白页，渲染线程多半被占住），"
                    + "这次抓取放弃：" + hostOf(absoluteUrl));
        }
        page.load(absoluteUrl);

        // 采样只认「地址对得上目标」的文档：跳转（挑战通过后的重定向、年龄
        // 确认页）会把文档落到别的 path 上，那种样本不计入 stable —— 不然
        // 两份不同页面的长度碰巧接近时，计数会串着涨。
        final String targetHost = hostOf(absoluteUrl);
        final String targetPath = pathOf(absoluteUrl);

        long deadline = System.currentTimeMillis() + NAV_TIMEOUT_MS;
        String html = "";
        // 读到内容 ≠ 页面已经长完。
        //
        // 2026-10-19 真机账：同一条链路抓回来的字节数在 167580 / 183982 /
        // 193753 / 382494 之间跳，而参考页（fixtures）是 423841 字节、12 张
        // class="thumbnail group" 卡片。小的那几次 spider 全报「没解析到卡片」——
        // 不是源写坏了，是我们在 readyState=complete 那一瞬间就把 outerHTML
        // 抄下来了：complete 只保证文档加载完，后面站点自己还要往里灌内容
        // （Alpine 那套 x-init 拉列表、懒加载换图）。抄早了拿到的是壳。
        //
        // 所以判据从「读全了」改成「不再变了」：连续 STABLE_HITS 次采样长度一致
        // 才收工；期间页面还在长就继续等。SETTLE_MS 是下限 —— 刚 complete 的
        // 那一下页面必然「稳定」（还没开始变），不等这一小段就会抓早。
        long settleBegan = 0;
        int lastLen = -1;
        int stable = 0;
        // 跳转后的文档（地址对不上目标）单独计稳定：站点自己决定落的地址就是
        // 该交的内容，不能因为它对不上目标 path 就拖满整个导航预算。
        int foreignLen = -1;
        int foreignStable = 0;
        while (System.currentTimeMillis() < deadline) {
            page.pause(400);
            String probe = page.eval(pageProbeJs(targetHost, targetPath));
            if (probe.length() == 0) continue;      // 还没 complete
            if (probe.charAt(0) == 'B') {
                // complete 但还是空白/太小：多半是跳转途中的过场文档。
                // 文档换了，上一份的采样进度全部作废。
                settleBegan = 0;
                lastLen = -1;
                stable = 0;
                foreignLen = -1;
                foreignStable = 0;
                continue;
            }
            boolean matched = probe.charAt(0) != 'M';
            int n = matched ? parseIntSafe(probe, -1) : parseIntSafe(probe.substring(1), -1);
            if (n < 512) continue;          // 还没渲染出东西
            if (!matched) {
                // 地址对不上目标：不计入 stable，也不读全文（省一次大字符串往返）。
                // 但跳转后的页面自己稳定下来时，按「跳转结果」交出。
                settleBegan = 0;
                lastLen = -1;
                stable = 0;
                html = "";
                final int ftol = Math.max(80, foreignLen / 50);
                if (foreignLen > 0 && Math.abs(n - foreignLen) <= ftol) {
                    foreignStable++;
                } else {
                    foreignStable = 0;
                }
                foreignLen = n;
                if (foreignStable >= FOREIGN_STABLE_HITS) {
                    html = page.eval("document.documentElement.outerHTML");
                    log("目标发生跳转，按跳转后的页面返回 " + html.length() + " 字节 " + targetHost);
                    break;
                }
                continue;
            }
            // 地址对上了：跳转计数作废，回到主采样。
            foreignLen = -1;
            foreignStable = 0;
            if (settleBegan == 0) settleBegan = System.currentTimeMillis();
            String current = page.eval("document.documentElement.outerHTML");
            if (current.length() < n * 9 / 10) continue;   // 读取过程被改写，重来
            // 长度一致才算一次「稳定」；差多少算变？小改（一个数字、一个时间戳）
            // 不该拖住我们，所以给 2% 或 80 字节的容差。
            final int tol = Math.max(80, lastLen / 50);
            if (lastLen > 0 && Math.abs(current.length() - lastLen) <= tol) {
                stable++;
            } else {
                stable = 0;
            }
            lastLen = current.length();
            final long settledFor = settleBegan == 0 ? 0 : System.currentTimeMillis() - settleBegan;
            if (stable >= 4 || settledFor > SETTLE_MAX_MS) {
                // 4 次 × 400ms ≈ 1.6 秒没再变；或者等了 10 秒还在长（广告轮播、
                // 计数动画这类永远在变的页面）—— 那样也得交，不能一直等到 NAV 上限。
                html = current;
                break;
            }
            if (html.length() == 0) html = current;   // 兜底：至少有得交
            // 下限没到之前不许走「兜底」那条退出，继续等它长。
            if (settleBegan != 0 && System.currentTimeMillis() - settleBegan < SETTLE_MS) {
                html = "";
            }
        }
        if (html.length() == 0) {
            // 兜底：能走到这说明一直没长完。空白在发车前已确认过，当前文档必然
            // 是 target 或它的跳转结果，不会是上一份页面。
            html = page.eval("document.documentElement.outerHTML");
        }
        if (html.length() == 0) {
            throw new IOException("导航到站点页面后没读到内容（"
                    + (NAV_TIMEOUT_MS / 1000) + " 秒）：" + targetHost);
        }
        return html;
    }

    /** 只取 path（尾斜杠归一，和 pageProbeJs 里对 document.URL 的处理一致）。 */
    private static String pathOf(String url) {
        String p = "/";
        try {
            p = new java.net.URI(url).getRawPath();
        } catch (Throwable e) {
            p = "/";
        }
        if (p == null || p.length() == 0) p = "/";
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    /** parseInt 的不抛版本：探针回包脏了按 fallback 算，不中断采样循环。 */
    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable bad) {
            return fallback;
        }
    }

    /**
     * 采样探针：一次往返同时带回「文档地址是否对得上目标」和 outerHTML 长度。
     *
     * <p>返回值：{@code ''} = 还没 complete；{@code 'B'} = complete 但 outerHTML
     * 还小（空白/过场）；{@code 'M'+长度} = 地址对不上目标（跳转或旧文档）；
     * 纯数字 = 地址对得上。host/path 比对用 {@code <a>} 元素解析，老内核也有。
     */
    private static String pageProbeJs(String host, String path) {
        return "(function(){"
                + "if(document.readyState!=='complete')return '';"
                + "var h=document.documentElement;"
                + "if(!h)return '';"
                + "var n=h.outerHTML.length;"
                + "if(n<512)return 'B';"
                + "var a=document.createElement('a');a.href=document.URL;"
                + "var p=a.pathname;"
                + "if(p.length>1&&p.charAt(p.length-1)==='/')p=p.substring(0,p.length-1);"
                + "return (String(a.host).toLowerCase()===" + quote(host)
                + "&&p===" + quote(path) + ")?String(n):('M'+n);"
                + "})()";
    }

    /**
     * 这一页到底是什么形状 —— 只有字节数判断不了。
     *
     * <p>2026-10-19 现场：过盾成功、抓到 183982 字节、回填也命中了，spider 却报
     * 「没解析到卡片」。字节数一样能是「挑战已过但列表还没渲染」的那种半成品页，
     * 所以把卡片数、链接数、正文长度一并打出来，和源的切分正则对齐着看。
     */
    private static String describePage(String html) {
        if (html == null || html.length() == 0) return "空";
        final java.util.regex.Matcher m = CARD_DIV.matcher(html);
        int cards = 0;
        while (m.find()) cards++;
        final java.util.regex.Matcher a = LINK_A.matcher(html);
        int links = 0;
        while (a.find()) links++;
        return "卡片=" + cards + " 链接=" + links
                + " 含thumbnail=" + (html.indexOf("thumbnail") >= 0)
                + " 挑战特征=" + looksLikeChallenge(html)
                + " head=" + html.substring(0, Math.min(120, html.length())).replace('\n', ' ');
    }

    private static final java.util.regex.Pattern CARD_DIV =
            java.util.regex.Pattern.compile("<div\\b[^>]*\\bclass\\s*=\\s*\"[^\"]*\\bthumbnail\\b");

    private static final java.util.regex.Pattern LINK_A =
            java.util.regex.Pattern.compile("<a\\b[^>]*\\bhref\\s*=");

    /**
     * 把过盾拿到的页面落一份盘（files/site-dump/，最多留 8 份）。
     *
     * <p>为什么要留：解析失败时唯一能回答「是站点改版还是拿到半成品页」的就是原文，
     * 而这份原文只有过盾那条路拿得到（okhttp 拿不到、curl 也拿不到）。留在手机上
     * 才能 adb pull 出来对照源的正则。
     */
    static void dumpPage(Context ctx, String url, String html) {
        try {
            if (ctx == null || html == null || html.length() == 0) return;
            final java.io.File dir = new java.io.File(ctx.getFilesDir(), "site-dump");
            if (!dir.exists() && !dir.mkdirs()) return;
            final java.io.File[] old = dir.listFiles();
            if (old != null && old.length >= 8) {
                java.util.Arrays.sort(old, new java.util.Comparator<java.io.File>() {
                    @Override
                    public int compare(java.io.File x, java.io.File y) {
                        return Long.compare(x.lastModified(), y.lastModified());
                    }
                });
                for (int i = 0; i <= old.length - 8; i++) old[i].delete();
            }
            final String name = System.currentTimeMillis() + "-"
                    + hostOf(url).replaceAll("[^A-Za-z0-9.-]", "_") + ".html";
            final java.io.File out = new java.io.File(dir, name);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
            try {
                fos.write(html.getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
            log("页面已落盘 " + out.getAbsolutePath() + "（" + html.length() + " 字节）");
        } catch (Throwable e) {
            log("页面落盘失败：" + e);
        }
    }
}
