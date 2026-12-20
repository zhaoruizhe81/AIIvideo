package com.huangguo.mobile;

import org.junit.Test;
import java.net.*;
import java.util.*;
import static org.junit.Assert.*;

/** 仅使用回环假源及内存里的代理选择器。 */
public class RelayPlaybackTest {
    @Test public void playProxyHintComesFromThisCallAndPreservesAlternates() throws Exception {
        org.json.JSONObject result = new org.json.JSONObject().put("__proxyStatus", 407);
        SpiderRuntime.Session.annotatePlay(result, 0);
        assertFalse(result.has("__proxyStatus"));
        org.json.JSONArray alts = new org.json.JSONArray().put(new org.json.JSONObject().put("url", "https://media.invalid/other"));
        result.put("alts", alts);
        SpiderRuntime.Session.annotatePlay(result, 501);
        assertEquals(501, result.getInt("__proxyStatus"));
        assertSame(alts, result.getJSONArray("alts"));
    }

    @Test public void failedTunnelHasNoOriginResponse() throws Exception {
        try (ServerSocket fake = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            fake.setSoTimeout(3000);
            java.util.concurrent.FutureTask<Void> server = new java.util.concurrent.FutureTask<>(() -> {
                try (Socket peer = fake.accept()) {
                    peer.setSoTimeout(3000);
                    java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(peer.getInputStream()));
                    assertEquals("CONNECT media.invalid:443 HTTP/1.1", in.readLine());
                    while (!in.readLine().isEmpty()) { /* 读到请求头末尾 */ }
                    peer.getOutputStream().write("HTTP/1.0 501 Unsupported method\r\nContent-Length: 0\r\n\r\n".getBytes());
                }
                return null;
            });
            new Thread(server).start();
            okhttp3.Request req = new okhttp3.Request.Builder().url("https://media.invalid/play?private=secret").build();
            AiiHttp.NetworkTrace trace = new AiiHttp.NetworkTrace(req);
            okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder().eventListener(trace)
                    .proxy(new Proxy(Proxy.Type.HTTP, fake.getLocalSocketAddress())).build();
            java.io.IOException error = assertThrows(java.io.IOException.class, () -> client.newCall(req).execute().close());
            server.get();
            String line = trace.summary(error);
            assertTrue(line, line.contains("stage=proxy_connect status=0 proxyStatus=501 result=proxy_rejected"));
            assertFalse(line.contains("secret"));
            RelayTrace relay = RelayTrace.open();
            relay.accepted();
            relay.failed(error);
            assertTrue(relay.message().contains("代理连接失败（501）"));
            assertEquals(0, relay.status());
            relay.failed(new java.io.IOException("Failed to authenticate with proxy"));
            assertTrue(relay.message().contains("身份验证"));
            relay.response(501);
            assertFalse(relay.message().contains("代理"));
        }
    }

    @Test public void onlyLoopbackSkipsTheSystemSelector() {
        ProxySelector before = ProxySelector.getDefault();
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 9911));
        try {
            ProxySelector.setDefault(new ProxySelector() {
                public List<Proxy> select(URI uri) { return Collections.singletonList(proxy); }
                public void connectFailed(URI u, SocketAddress a, java.io.IOException e) {}
            });
            RelayRoutes routes = new RelayRoutes();
            for (String host : new String[]{"127.0.0.1", "localhost", "127.1.2.3", "[::1]"}) {
                assertEquals(Proxy.NO_PROXY, routes.select(URI.create("http://" + host)).get(0));
            }
            for (String host : new String[]{"127.0.0.1.example", "localhost.example", "media.invalid"}) {
                assertEquals(proxy, routes.select(URI.create("https://" + host)).get(0));
            }
        } finally { ProxySelector.setDefault(before); }
    }

    @Test public void unrelatedMediaDoNotShareFailures() {
        RelayTrace current = RelayTrace.open(), warm = RelayTrace.open();
        assertTrue(current.message().contains("本机"));
        current.accepted();
        current.failed(new UnknownHostException());
        assertTrue(current.message().contains("域名"));
        current.failed(new SocketTimeoutException());
        assertTrue(current.message().contains("超时"));
        current.response(502);
        warm.response(200);
        assertTrue(current.message().contains("502"));
        warm.response(403);
        current.response(206);
        assertEquals(403, warm.status());
        assertEquals(0, current.status());
        assertFalse(current.message().contains("解码"));
    }

    @Test public void allPlaylistTargetsStayLocal() {
        String prefix = "http://127.0.0.1:1234/s?r=3&u=";
        String rewritten = VlcRelay.rewriteM3u8("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\nsub/index.m3u8\npart.ts\npart.jpg\n",
                "https://media.invalid/root.m3u8", prefix)[0];
        assertEquals(5, rewritten.split(java.util.regex.Pattern.quote(prefix), -1).length - 1);
        assertFalse(rewritten.contains("media.invalid"));
    }

    @Test public void realSocketsHandleHeadAndRangeAndGatewayFailure() throws Exception {
        ServerSocket fake = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
        fake.setSoTimeout(5000);
        java.util.concurrent.FutureTask<Void> server = new java.util.concurrent.FutureTask<>(() -> {
            for (int i = 0; i < 2; i++) try (Socket peer = fake.accept()) {
                peer.setSoTimeout(5000);
                java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(peer.getInputStream()));
                assertTrue(in.readLine().startsWith(i == 0 ? "HEAD " : "GET "));
                boolean range = false;
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) range |= line.equalsIgnoreCase("Range: bytes=3-");
                if (i == 1) assertTrue(range);
                String response = i == 0 ? "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
                        : "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 3-5/6\r\nContent-Length: 3\r\n\r\n345";
                peer.getOutputStream().write(response.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
            return null;
        });
        new Thread(server).start();
        try {
            RelayTrace trace = RelayTrace.open();
            URL local = new URL(VlcRelay.playbackUrl("http://127.0.0.1:" + fake.getLocalPort() + "/clip.mp4", trace));
            HttpURLConnection probe = (HttpURLConnection) local.openConnection(Proxy.NO_PROXY);
            probe.setReadTimeout(5000);
            probe.setRequestMethod("HEAD");
            assertEquals(502, probe.getResponseCode());
            assertEquals(502, trace.status());
            probe.disconnect();
            HttpURLConnection request = (HttpURLConnection) local.openConnection(Proxy.NO_PROXY);
            request.setReadTimeout(5000);
            request.setRequestProperty("Range", "bytes=3-");
            assertEquals(206, request.getResponseCode());
            assertEquals("bytes 3-5/6", request.getHeaderField("Content-Range"));
            assertArrayEquals(new byte[]{'3','4','5'}, request.getInputStream().readAllBytes());
            assertEquals(0, trace.status());
            request.disconnect();
            server.get();
        } finally { fake.close(); VlcRelay.shutdown(); }
    }
}
