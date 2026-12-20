package com.huangguo.mobile;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AiiHttpCatalogRetryTest {
    private static final String PARTIAL = "HTTP/1.1 200 OK\r\nContent-Length: 8\r\nSet-Cookie: bad=1\r\n\r\nx";
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nSet-Cookie: good=1\r\n\r\nok";

    @FunctionalInterface interface Fetch { byte[] run(String url) throws Exception; }

    /** 每个响应都从单独 accept 的套接字发出，未预期的请求留在监听队列。 */
    private static final class Peer implements AutoCloseable {
        final ServerSocket server;
        final FutureTask<byte[]> result;

        Peer(Fetch fetch) throws IOException {
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            server.setSoTimeout(3000);
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/detail";
            result = new FutureTask<>(() -> fetch.run(url));
            new Thread(result, "catalog-test-client").start();
        }

        String respond(String response, boolean expectClientClose) throws IOException {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(3500);
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                StringBuilder headers = new StringBuilder();
                int length = 0;
                for (String line; !(line = in.readLine()).isEmpty();) {
                    headers.append(line).append('\n');
                    if (line.startsWith("Content-Length: ")) length = Integer.parseInt(line.substring(16));
                }
                for (int i = 0; i < length; i++) assertNotEquals(-1, in.read());
                socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                if (expectClientClose) assertEquals(-1, in.read());
                return headers.toString();
            }
        }

        void assertFailed() throws IOException {
            ExecutionException failure = assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            assertTrue(failure.toString(), failure.getCause() instanceof IOException);
            server.setSoTimeout(50);
            assertThrows(SocketTimeoutException.class, () -> server.accept().close());
        }

        void assertRecovered() throws Exception {
            assertEquals("ok", new String(result.get(1, TimeUnit.SECONDS), StandardCharsets.US_ASCII));
        }

        @Override public void close() throws IOException {
            result.cancel(true);
            server.close();
        }
    }

    @Test public void spiderRetriesIsolatedHttp1WithHeadersAndOnlySuccessfulCookies() throws Exception {
        SiteProfile profile = new SiteProfile(new JSONObject("{\"origin\":\"https://site.example\","
                + "\"headers\":{\"Referer\":\"{origin}/\"},\"cover\":{\"mode\":\"plain\","
                + "\"allowedHosts\":[\"site.example\"],\"transformation\":\"AES/CBC/PKCS5Padding\"}}"), null);
        Map<String, String> cookies = new HashMap<>();
        try (Peer peer = new Peer(url -> CatalogBudget.start(0).run(() -> AiiHttp.getRaw(url,
                Collections.singletonMap("X-Detail", "42"), 15, profile, cookies)))) {
            String first = peer.respond(PARTIAL, false);
            long start = System.nanoTime();
            // 成功响应允许 keep-alive，独立连接应由客户端主动释放。
            String retry = peer.respond(OK, true);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 90);
            peer.assertRecovered();
            assertEquals(first, retry);
            assertTrue(retry.startsWith("GET /detail HTTP/1.1\n"));
            assertTrue(retry.contains("Referer: https://site.example/\n"));
            assertTrue(retry.contains("X-Detail: 42\n"));
            assertEquals(Collections.singletonMap("good", "1"), cookies);
        }
    }

    @Test public void firstTimeoutLeavesRoomForRecoveryWithThreeSecondsLeft() throws Exception {
        try (Peer peer = new Peer(url -> CatalogBudget.start(3000).run(() -> AiiHttp.getRaw(url, 15)))) {
            peer.respond(PARTIAL, true);
            peer.respond(OK, true);
            peer.assertRecovered();
        }
    }

    @Test public void restStopsAfterSecondBreak() throws Exception {
        try (Peer peer = new Peer(url -> CatalogBudget.start(0).run(() -> AiiHttp.get(url, null)))) {
            peer.respond("", false);
            peer.respond(PARTIAL, false);
            peer.assertFailed();
        }
    }

    @Test public void pinnedNeverFallsBackEvenWithCatalogBudget() throws Exception {
        InetAddress[] loopback = {InetAddress.getByName("127.0.0.1")};
        try (Peer peer = new Peer(url -> CatalogBudget.start(0).run(() -> AiiHttp.getRawPinned(url, loopback)))) {
            peer.respond(PARTIAL, false);
            peer.assertFailed();
        }
    }

    @Test public void backgroundShortBudgetAndHttpFailureStopImmediately() throws Exception {
        try (Peer peer = new Peer(url -> CatalogBudget.start(0, true).run(() -> AiiHttp.get(url, null)))) {
            peer.respond(PARTIAL, false);
            peer.assertFailed();
        }
        try (Peer peer = new Peer(url -> CatalogBudget.start(1000).run(() -> AiiHttp.getRaw(url, 15)))) {
            peer.respond(PARTIAL, false);
            peer.assertFailed();
        }
        try (Peer peer = new Peer(url -> CatalogBudget.start(0).run(() -> AiiHttp.getRaw(url, 15)))) {
            peer.respond("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\n\r\n", false);
            peer.assertFailed();
        }
    }

    @Test public void catalogNeverReplaysPostButPlaybackKeepsFallback() throws Exception {
        Fetch[] posts = {url -> AiiHttp.postFormRaw(url, "a=b", null, 15),
                url -> AiiHttp.postJsonRaw(url, "{}", null, 15, null, null),
                url -> AiiHttp.postRawBytes(url, new byte[]{42}, null, null, 15, null, null)};
        for (Fetch post : posts) {
            try (Peer peer = new Peer(url -> CatalogBudget.start(0).run(() -> post.run(url)))) {
                assertTrue(peer.respond(PARTIAL, false).startsWith("POST "));
                peer.assertFailed();
            }
        }
        try (Peer peer = new Peer(posts[0])) {
            peer.respond(PARTIAL, false);
            peer.respond(OK, false);
            peer.assertRecovered();
        }
    }
}
