package com.huangguo.mobile;

import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.huangguo.mobile.SiteFetchDocument.quote;

/** 每个站点 WebView 的请求表和 JS 回调。只有 recv、bin 暴露给页面。 */
final class SiteFetchRequests {
    interface Sender {
        void post(Supplier<String> script, Runnable missingView);
    }

    private final Sender sender;

    SiteFetchRequests(Sender sender) {
        this.sender = sender;
    }

    /**
     * in-page fetch 等待的上限，比预热超时短 —— 盾已经过了，剩下是普通
     * 同源 XHR，不该继续占着过盾那份额外预算。
     */
    private static final long FETCH_TIMEOUT_MS = 30_000L;

    /** 回包体积上限。超过就当失败 —— 挑战页/错误页可以很大，真页面用不着。 */
    private static final int MAX_BODY = 4 * 1024 * 1024;

    /**
     * bin 通道（{@link #fetchBytes} 的字节累加）的上限。
     *
     * <p>{@link #MAX_BODY} 只看文本那条路，bin 通道没有协议层体积约束 —— 一个被
     * 误指到大文件（视频、压缩包）的地址会把整份响应堆进内存直到 OOM。分片几百
     * KB、封面几十 KB 都远够，8MB 是十倍量级的闸。
     */
    private static final int MAX_BIN_BYTES = 8 * 1024 * 1024;

    /** 在飞的 fetch，按 id 匹配回包。 */
    private final Map<String, Pending> waiting = new ConcurrentHashMap<String, Pending>();
    private final java.util.concurrent.atomic.AtomicInteger seq =
            new java.util.concurrent.atomic.AtomicInteger();
    private boolean closed;

    /** 登记和关闭互斥。投递、解码、等待都在锁外进行。 */
    private boolean send(String id, Pending pending, Supplier<String> script, long budget) throws InterruptedException, IOException {
        synchronized (this) {
            if (closed) throw new IOException("站点 WebView 已关闭。");
            waiting.put(id, pending);
        }
        try {
            sender.post(() -> waiting.get(id) == pending ? script.get() : null,
                    () -> deliver(id, new Reply(false, 0, "", "no-webview")));
            return pending.latch.await(budget, TimeUnit.MILLISECONDS);
        } finally {
            waiting.remove(id, pending);
        }
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        for (String id : waiting.keySet()) {
            deliver(id, new Reply(false, 0, "", "站点 WebView 已关闭。"));
        }
    }

    private static final class Pending {
        Reply reply;
        final CountDownLatch latch = new CountDownLatch(1);
        /**
         * 二进制请求专用：页面那边按块回调 {@code bin()}，这里累加。
         *
         * 不走 {@link #reply} 的原因很实在 —— 那条路是「JSON 里塞 body 字符串」，
         * 二进制过一轮 responseText 就被当成 UTF-8 解了，字节全毁。视频分片
         * 必须原样，所以单开一条只搬 base64、不碰文本的通道。
         */
        final java.io.ByteArrayOutputStream bin = new java.io.ByteArrayOutputStream();
        int binStatus;
    }

    /** 回包信封。字段对应页面内 fetch 的四个回包键。 */
    private static final class Reply {
        final boolean ok;
        final int status;
        final String body;
        final String error;

        Reply(boolean ok, final int status, String body, String error) {
            this.ok = ok;
            this.status = status;
            this.body = body == null ? "" : body;
            this.error = error == null ? "" : error;
        }
    }

    String fetchText(String absoluteUrl) throws Exception {
        String id = String.valueOf(seq.incrementAndGet());
        final Pending pending = new Pending();
        final String b64 = Base64.encodeToString(
                specJson(absoluteUrl).getBytes("UTF-8"), Base64.NO_WRAP);
        boolean settled = send(id, pending,
                () -> "window.__hgSiteId=" + quote(id) + ";" + String.format(FETCH_JS, quote(b64)), FETCH_TIMEOUT_MS);

        if (!settled) {
            throw new IOException("站点页面里那一次请求超时了（"
                    + (FETCH_TIMEOUT_MS / 1000) + " 秒没回）。"
                    + "网络慢的时候它会先失败一次，再进一次通常就出内容。");
        }
        Reply reply = pending.reply;
        if (reply == null || !reply.ok) {
            throw new IOException("站点页面里那一次请求失败："
                    + (reply == null ? "没回话" :
                    (reply.error.length() > 0 ? reply.error : ("HTTP " + reply.status))));
        }
        if (reply.body.length() > MAX_BODY) {
            throw new IOException("站点回了一份 " + (reply.body.length() / 1024)
                    + "KB 的东西，超出上限 —— 多半是拿到了拦截页而不是内容。");
        }
        return reply.body;
    }

    private static String specJson(String url) throws Exception {
        JSONObject spec = new JSONObject();
        spec.put("url", url);
        spec.put("method", "GET");
        return spec.toString();
    }

