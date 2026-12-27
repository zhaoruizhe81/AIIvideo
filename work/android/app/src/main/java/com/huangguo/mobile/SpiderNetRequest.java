package com.huangguo.mobile;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** net 的地址权限、请求参数和编解码规则。 */
final class SpiderNetRequest {

    private static final String TAG = "HG.Spider";

    static final String[] EMPTY_HOSTS = new String[0];

    final Map<String, String> headers;
    final String method;
    final String body;
    final String bodyBase64;
    final String rawContentType;
    final boolean jsonFormat;
    final String[] keep;
    private final String charsetName;

    static String requireHost(String[] hosts, String url) throws IOException {
        // 只认 https：http 在移动网络里会被运营商插页，spider 拿到的 body 就不是站点的了。
        if (!url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IOException("net 拒绝：只允许 https");
        }
        final String host = hostOf(url);
        if (!allowed(hosts, host)) {
            // 白名单是「spider 自己声明的 hosts」，不是全局表：一个源能碰哪些域名
            // 应该写在源文件里，用户看得见。
            throw new IOException("net 拒绝：主机不在白名单");
        }
        return host;
    }

    private static boolean allowed(String[] hosts, String host) {
        if (host == null || host.length() == 0) return false;
        if (hosts == null) return false;
        for (int i = 0; i < hosts.length; i++) {
            if (host.equals(hosts[i])) return true;
        }
        return false;
    }

    /**
     * evaluateJavascript 回包是 JSON：数组原样是 {@code ["a","b"]}。
     *
     * <p>包内可见是为了单测（{@code SpiderRuntimeTest}）—— 这是整个白名单链路里
     * 唯一不依赖 Android 的一段，而它错了的表现是「net 全被拒」或「什么都放行」，
     * 两种都不会崩，只会让人以为站点坏了。
     */
    static String[] parseHosts(String raw) {
        if (raw == null || raw.length() == 0 || "null".equals(raw)) return EMPTY_HOSTS;
        try {
            JSONArray arr = new JSONArray(raw);
            String[] out = new String[arr.length()];
            int n = 0;
            for (int i = 0; i < arr.length(); i++) {
                String h = arr.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if (h.length() > 0) out[n++] = h;
            }
            if (n == out.length) return out;
            String[] trimmed = new String[n];
            System.arraycopy(out, 0, trimmed, 0, n);
            return trimmed;
        } catch (Throwable e) {
            // 读不出来就按空白名单算：net 全拒。宁可拒绝，不能放行。
            // 但必须留一行 —— 否则「net 全被拒」在日志里找不到原因，和站点挂了
            // 根本分不开。
            Log.w(TAG, "hosts 解析失败，按空白名单处理：raw="
                    + (raw == null ? "null" : raw.substring(0, Math.min(200, raw.length()))));
            return EMPTY_HOSTS;
        }
    }

