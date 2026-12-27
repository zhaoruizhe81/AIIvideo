package com.huangguo.mobile;

import android.util.Base64;

import java.io.IOException;
import java.util.concurrent.Semaphore;

/** 每个宿主的图片文档独立串行读取，清空任务入队后才允许读取下一张。 */
final class SiteFetchImage {
    /** 图片通道等解码的上限。封面几十 KB，慢网也就几秒。 */
    private static final long IMAGE_TIMEOUT_MS = 12_000L;

    private final SiteFetchDocument image;
    private final Semaphore imageLock = new Semaphore(1, true);

    SiteFetchImage(SiteFetchDocument image) {
        this.image = image;
    }

    /**
     * 把图片当页面 navigate 过去，再用 canvas 把像素读回来。
     *
     * <p>存在的理由（2026-10-19 真机实测三条路都断了）：
     * <ul>
     *   <li>okhttp 取 {@code fourhoi.com} 的封面 → 失败；</li>
     *   <li>站点页里 {@code fetch()} 它 → 跨源没 ACAO，{@code TypeError: Failed to fetch}；</li>
     *   <li>站点页里 {@code new Image()} → 被站点 CSP 的 img-src 拦（CDP 报 blockedReason=csp）；</li>
     *   <li>主页面（appassets）里 {@code new Image()} → {@code net::ERR_BLOCKED_BY_ORB}。</li>
     * </ul>
     * 导航是唯一不受 CSP / ORB 管辖的加载方式：整份文档就是那张图，图片成了同源
     * 资源，canvas 画上去不 taint，{@code toDataURL} 能读。
     *
     * <p>返回原始图片字节（JPEG 重编码后的）。失败抛 IOException，上层照常降级成占位字。
     */
    byte[] read(String absoluteUrl) throws Exception {
        SiteFetchWebView.acquire(imageLock, "图片通道排队超时。");
        try {
            image.load(absoluteUrl);

            // 等图片解码完成。不能只等 onPageFinished —— 图片文档的 finish 早于
            // 解码，那时 naturalWidth 还是 0，canvas 会画出空白。
            long deadline = System.currentTimeMillis() + IMAGE_TIMEOUT_MS;
            boolean ready = false;
            while (System.currentTimeMillis() < deadline) {
                image.pause(300);
                String probe = image.eval("(function(){var im=document.images&&document.images[0];"
                        + "return im&&im.complete&&im.naturalWidth>0?'Y':'N';})()");
                if ("Y".equals(probe)) { ready = true; break; }
            }
            if (!ready) {
                String ct = image.eval("String(document.contentType||'')");
                throw new IOException("图片没加载出来（contentType=" + ct + "）：" + absoluteUrl);
            }

            String data = image.eval("(function(){var im=document.images[0];"
                    + "try{var c=document.createElement('canvas');"
                    + "c.width=im.naturalWidth;c.height=im.naturalHeight;"
                    + "c.getContext('2d').drawImage(im,0,0);"
                    + "return c.toDataURL('image/jpeg',0.92).split(',')[1]||'';}"
                    + "catch(e){return 'E'+e;}})()");
            if (data == null || data.length() == 0) {
                throw new IOException("图片读不出像素：" + absoluteUrl);
            }
            if (data.charAt(0) == 'E') {
                throw new IOException("图片读像素失败：" + data.substring(1));
            }
            return Base64.decode(data, Base64.DEFAULT);
        } finally {
            // 导航下一个地址前先清空，避免上一张的像素被当成这一张。
            try {
                image.load("about:blank");
            } finally {
                imageLock.release();
            }
        }
    }
}