    /**
     * 页面内的 fetch 脚本。
     *
     * <b>为什么走页面内 fetch 而不是 Java 里发</b>：跨源会被 CORS 拦掉
     * （站点响应头有 {@code access-control-allow-origin: *}，但那只对<b>跨源</b>
     * XHR 有用，而我们要的恰恰是同源 —— 只有同源才自动带上 cf_clearance 和
     * user_uuid）。
     *
     * <b>为什么请求体传 base64</b>：列表页 HTML 可能几百 KB，拼进
     * {@code evaluateJavascript} 的源码要处理各种转义；base64 只含
     * {@code [A-Za-z0-9+/=]}，直接拼最安全。代价是 +33% 体积和一次解码，可忽略。
     *
     * <b>为什么必须走 XHR 而不是 fetch()</b>：页面里那条 CSP 禁止了 connect-src 之外的
     * 一些源，而 XHR 的 onload 拿到的 responseText 在这里够用；更重要的是 fetch()
     * 是 Promise，回包还得再包一层才能送回 Java。这里能省一层是一层。
     */
    private static final String FETCH_JS =
            "(function (b64) {"
            + "  var spec = JSON.parse(decodeURIComponent(escape(atob(b64))));"
            + "  var id = String(window.__hgSiteId || '0');"
            + "  var xhr = new XMLHttpRequest();"
            + "  xhr.open(spec.method || 'GET', spec.url, true);"
            + "  try { xhr.withCredentials = true; } catch (e) {}"
            + "  if (spec.headers) { for (var k in spec.headers) {"
            + "    try { xhr.setRequestHeader(k, spec.headers[k]); } catch (e) {} } }"
            + "  xhr.timeout = 15000;"
            + "  function done(r) {"
            + "    try {"
            + "      function b64enc(s) {"
            + "        return btoa(unescape(encodeURIComponent(s))); }"
            + "      window.__hgSiteRecv.recv(b64enc(id), b64enc(JSON.stringify(r)));"
            + "    } catch (e) {}"
            + "  }"
            + "  xhr.onload = function () {"
            + "    done({ ok: true, status: xhr.status, body: xhr.responseText }); };"
            + "  xhr.onerror = function () { done({ ok: false, status: 0, body: '', error: 'network' }); };"
            + "  xhr.ontimeout = function () { done({ ok: false, status: 0, body: '', error: 'timeout' }); };"
            + "  xhr.send(spec.body || null);"
            + "  return 1;"
            + "})(%s)";

    /**
     * 二进制取流的执行体。
     *
     * <p>故意<b>不抢 {@code fetchLock}</b>：播放时 VLC 会连着要好几个分片，
     * 串行化只会把开播拖到几秒以上。这条路是幂等的（只为拿字节，不写页面状态），
     * 并发安全；线程归属靠每次调用自带 id，不依赖 {@code window.__hgSiteId}
     * 那个全局变量（并发时会被覆盖）。
     */
    byte[] fetchBytes(String absoluteUrl) throws Exception {
        String id = String.valueOf(seq.incrementAndGet());
        final Pending pending = new Pending();
        final String b64 = Base64.encodeToString(
                absoluteUrl.getBytes("UTF-8"), Base64.NO_WRAP);
        final String js = "(function(b64,id){" + BIN_JS_BODY + "})("
                + quote(b64) + "," + quote(id) + ")";

        // 分片要等整块落地，给的时间比普通 fetch 宽一倍：236KB 实测 810ms，
        // 但网络抖动时会更久，而这里是播放链路上唯一一帧，卡住就是黑屏。
        long budget = FETCH_TIMEOUT_MS * 2;
        boolean settled = send(id, pending, () -> js, budget);

        if (!settled) {
            throw new IOException("取流超时（" + (budget / 1000) + " 秒没回）：" + absoluteUrl);
        }
        Reply reply = pending.reply;
        if (reply != null && !reply.ok) {
            throw new IOException("取流失败：" + (reply.error.length() > 0
                    ? reply.error : ("HTTP " + reply.status)));
        }
        byte[] data = pending.bin.toByteArray();
        if (pending.binStatus >= 400) {
            throw new IOException("取流被拒：HTTP " + pending.binStatus);
        }
        if (data.length == 0) {
            throw new IOException("取流回来是空的：HTTP " + pending.binStatus);
        }
        return data;
    }

