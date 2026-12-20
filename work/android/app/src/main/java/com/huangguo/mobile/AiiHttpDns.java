package com.huangguo.mobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

/** 源配置的 hosts 优先，显式启用 DoH 时才查询，缺省及失败时用系统 DNS。 */
final class AiiHttpDns {
    private static volatile Context appContext;
    private static final DohResolver DOH = new DohResolver(new OkHttpClient(), () -> {
        Context context = appContext;
        return context == null ? null : context.getSharedPreferences("aii-dns", Context.MODE_PRIVATE);
    });

    static void init(Context context) {
        if (context != null && appContext == null) appContext = context.getApplicationContext();
    }

    static void networkChanged() {
        DOH.networkChanged();
    }

    static Dns dns(SiteProfile profile) {
        return new SmartDns(profile, Dns.SYSTEM, DOH);
    }

    static String identity(Dns dns) {
        if (dns instanceof SmartDns) {
            SiteProfile p = ((SmartDns) dns).profile;
            return "SmartDns:" + (p == null ? "" : p.fingerprint);
        }
        return dns.getClass().getName();
    }

    static final class SmartDns implements Dns {
        private final SiteProfile profile;
        private final Dns system;
        private final DohResolver resolver;

        SmartDns(SiteProfile profile, Dns system, DohResolver resolver) {
            this.profile = profile;
            this.system = system;
            this.resolver = resolver;
        }

        @Override public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            // OkHttp 也可能在这里解析本机代理。数字地址和回环名称不交给源配置。
            if (RelayRoutes.loopback(hostname) || "localhost.".equalsIgnoreCase(hostname)
                    || hostname.indexOf(':') >= 0 || V4.matcher(hostname).matches()) return system.lookup(hostname);
            JSONObject hosts = profile == null ? null : profile.object("hosts");
            List<InetAddress> pinned = addresses(hosts == null ? null : hosts.optJSONArray(hostname));
            JSONObject doh = profile == null ? null : profile.object("doh");
            JSONArray servers = doh != null && doh.optBoolean("enabled", false)
                    ? doh.optJSONArray("servers") : null;
            if (servers != null && servers.length() > 0) {
                // 有钉 IP 时只追加现成的候选，冷缓存由本次查询在后台填充。
                List<InetAddress> resolved = resolver.lookup(profile.fingerprint, hostname, servers, pinned.isEmpty());
                if (pinned.isEmpty() && !resolved.isEmpty()) return resolved;
                for (InetAddress address : resolved) if (!pinned.contains(address)) pinned.add(address);
            }
            if (!pinned.isEmpty()) return pinned;
            CatalogBudget budget = CatalogBudget.current();
            if (Thread.currentThread().isInterrupted() || (budget != null && budget.remainingMs() == 0)) {
                throw new UnknownHostException("解析预算已耗尽");
            }
            return system.lookup(hostname);
        }
    }

    static List<InetAddress> addresses(JSONArray ips) {
        if (ips == null) return Collections.emptyList();
        List<InetAddress> out = new ArrayList<>();
        for (int i = 0; i < ips.length(); i++) {
            InetAddress address = literal(ips.optString(i, "").trim());
            if (address != null && !out.contains(address)) out.add(address);
        }
        return out;
    }

    // 仅接受 IP 字面量，避免 hosts、解析器地址或 A 记录再触发一次系统解析。
    private static final Pattern V4 = Pattern.compile("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
    private static final Pattern V6 = Pattern.compile("[0-9a-fA-F:]+");

    private static InetAddress literal(String ip) {
        try {
            InetAddress address;
            if (ip.indexOf(':') >= 0 && V6.matcher(ip).matches()) {
                address = InetAddress.getByName(ip);
                if ((address.getAddress()[0] & 0xfe) == 0xfc) return null;
            } else {
                if (!V4.matcher(ip).matches()) return null;
                String[] parts = ip.split("\\.");
                byte[] bytes = new byte[4];
                for (int i = 0; i < bytes.length; i++) {
                    int value = Integer.parseInt(parts[i]);
                    if (value > 255) return null;
                    bytes[i] = (byte) value;
                }
                address = InetAddress.getByAddress(bytes);
            }
            if (address.getAddress().length == 4) {
                int first = address.getAddress()[0] & 255;
                if (first == 0 || first >= 224) return null;
            }
            if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isMulticastAddress()) return null;
            return address;
        } catch (UnknownHostException invalid) {
            return null;
        }
    }

    static boolean usable(String ip) {
        return ip != null && literal(ip.trim()) != null;
    }

    /** JSON DoH 只收有效的 A 记录。磁盘回读也走相同的地址筛选。 */
    static List<String> parseAnswers(String body) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject result = new JSONObject(body);
            if (result.optInt("Status", 0) != 0) return out;
            JSONArray answer = result.optJSONArray("Answer");
            if (answer == null) return out;
            for (int i = 0; i < answer.length(); i++) {
                JSONObject record = answer.optJSONObject(i);
                if (record == null || record.optInt("type", 0) != 1) continue;
                String data = record.optString("data", "").trim();
                if (data.indexOf(':') < 0 && usable(data) && !out.contains(data)) out.add(data);
            }
        } catch (Exception e) {
            AiiHttp.log("DoH 应答解析失败：" + e.getClass().getSimpleName());
        }
        return out;
    }
}
