package com.huangguo.mobile;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;

/** 一次装载对应一条记录，预热、换线、迟到的分片不跨媒体报告错误。 */
final class RelayTrace {
    private static final LinkedHashMap<String, RelayTrace> recent = new LinkedHashMap<>();
    private static long sequence;
    final String id;
    private boolean reached;
    private String failure;
    private int code;
    private long failedAt;

    private RelayTrace(String id) { this.id = id; }

    static synchronized RelayTrace open() {
        RelayTrace trace = new RelayTrace(Long.toString(++sequence));
        recent.put(trace.id, trace);
        if (recent.size() > 32) recent.remove(recent.keySet().iterator().next());
        return trace;
    }

    static synchronized RelayTrace find(String id) { return recent.get(id); }

    synchronized void accepted() { reached = true; }

    synchronized void response(int status) {
        reached = true;
        code = status >= 400 ? status : 0;
        failure = null;
        failedAt = System.nanoTime();
    }

    synchronized void failed(Throwable error) {
        code = 0;
        failedAt = System.nanoTime();
        int proxy = AiiHttp.proxyStatus(error);
        if (!reached) failure = "本机播放通道启动失败，请重试。";
        else if (proxy != 0) failure = proxyError(proxy);
        else if (error instanceof UnknownHostException) failure = "播放服务器域名解析失败，请检查网络后重试。";
        else if (error instanceof SocketTimeoutException) failure = "取流超时，请稍后重试。";
        else if (error instanceof javax.net.ssl.SSLException) failure = "与播放服务器的安全连接失败。";
        else failure = "取流连接中断，请检查网络或代理后重试。";
    }

    private boolean fresh() { return System.nanoTime() - failedAt < 15_000_000_000L; }
    private static String proxyError(int status) {
        return status == 407 ? "系统代理需要身份验证，请检查代理设置。"
                : "系统代理连接失败（" + status + "），请检查代理地址和端口。";
    }
    synchronized int status() { return fresh() ? code : 0; }

    synchronized String message() {
        if (failure != null && fresh()) return failure;
        if (!reached) return "未连上本机播放通道，请检查代理或重试。";
        int up = status();
        if (up == 407) return proxyError(up);
        if (up == 404) return "播放地址不存在（404），请换一集或换线路。";
        if (up == 403) return "播放请求被拒绝（403），请重新获取地址。";
        if (up == 502 || up == 504) return "取流网关异常（" + up + "），请稍后重试或检查代理。";
        if (up >= 400) return "取流返回 " + up + "，请重试或换线路。";
        return "播放中断，请重试或换线路。";
    }
}
