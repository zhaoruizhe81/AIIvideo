package com.huangguo.mobile;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

/** 用回环 HTTP 假源检查实际请求、落盘字节和中断后的下一次调用。 */
public class OfflineTransferTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String HEAD = "\0\0\0\030ftypisom0000isomiso2";
    private static final String TAIL = "abcdefgh";
    private static final String ETAG = "ETag: \"v1\"\r\n";
    private static final String MASTER = "#EXTM3U\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=11,RESOLUTION=1280x720,CODECS=\"avc1,mp4a\"\nlow/index\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=12,RESOLUTION=1920x1080\nhi/index\n";
    private static final String TS = "#EXTM3U\n#EXTINF:4,\na.jpg\n#EXTINF:3,\nb.ts\n#EXT-X-ENDLIST\n";
    private static final String PACKET = "G" + new String(new char[187]);

    private static class Progress implements OfflineTransfer.Observer {
        long bytes, total;
        @Override public boolean cancelled() { return false; }
        @Override public void progress(long bytes, long total) { this.bytes = bytes; this.total = total; }
    }

    private static String response(int status, String headers, long length, String body) {
        return "HTTP/1.1 " + status + " Test\r\nConnection: close\r\n" + headers
                + "Content-Length: " + length + "\r\n\r\n" + body;
    }

    private static String ok(String content) {
        return response(200, "", content.getBytes(UTF_8).length, content);
    }

    private static final class Server implements AutoCloseable {
        final ServerSocket socket;
        final String url;
        final List<String> requests = new ArrayList<>();
        final FutureTask<Void> done;
        final CountDownLatch blocked = new CountDownLatch(1);

        Server(String... responses) throws IOException {
            socket = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(5000);
            url = "http://127.0.0.1:" + socket.getLocalPort() + "/play?token=private";
            done = new FutureTask<>(() -> {
                for (String response : responses) try (Socket client = socket.accept()) {
                    client.setSoTimeout(5000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), US_ASCII));
                    StringBuilder request = new StringBuilder();
                    String line;
                    while ((line = in.readLine()) != null && !line.isEmpty()) request.append(line).append('\n');
                    requests.add(request.toString());
                    client.getOutputStream().write(response.getBytes(UTF_8));
                    if (response.isEmpty()) {
                        blocked.countDown();
                        assertEquals(-1, in.read());
                    }
                }
                return null;
            });
            new Thread(done).start();
        }

        void verify() throws Exception { done.get(6, TimeUnit.SECONDS); }
        @Override public void close() throws IOException { socket.close(); }
    }

    private static String text(File dir, String file) throws IOException {
        return new String(Files.readAllBytes(new File(dir, file).toPath()), UTF_8);
    }

    private static OfflineTransfer transfer() { return new OfflineTransfer(null, new Progress()); }

    private static void interrupted(Server server, File dir) {
        OfflineTransfer.Failure error = assertThrows(OfflineTransfer.Failure.class,
                () -> transfer().download(server.url, dir, 0));
        assertFalse(error.getMessage().contains("private"));
        assertFalse(new File(dir, "video.mp4").exists());
        assertFalse(new File(dir, "index.m3u8").exists());
    }

    @Test public void mp4ResumeValidatesRangeVersionAndReportsTotal() throws Exception {
        File dir = temp.newFolder();
        try (Server s = new Server(ok(HEAD + TAIL), response(200, ETAG, 32, HEAD),
                response(206, ETAG + "Content-Range: bytes 24-31/32\r\n", 8, TAIL))) {
            JSONObject q = OfflineTransfer.qualities(s.url, null).getJSONObject(0);
            assertEquals(0, q.getInt("height"));
            assertEquals(32, q.getLong("bytes"));
            interrupted(s, dir);
            assertEquals(HEAD, text(dir, "video.part"));
            assertFalse(text(dir, "video.resume").contains("private"));
            Progress progress = new Progress();
            assertEquals("video.mp4", new OfflineTransfer(null, progress).download(s.url, dir, 0));
            s.verify();
            assertTrue(s.requests.get(2).contains("Range: bytes=24-\n"));
            assertTrue(s.requests.get(2).contains("If-Range: \"v1\"\n"));
            assertEquals(32, progress.total);
            assertEquals(32, progress.bytes);
            assertEquals(HEAD + TAIL, text(dir, "video.mp4"));
            assertArrayEquals(new String[]{"video.mp4"}, dir.list());
        }
    }

    @Test public void inconsistentPartialResponsesRestartWithoutSplicing() throws Exception {
        for (String bad : Arrays.asList(
                response(206, ETAG + "Content-Range: bytes 23-30/32\r\n", 8, TAIL),
                response(206, ETAG + "Content-Range: bytes 24-30/32\r\n", 7, "1234567"),
                response(206, ETAG + "Content-Range: bytes 24-31/32\r\n", 7, "1234567"),
                response(206, ETAG + "Content-Range: bytes 24-32/33\r\n", 9, TAIL + "x"),
                response(206, "ETag: \"v2\"\r\nContent-Range: bytes 24-31/32\r\n", 8, TAIL),
                response(206, "Content-Range: bytes 24-31/32\r\n", 8, TAIL),
                response(416, "", 0, ""))) {
            File dir = temp.newFolder();
            try (Server s = new Server(response(200, ETAG, 32, HEAD), bad, ok(HEAD + "fresh"))) {
                interrupted(s, dir);
                transfer().download(s.url, dir, 0);
                s.verify();
                assertFalse(s.requests.get(2).contains("Range:"));
                assertEquals(HEAD + "fresh", text(dir, "video.mp4"));
            }
        }
    }

    @Test public void weakEtagAndIgnoredRangesAlwaysUseFullReplacement() throws Exception {
        for (String tag : Arrays.asList("", "ETag: W/\"v1\"\r\n", ETAG)) {
            File dir = temp.newFolder();
            try (Server s = new Server(response(200, tag, 32, HEAD), ok(HEAD + "new"))) {
                interrupted(s, dir);
                assertEquals(tag.equals(ETAG), new File(dir, "video.part").exists());
                transfer().download(s.url, dir, 0);
                s.verify();
                assertEquals(tag.equals(ETAG), s.requests.get(1).contains("Range: bytes="));
                assertEquals(HEAD + "new", text(dir, "video.mp4"));
            }
        }
    }

    @Test public void chunkedMp4KeepsUnknownTotalAndRequiresCompleteResponse() throws Exception {
        File dir = temp.newFolder();
        String chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                + "18\r\n" + HEAD + "\r\n8\r\n" + TAIL + "\r\n";
        try (Server s = new Server(chunked, chunked + "0\r\n\r\n")) {
            interrupted(s, dir);
            Progress progress = new Progress();
            new OfflineTransfer(null, progress).download(s.url, dir, 0);
            s.verify();
            assertEquals(0, progress.total);
            assertEquals(32, progress.bytes);
            assertEquals(HEAD + TAIL, text(dir, "video.mp4"));
        }
    }

    @Test public void changedRedirectCannotReuseEtagFromDifferentResource() throws Exception {
        File dir = temp.newFolder();
        try (Server s = new Server(response(302, "Location: /old\r\n", 0, ""), response(200, ETAG, 32, HEAD),
                response(302, "Location: /new\r\n", 0, ""),
                response(206, ETAG + "Content-Range: bytes 24-31/32\r\n", 8, TAIL), ok(HEAD + "new"))) {
            interrupted(s, dir);
            transfer().download(s.url, dir, 0);
            s.verify();
            assertEquals(HEAD + "new", text(dir, "video.mp4"));
        }
    }

    @Test public void playlistAndMapAreRebuiltAfterRedirectWithSourceHeaders() throws Exception {
        File dir = temp.newFolder();
        String media = "\ufeff#EXTM3U\r\n# http://remote/private\n#EXT-X-MAP:URI=\"../init.mp4?t=a,b\"\n"
                + "#EXTINF:4.5,file:///private\n../../outside?secret\n#EXT-X-ENDLIST\n";
        SiteProfile profile = new SiteProfile(new JSONObject("{\"origin\":\"https://site.example\","
                + "\"cover\":{\"mode\":\"plain\",\"transformation\":\"AES/CBC/PKCS5Padding\",\"allowedHosts\":[\"a.org\"]},"
                + "\"headers\":{\"Referer\":\"{origin}/\",\"Range\":\"bytes=1-\",\"Accept-Encoding\":\"gzip\"}}"), null);
        try (Server s = new Server(ok(MASTER), response(302, "Location: /sub/main\r\n", 0, ""),
                ok(MASTER), ok(media), ok(HEAD), ok("\0\0\0\020moof00000000"))) {
            JSONArray list = OfflineTransfer.qualities(s.url, profile);
            assertEquals(1080, list.getJSONObject(0).getInt("height"));
            assertEquals(720, list.getJSONObject(1).getInt("height"));
            Progress progress = new Progress();
            assertEquals("index.m3u8", new OfflineTransfer(profile, progress).download(s.url, dir, 720));
            s.verify();
            assertEquals(40, progress.bytes);
            assertEquals(0, progress.total);
            assertTrue(s.requests.get(3).startsWith("GET /sub/low/index "));
            assertTrue(s.requests.get(4).startsWith("GET /sub/init.mp4?t=a,b "));
            assertTrue(s.requests.get(5).startsWith("GET /outside?secret "));
            for (String request : s.requests) {
                assertTrue(request.contains("Referer: https://site.example/\n"));
                assertTrue(request.contains("Accept-Encoding: identity\n"));
                assertFalse(request.contains("Range:"));
            }
            assertEquals("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:5\n"
                    + "#EXT-X-MAP:URI=\"seg0.mp4\"\n#EXTINF:4.5,\nseg1.m4s\n#EXT-X-ENDLIST\n", text(dir, "index.m3u8"));
            assertEquals(3, dir.list().length);
        }
    }

    @Test public void hlsRestartsOnlyMissingOrChangedParts() throws Exception {
        for (String mode : Arrays.asList("same", "truncated", "changed", "sequence")) {
            File dir = temp.newFolder();
            String next = TS;
            if (mode.equals("changed")) next = TS.replace("a.jpg", "c.ts");
            if (mode.equals("sequence")) next = TS.replace("#EXTM3U", "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:11");
            List<String> replies = new ArrayList<>(Arrays.asList(ok(MASTER), ok(TS), ok(PACKET),
                    response(200, "", 376, PACKET), ok(MASTER), ok(next)));
            if (!mode.equals("same")) replies.add(ok(PACKET));
            replies.add(ok(PACKET));
            try (Server s = new Server(replies.toArray(new String[0]))) {
                interrupted(s, dir);
                assertEquals(PACKET, text(dir, "seg0.ts"));
                assertFalse(new File(dir, "seg.part").exists());
                if (mode.equals("truncated")) Files.write(new File(dir, "seg0.ts").toPath(), new byte[]{1});
                transfer().download(s.url, dir, 0);
                s.verify();
                assertTrue(s.requests.get(1).startsWith("GET /hi/index "));
                assertTrue(s.requests.get(s.requests.size() - 1).startsWith("GET /hi/b.ts "));
                assertEquals(PACKET, text(dir, "seg0.ts"));
                assertEquals(PACKET, text(dir, "seg1.ts"));
                assertEquals(3, dir.list().length);
            }
        }
    }

    @Test public void observerCanCancelBeforePublicationAndResumeCompletedSegments() throws Exception {
        File dir = temp.newFolder();
        try (Server s = new Server(ok(TS), ok(PACKET), ok(PACKET), ok(TS))) {
            Progress stop = new Progress() {
                @Override public boolean cancelled() { return new File(dir, "seg1.ts").exists(); }
            };
            OfflineTransfer job = new OfflineTransfer(null, stop);
            assertThrows(OfflineTransfer.Failure.class, () -> job.download(s.url, dir, 0));
            assertFalse(new File(dir, "index.m3u8").exists());
            assertEquals(PACKET, text(dir, "seg0.ts"));
            Progress progress = new Progress();
            new OfflineTransfer(null, progress).download(s.url, dir, 0);
            s.verify();
            assertEquals(376, progress.bytes);
            assertEquals(0, progress.total);
            assertTrue(new File(dir, "index.m3u8").isFile());
        }
    }

    @Test public void unsafeOrUnsupportedPlaylistsNeverBecomePlayable() throws Exception {
        for (String bad : Arrays.asList(TS.replace("a.jpg", "file:///tmp/private"),
                TS.replace("a.jpg", "data:text/plain,abc"), TS.replace("#EXT-X-ENDLIST", ""),
                TS.replace("#EXTM3U", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\""),
                MASTER + "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"key\"\n",
                TS.replace("#EXTM3U", "#EXTM3U\n#EXT-X-MAP:URI=\"file:///private\""),
                TS.replace("#EXTM3U", "#EXTM3U\n#EXT-X-MAP:URI=\"a\",BYTERANGE=\"4@0\""),
                TS.replace("#EXTINF:4,", "#EXTINF:4,\n#EXT-X-BYTERANGE:123@1"),
                TS.replace("#EXTM3U", "#EXTM3U\n#EXT-X-PART:URI=\"https://private\""),
                TS.replace("#EXTINF:4,", "#EXTINF:4 file:///private"), "<html>private error</html>")) {
            try (Server s = new Server(ok(bad))) {
                File dir = temp.newFolder();
                interrupted(s, dir);
                s.verify();
                assertEquals(0, dir.list().length);
            }
        }
    }

    @Test public void nestedPlaylistInPlaceOfSegmentAndOversizeVideoFail() throws Exception {
        try (Server s = new Server(ok(TS), ok(TS), response(200, "", 20L << 30, HEAD))) {
            interrupted(s, temp.newFolder());
            File dir = temp.newFolder();
            OfflineTransfer.Failure error = assertThrows(OfflineTransfer.Failure.class,
                    () -> transfer().download(s.url, dir, 0));
            assertTrue(error.getMessage().contains("大小"));
            assertFalse(new File(dir, "video.mp4").exists());
            s.verify();
        }
    }

    @Test public void cancelInterruptsBlockedCallAndDoesNotPublish() throws Exception {
        try (Server s = new Server("")) {
            File dir = temp.newFolder();
            OfflineTransfer job = transfer();
            FutureTask<String> pending = new FutureTask<>(() -> job.download(s.url, dir, 0));
            new Thread(pending).start();
            assertTrue(s.blocked.await(3, TimeUnit.SECONDS));
            job.cancel();
            ExecutionException stopped = assertThrows(ExecutionException.class, () -> pending.get(2, TimeUnit.SECONDS));
            assertTrue(stopped.getCause() instanceof OfflineTransfer.Failure);
            assertTrue(stopped.getCause().getMessage().contains("取消"));
            s.verify();
            assertEquals(0, dir.list().length);
        }
    }
}
