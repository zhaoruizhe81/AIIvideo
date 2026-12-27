package com.huangguo.mobile;

import android.util.Base64;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** 用本地脚本接收器代替 WebView，回包由测试线程直接送回。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class SiteFetchRequestsTest {
    private final BlockingQueue<String> scripts = new LinkedBlockingQueue<>();
    private final SiteFetchRequests requests = new SiteFetchRequests((script, missing) -> scripts.add(script.get()));

    private static String encode(String text) {
        return Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private String nextId(String pattern) throws Exception {
        String script = scripts.poll(3, TimeUnit.SECONDS);
        assertNotNull(script);
        Matcher id = Pattern.compile(pattern).matcher(script);
        assertTrue(id.find());
        return encode(id.group(1));
    }

    @Test public void overlappingStreamsRouteChunksAndErrorsToTheirOwnWaiters() throws Exception {
        FutureTask<byte[]> first = new FutureTask<>(() -> requests.fetchBytes("https://demo.invalid/1"));
        FutureTask<byte[]> second = new FutureTask<>(() -> requests.fetchBytes("https://demo.invalid/2"));
        try {
            new Thread(first).start();
            String a = nextId("'(\\d+)'\\)$");
            new Thread(second).start();
            String b = nextId("'(\\d+)'\\)$");
            assertNotEquals(a, b);
            requests.bin(a, "S200", "");
            requests.bin(a, "C", "AP8=");
            requests.bin(b, "E503", "");
            ExecutionException failed = assertThrows(ExecutionException.class, () -> second.get(3, TimeUnit.SECONDS));
            assertEquals("取流失败：HTTP 503", failed.getCause().getMessage());
            requests.bin(b, "C", "YQ==");
            requests.bin(a, "C", "AgM=");
            requests.bin(a, "Z", "");
            assertArrayEquals(new byte[]{0, -1, 2, 3}, first.get(3, TimeUnit.SECONDS));
        } finally {
            first.cancel(true);
            second.cancel(true);
        }
    }

    @Test public void textReplyIgnoresUnknownRequestAndKeepsUnicode() throws Exception {
        FutureTask<String> text = new FutureTask<>(() -> requests.fetchText("https://demo.invalid/text"));
        try {
            new Thread(text).start();
            String id = nextId("window\\.__hgSiteId='(\\d+)'");
            requests.recv(encode("unknown"), encode("{}"));
            requests.recv(id, encode("{\"ok\":true,\"status\":200,\"body\":\"中文正文\"}"));
            assertEquals("中文正文", text.get(3, TimeUnit.SECONDS));
        } finally {
            text.cancel(true);
        }
    }

    @Test public void destroyedViewReleasesBothWaiters() {
        SiteFetchRequests closed = new SiteFetchRequests((script, missing) -> missing.run());
        String url = "https://demo.invalid/gone";
        assertTrue(assertThrows(IOException.class, () -> closed.fetchText(url)).getMessage().endsWith("no-webview"));
        assertTrue(assertThrows(IOException.class, () -> closed.fetchBytes(url)).getMessage().endsWith("no-webview"));
    }

    @Test public void closeDiscardsPartialBytesAndLateRepliesAndStopsNewDispatch() throws Exception {
        FutureTask<String> text = new FutureTask<>(() -> requests.fetchText("https://demo.invalid/text"));
        FutureTask<byte[]> data = new FutureTask<>(() -> requests.fetchBytes("https://demo.invalid/data"));
        try {
            new Thread(text).start();
            String a = nextId("window\\.__hgSiteId='(\\d+)'");
            new Thread(data).start();
            String b = nextId("'(\\d+)'\\)$");
            requests.bin(b, "C", "AQI=");
            requests.close();
            requests.close();
            requests.recv(a, encode("{\"ok\":true,\"body\":\"迟到\"}"));
            requests.bin(b, "Z", "");
            for (FutureTask<?> task : Arrays.asList(text, data)) {
                ExecutionException failure = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS));
                assertTrue(failure.getCause().getMessage().contains("已关闭"));
            }
            assertThrows(IOException.class, () -> requests.fetchBytes("https://demo.invalid/new"));
            assertTrue(scripts.isEmpty());
        } finally {
            text.cancel(true);
            data.cancel(true);
        }
    }

    @Test public void firstTerminalReplyWinsEvenBeforeSenderReturns() throws Exception {
        SiteFetchRequests[] channel = new SiteFetchRequests[1];
        channel[0] = new SiteFetchRequests((script, missing) -> {
            String id = encode("1");
            channel[0].bin(id, "C", "AQI=");
            channel[0].bin(id, "Z", "");
            channel[0].bin(id, "C", "AwQ=");
            channel[0].bin(id, "E503", "");
            channel[0].close();
        });
        assertArrayEquals(new byte[]{1, 2}, channel[0].fetchBytes("https://demo.invalid/bytes"));
    }

    @Test public void imageFailureClearsDocumentAndReleasesItForNextRead() throws Exception {
        List<String> loads = new ArrayList<>();
        SiteFetchImage images = new SiteFetchImage(new SiteFetchDocument() {
            @Override public void load(String url) { loads.add(url); }
            @Override public String eval(String js) {
                if (js.contains("im.complete")) return "Y";
                return loads.size() == 1 ? "Edecode" : "AQI=";
            }
        });
        String a = "https://demo.invalid/a.jpg", b = "https://demo.invalid/b.jpg";
        assertEquals("图片读像素失败：decode", assertThrows(IOException.class, () -> images.read(a)).getMessage());
        assertArrayEquals(new byte[]{1, 2}, images.read(b));
        assertEquals(Arrays.asList(a, "about:blank", b, "about:blank"), loads);
    }
}
