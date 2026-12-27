package com.huangguo.mobile;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.Semaphore;

import static org.junit.Assert.*;

public class SiteFetchDocumentTest {
    @Test public void pageWaitsForBlankAndRestartsSamplingAfterTransitions() throws Exception {
        String target = "https://DEMO.invalid/items%20here/?page=1";
        String html = new String(new char[600]).replace('\0', 'a');
        Queue<String> events = new ArrayDeque<>(Arrays.asList(
                "about:blank", "512", "45", target,
                "M600", "M600", "600", html, "M600", "B",
                "M600", "M600", "M600", "M600", "M600", "跳转结果"));
        SiteFetchDocument page = new SiteFetchDocument() {
            @Override public void load(String url) {
                assertEquals(events.remove(), url);
            }

            @Override public String eval(String js) {
                String next = events.remove();
                if (next.startsWith("M") || next.equals("600") || next.equals("B")) {
                    assertTrue(js.contains("'demo.invalid'"));
                    assertTrue(js.contains("'/items%20here'"));
                } else if (next.equals(html) || next.equals("跳转结果")) {
                    assertEquals("document.documentElement.outerHTML", js);
                } else {
                    assertTrue(js.contains("outerHTML.length"));
                }
                return next;
            }
        };
        assertEquals("跳转结果", SiteFetchPage.read(page, target));
        assertTrue(events.isEmpty());
    }

    @Test public void javascriptResultsKeepHtmlEscapesAndHandleNull() {
        assertEquals("<p title=\"示例\">\n", SiteFetchDocument.unquote("\"\\u003Cp title=\\\"示例\\\">\\n\""));
        assertEquals("", SiteFetchDocument.unquote("null"));
        assertEquals("", SiteFetchDocument.unquote(null));
        assertEquals("true", SiteFetchDocument.unquote("true"));
    }

    @Test public void cancelledWaiterKeepsInterruptionAndDoesNotTakePermit() {
        Semaphore lock = new Semaphore(0, true);
        Thread.currentThread().interrupt();
        try {
            IOException failure = assertThrows(IOException.class, () -> SiteFetchWebView.acquire(lock, "超时"));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, lock.availablePermits());
        } finally {
            Thread.interrupted();
        }
    }
}