    static String hostOf(String url) {
        try {
            String h = new java.net.URI(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Throwable e) {
            return "";
        }
    }

    /** 在权限检查和回填查询之后解析发包参数。 */
    SpiderNetRequest(JSONObject args) throws IOException {
        headers = headersOf(args);
        method = args.optString("method", "GET").trim().toUpperCase(Locale.ROOT);
        // method 白名单：认不出来的值当场抛（和下面 parseFormat「认不出就抛」同一个
        // 约定），不能静默落成 form POST —— 源写错 method 时那是对另一个接口发的
        // 请求，对面回「参数缺失」，从响应上根本查不到这里。
        if (!"GET".equals(method) && !"POST".equals(method) && !"HEAD".equals(method)) {
            throw new IllegalArgumentException(
                    "net 拒绝：不认识的 method：" + method + "（只认 GET / POST / HEAD）");
        }
        body = args.isNull("body") ? "" : args.optString("body", "");
        // 二进制体的旁路。`body` 只能是 String（JSON 编解码的必然结果），而
        // protobuf 这类请求体过一遍 UTF-8 就被改写，所以另开一个 base64 字段，
        // 在 Java 侧解回原始字节走 AiiHttp.postRawBytes。
        // contentType 只在走这条路时生效：OkHttp 的 BridgeInterceptor 会用 body 的
        // MediaType 覆盖同名请求头，外面传 Content-Type 是无效的。
        bodyBase64 = args.optString("bodyBase64", "");
        rawContentType = args.optString("contentType", "");

        // format 在这一行就解析，**在发请求之前**：认不出来的值必须当场报错，
        // 不能等请求发出去、拿回一句「path 不能为空」再去猜。GET 上它没有意义，
        // 传了也接受（源可以用一套参数拼两种枚举），但不影响走哪条分支。
        jsonFormat = "json".equals(parseFormat(args.optString("format", "")));
        // keep 同理，解析完是一张空表就是「不回传」，不区分「没传」和「传了空数组」。
        keep = parseKeep(args.opt("keep"));
        charsetName = args.optString("charset", "");
    }

    /**
     * 解析 {@code net} 的 {@code format} 参数：空 = {@code form}（历史行为）。
     *
     * <p>返回值是<b>归一化后的小写串</b>，调用方拿它跟字面量比。认不出来的值
     * <b>抛</b>而不是回退到 form：回退的表现是「请求发出去了、对方说参数缺失」，
     * 而真正的原因是源写错了 {@code format}，这两件事从响应上分不出来。
     * 报错文案把原值带回去，一眼能看出是 {@code "form"} 少写了一个引号还是拼成了
     * {@code "jsonp"}。
     *
     * <p>只认这两个值：多一个就别扭 —— 表单和 JSON 是 POST 体仅有的两种现实形态，
     * 而 {@code multipart} 在 spider 侧没有使用场景（文件上传不在能力集里）。
     *
     * <p>包级可见是为了单测：这段不碰 Android，而它错了的表现是「静默走错编码」。
     *
     * @throws IOException 值不是 {@code form} / {@code json}
     */
    static String parseFormat(String raw) throws IOException {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        // 空就是 form：这是加 format 之前所有源的行为，一个字节都不能变。
        if (v.length() == 0 || "form".equals(v)) return "form";
        if ("json".equals(v)) return "json";
        // 文案里的原值用引号包起来：源传了 null / 数字 / 空格 时，日志上能看出边界
        // （"不认识的 format：" 后面直接跟一个空串，那种打印什么也看不出来）。
        throw new IOException("net 失败：不认识的 format：" + (raw == null ? "" : raw.trim())
                + "（只认 form / json，缺省是 form）");
    }

    /**
     * 解析 {@code net} 的 {@code keep} 参数：要回传哪些 cookie 名字。
     *
     * <p>形式很窄：<b>字符串数组</b>。字符串（{@code keep:"ga"}）也接受，当成只含一项的
     * 数组 —— 这种写法太自然了，拒绝它只会换来「源作者以为是别的错」。
     *
     * <p>空串、非字符串条目一律丢掉：留着空名字等于让 {@code cookieJar.get("")} 命中
     * 一个不存在的键，而报错时机在很远的地方（源那边拿到 {@code undefined}）。
     *
     * <p>返回 {@code String[0]} 表示「不要 cookie」，不返回 null：调用方只需要判长度，
     * 少一个 null 判断就少一个空指针的机会。
     *
     * <p>包级可见是为了单测。参数类型故意收窄成 {@link Object} 而不是 JSONObject：
     * 这样测试不用为了让 {@code opt} 生效去构造 Android 的桩，直接传
     * {@code JSONArray} / {@code String} / null 就行。
     */
    static String[] parseKeep(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return EMPTY_HOSTS;
        if (raw instanceof String) {
            String one = ((String) raw).trim();
            // 空串按「没要」处理，而不是按「要一个叫空串的 cookie」处理。
            return one.length() == 0 ? EMPTY_HOSTS : new String[]{one};
        }
        if (!(raw instanceof JSONArray)) return EMPTY_HOSTS;
        JSONArray arr = (JSONArray) raw;
        String[] out = new String[arr.length()];
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            Object item = arr.opt(i);
            // 只认字符串。数字/对象/null 全丢 —— cookie 名字本来就是字符串，
            // 收别的只会把错误推迟到拼请求头的时候。
            if (!(item instanceof String)) continue;
            String name = ((String) item).trim();
            if (name.length() == 0) continue;
            // 去重：同一个名字要两遍没有任何额外含义，而 cookieOut 那张表只有一个位置。
            boolean dup = false;
            for (int k = 0; k < n; k++) {
                if (out[k].equals(name)) { dup = true; break; }
            }
            if (!dup) out[n++] = name;
        }
        if (n == out.length) return out;
        String[] trimmed = new String[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    /**
     * 从收来的 cookie 表里挑出 {@code keep} 要的那几个。**一个都没有就返回 null。**
     *
     * <p>返回 null 而不是空 {@link JSONObject}：调用方据此决定要不要往返回值里放
     * {@code cookies} 字段。契约里「keep 为空就不带 cookies 字段」是给源看的，
     * 而「站点没下发这个 cookie」和「源没要」在源那一侧应该长得一样 ——
     * 都是 {@code undefined}，都让它走兜底值（91porn 的兜底就是 {@code ga=1}）。
     *
     * <p>值原样保留，不做任何解码或裁剪：`Set-Cookie` 的值就是站点给的那串字节，
     * 引号、base64 里的 {@code =} 都得原封不动还回去，否则带回去的标记不认。
     *
     * <p>包级可见是为了单测。
     */
    static JSONObject pickCookies(Map<String, String> jar, String[] keep) {
        if (jar == null || jar.isEmpty() || keep == null || keep.length == 0) return null;
        JSONObject out = null;
        for (int i = 0; i < keep.length; i++) {
            String name = keep[i];
            if (name == null || name.length() == 0) continue;
            String value = jar.get(name);
            // 空值也算「没收到」：站点清标记时会下发 `ga=;Max-Age=0`，
            // 把那个空串当成有效标记带回去，请求头里就是 `Cookie: ga=`，
            // 对面会当成「有标记但无效」，比不带更糟。
            if (value == null || value.length() == 0) continue;
            if (out == null) out = new JSONObject();
            try {
                out.put(name, value);
            } catch (Exception e) {
                // JSONObject.put 只在不合法的 key（null）上抛，上面已经挡过。
                // 真抛了也不能让一次 net 因为「cookie 名字怪」而失败 —— 少一个标记而已。
                Log.w(TAG, "op=net cookie 名放不进 JSON：" + e);
            }
        }
        return out;
    }

    private static Map<String, String> headersOf(JSONObject args) {
        JSONObject h = args.optJSONObject("headers");
        if (h == null || h.length() == 0) return null;
        Map<String, String> map = new LinkedHashMap<String, String>();
        Iterator<String> it = h.keys();
        while (it.hasNext()) {
            String k = it.next();
            map.put(k, h.optString(k, ""));
        }
        return map;
    }

    /**
     * 解析 {@code net} 的 {@code charset} 参数。空 = utf-8。
     *
     * <p>认不出来的名字直接报错，不做静默回退：静默退回 UTF-8 出来的是一屏乱码，
     * 而这种乱码从日志上完全看不出「是字符集错了还是站点改版了」。
     */
    Charset charset() throws IOException {
        String n = charsetName == null ? "" : charsetName.trim();
        if (n.length() == 0) return Charset.forName("UTF-8");
        try {
            return Charset.forName(n);
        } catch (IllegalArgumentException e) {
            throw new IOException("net 失败：不认识的 charset " + n);
        }
    }

    /**
     * 把表单体里的非 ASCII 字符按目标字符集转成 {@code %XX}。
     *
     * <p>为什么不是整串 {@code URLEncoder.encode}：那会把 {@code =} 和 {@code &} 也编码掉，
     * 表单结构直接没了。这里只动非 ASCII —— 它们才是编码会出错的部分，ASCII 原样放行
     * （源自己拼 body 时该转义的部分应该已经转义过了）。
     *
     * <p>UTF-8 不用处理：{@code AiiHttp.postFormRaw} 本来就用 UTF-8 把 String 转字节。
     */
    static String encodeFormBody(String body, Charset cs) {
        if (body == null || body.length() == 0) return "";
        if ("UTF-8".equalsIgnoreCase(cs.name())) return body;
        StringBuilder sb = new StringBuilder(body.length() + 32);
        int i = 0;
        while (i < body.length()) {
            int cp = body.codePointAt(i);
            if (cp < 0x80) {
                sb.append((char) cp);
            } else {
                byte[] bytes = new String(Character.toChars(cp)).getBytes(cs);
                for (int k = 0; k < bytes.length; k++) {
                    sb.append('%');
                    int b = bytes[k] & 0xFF;
                    sb.append(HEX[b >>> 4]).append(HEX[b & 0x0F]);
                }
            }
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    /** 大写十六进制表，避开 {@code String.format} 在每个字节上开一次 Formatter 的开销。 */
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
}