    /**
     * 页面侧二进制取流脚本（只含函数体，id/url 由外面拼进去）。
     *
     * <p>为什么不用 {@code responseText}：那会把二进制当 UTF-8 解，TS 分片
     * 过一遍就废了。这里读 {@code arrayBuffer} 的 reader，按块转 base64 回传。
     *
     * <p><b>不带 credentials</b>（2026-10-18 真机踩到）：第一版写了
     * {@code credentials:'include'}，结果每一次都 {@code TypeError: Failed to fetch}。
     * 原因是 surrit 的 CORS 回的是 {@code Access-Control-Allow-Origin: *}，
     * 而浏览器规定「带凭据的跨源请求」不接受通配 —— 通配只能配
     * {@code credentials:'omit'}。去掉之后立刻 200，说明这条路压根不需要 cookie：
     * 放行我们的是浏览器栈本身，不是某个令牌。
     *
     * <p>为什么分块而不是攒完再传：{@code String.fromCharCode.apply} 参数一多
     * 就爆栈（实测 8 万参数左右），所以每块只取 8192 字节拼一次 {@code btoa}。
     * 分块还能让 Java 侧边收边攒，内存峰值只有整块大小。
     */
    private static final String BIN_JS_BODY =
            "var url=decodeURIComponent(escape(atob(b64)));"
            + "var idb=btoa(id);"
            + "function send(k,p){try{window.__hgSiteRecv.bin(idb,k,p||'')}catch(e){}}"
            + "function enc(u8){var s='',CH=8192;"
            + "  for(var i=0;i<u8.length;i+=CH){"
            + "    s+=String.fromCharCode.apply(null,u8.subarray(i,i+CH));}"
            + "  return btoa(s);}"
            + "fetch(url).then(function(r){"
            + "  if(!r.ok){send('E'+r.status,'');return;}"
            + "  if(!r.body||!r.body.getReader){"
            + "    return r.arrayBuffer().then(function(b){"
            + "      send('S'+r.status,'');send('C',enc(new Uint8Array(b)));send('Z','');});}"
            + "  var rd=r.body.getReader();send('S'+r.status,'');"
            + "  (function pump(){rd.read().then(function(x){"
            + "    if(x.done){send('Z','');return;}"
            + "    send('C',enc(x.value));pump();"
            + "  },function(e){send('X'+e,'');});})();"
            + "}).catch(function(e){send('F'+e,'');});";

    @JavascriptInterface
    public void recv(final String idB64, final String payloadB64) {
        String id;
        try {
            id = new String(Base64.decode(idB64, Base64.DEFAULT), "UTF-8");
        } catch (Throwable e) {
            return;
        }
        if (!waiting.containsKey(id)) return;
        Reply reply;
        try {
            String payload = new String(Base64.decode(payloadB64, Base64.DEFAULT), "UTF-8");
            JSONObject o = new JSONObject(payload);
            reply = new Reply(o.optBoolean("ok", false), o.optInt("status", 0),
                    o.optString("body", ""), o.optString("error", ""));
        } catch (Throwable e) {
            reply = new Reply(false, 0, "", "bad-payload");
        }
        deliver(id, reply);
    }

    /**
     * 二进制通道。页面那边每块调一次。
     *
     * <p>协议（{@code kind} 的首字符）：
     * <ul>
     *   <li>{@code S<code>} 响应头到了，<code>code</code> 是 HTTP 状态；</li>
     *   <li>{@code C} 一块数据，{@code payload} 是 base64；</li>
     *   <li>{@code Z} 正常结束；</li>
     *   <li>{@code E}/{@code X}/{@code F} 失败，{@code code}/{@code payload}
     *       里是状态码或异常名。</li>
     * </ul>
     *
     * <p><b>这个方法必须立刻返回。</b>它在 WebView 的 Java 桥线程上被调用，
     * 一阻塞就会把渲染线程一起卡住 —— 所以只做 {@code write} 到内存流，
     * 绝不碰 socket、不做 IO。
     */
    @JavascriptInterface
    public void bin(final String idB64, final String kind, final String payload) {
        if (kind == null || kind.length() == 0) return;
        String id;
        try {
            id = new String(Base64.decode(idB64, Base64.DEFAULT), "UTF-8");
        } catch (Throwable e) {
            return;
        }
        Pending p = id.length() == 0 ? null : waiting.get(id);
        if (p == null) return;
        char tag = kind.charAt(0);
        try {
            if (tag == 'S') {
                p.binStatus = Integer.parseInt(kind.substring(1).trim());
                return;
            }
            if (tag == 'C') {
                if (payload == null || payload.length() == 0) return;
                // 体积闸：base64 解出来的字节约是 payload 长度的 3/4，粗估够用。
                // 超限当场判失败并放行等待方 —— 宁可这次取流报错，不能 OOM。
                if (p.bin.size() + payload.length() / 4 * 3 > MAX_BIN_BYTES) {
                    deliver(id, new Reply(false, p.binStatus, "",
                            "取流累计超过 " + (MAX_BIN_BYTES / 1024 / 1024) + "MB 上限，中止"));
                    return;
                }
                p.bin.write(Base64.decode(payload, Base64.DEFAULT));
                return;
            }
            if (tag == 'Z') {
                deliver(id, null);
                return;
            }
            // E / X / F：把状态码或异常名塞进 reply，让上层能报出原因。
            int code = 0;
            if (tag == 'E') {
                try {
                    code = Integer.parseInt(kind.substring(1).trim());
                } catch (Throwable ignored) {
                }
            }
            deliver(id, new Reply(false, code, "",
                    tag == 'E' ? ("HTTP " + code) : kind.substring(1)));
        } catch (Throwable e) {
            deliver(id, new Reply(false, 0, "", "bin-bridge"));
        }
    }

    private synchronized void deliver(String id, Reply reply) {
        // 先移除再唤醒，关闭、重复回包、迟到的分块只有第一次终态有效。
        Pending p = waiting.remove(id);
        if (p != null) {
            p.reply = reply;
            p.latch.countDown();
        }
    }
}
