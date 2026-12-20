package com.huangguo.mobile;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.ProxyInfo;

import java.net.InetAddress;
import java.util.List;
import java.util.Objects;

/** 主进程和 Spider 各自监听默认网络。只淘汰空闲连接，保留正在播放的流。 */
final class NetworkChanges extends ConnectivityManager.NetworkCallback {
    private Network active;
    private List<InetAddress> servers;
    private ProxyInfo proxy;

    static void observe(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        try {
            cm.registerDefaultNetworkCallback(new NetworkChanges());
        } catch (RuntimeException e) {
            AiiHttp.log("stage=network_watch error=" + e.getClass().getSimpleName());
        }
    }

    @Override public synchronized void onAvailable(Network network) {
        if (network.equals(active)) return;
        boolean replaced = active != null;
        active = network;
        servers = null;
        proxy = null;
        if (replaced) reset("switched");
    }

    @Override public synchronized void onLinkPropertiesChanged(Network network, LinkProperties link) {
        if (!network.equals(active)) return;
        boolean changed = servers != null && (!servers.equals(link.getDnsServers())
                || !Objects.equals(proxy, link.getHttpProxy()));
        servers = new java.util.ArrayList<>(link.getDnsServers());
        proxy = link.getHttpProxy();
        if (changed) reset("route_changed");
    }

    @Override public synchronized void onLost(Network network) {
        if (!network.equals(active)) return;
        active = null;
        reset("lost");
    }

    private static void reset(String reason) {
        AiiHttpDns.networkChanged();
        AiiHttp.clearConnections();
        MediaProxy.networkChanged();
        AiiHttp.log("stage=network_changed reason=" + reason);
    }
}
