package com.huangguo.mobile;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;

/** 只对明确的回环地址例外。外部请求（包括重定向）逐次读取系统代理和 PAC。 */
final class RelayRoutes extends ProxySelector {
    static boolean loopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "[::1]".equals(host) || "::1".equals(host)
                || (host != null && host.startsWith("127.")
                && host.matches("127(\\.(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}"));
    }

    @Override public List<Proxy> select(URI uri) {
        ProxySelector system = ProxySelector.getDefault();
        if (loopback(uri.getHost()) || system == null || system == this) return Collections.singletonList(Proxy.NO_PROXY);
        return system.select(uri);
    }

    @Override public void connectFailed(URI uri, SocketAddress address, IOException error) {
        ProxySelector system = ProxySelector.getDefault();
        if (system != null && system != this && !loopback(uri.getHost())) system.connectFailed(uri, address, error);
    }
}
