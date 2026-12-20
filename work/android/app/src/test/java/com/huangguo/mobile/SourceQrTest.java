package com.huangguo.mobile;

import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class SourceQrTest {
    @Test public void fountainRecoversWithoutReplayingMissingOriginals() throws Exception {
        for (int n : new int[]{1, 298, 299, 9522, 131072}) {
            byte[] raw = new byte[n];
            new Random(824).nextBytes(raw);
            SourceQr.Sender sender = new SourceQr.Sender(raw);
            SourceQr.Receiver receiver = new SourceQr.Receiver();
            int k = sender.total();
            for (int i = 0; receiver.data() == null && i < 5 * k; i++) {
                String text = sender.next();
                assertTrue(text.startsWith("UR:BYTES/"));
                if (k > 1) assertTrue(text.startsWith("UR:BYTES/" + (i + 1) + "-" + k + "/"));
                if (k > 1 && i < k && i % 4 == 0) continue;
                receiver.accept(text);
                int seen = receiver.scanned();
                receiver.accept(text.toLowerCase(java.util.Locale.ROOT));
                assertEquals(seen, receiver.scanned());
            }
            assertArrayEquals(raw, receiver.data());
        }
    }

    @Test public void fountainRejectsCorruptionAndMixedStreams() throws Exception {
        SourceQr.Sender sender = new SourceQr.Sender(new byte[901]);
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        String first = sender.next();
        for (String wrong : new String[]{first.replace("1-4", "2-4"), first + "AA", "UR:BYTES/1-999/AAAAAAAAAA"})
            assertThrows(IOException.class, () -> receiver.accept(wrong));
        assertEquals(0, receiver.total());
        receiver.accept(first);
        for (String wrong : new String[]{"https://example.org/a", SourceQr.frames(new byte[1]).get(0),
                new SourceQr.Sender(new byte[1]).next(), new SourceQr.Sender(new byte[902]).next()})
            assertThrows(IOException.class, () -> receiver.accept(wrong));
        for (int i = 1; i < sender.total(); i++) receiver.accept(sender.next());
        assertArrayEquals(new byte[901], receiver.data());
    }

    @Test public void shuffledRepeatedAndBoundarySizes() throws Exception {
        for (int n : new int[]{1, 299, 300, 301, 600, 16384, 131072}) {
            byte[] file = new byte[n];
            new Random(42).nextBytes(file);
            List<String> frames = SourceQr.frames(file);
            Collections.shuffle(frames, new Random(7));
            SourceQr.Receiver receiver = new SourceQr.Receiver();
            for (int i = 0; i < frames.size(); i++) {
                assertNull(receiver.data());
                receiver.accept(frames.get(i));
                receiver.accept(frames.get(i));
                assertEquals(i + 1, receiver.received());
                assertEquals((n + 299) / 300, receiver.total());
            }
            assertArrayEquals(file, receiver.data());
        }
        assertThrows(IOException.class, () -> SourceQr.frames(new byte[0]));
        assertThrows(IOException.class, () -> SourceQr.frames(new byte[131073]));
    }

    @Test public void knownVectorAndInvalidFrames() throws Exception {
        String prefix = "AIIQR1:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad:";
        byte[] abc = {97, 98, 99};
        assertEquals(prefix + "1:1:YWJj", SourceQr.frames(abc).get(0));
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        for (String frame : new String[]{"0:1:YWJj", "1:0:YWJj", "2:1:YWJj", "1:2:YWJj",
                "1:1:AA==", "1:1:AB", "1:1:AAAAA", "439:439:AA", "1:1:YWJk"}) {
            assertThrows(IOException.class, () -> receiver.accept(prefix + frame));
            assertEquals(0, receiver.received());
            assertNull(receiver.data());
        }
        receiver.accept(prefix + "1:1:YWJj");
        assertArrayEquals(abc, receiver.data());
    }

    @Test public void noMixingOrOverwriting() throws Exception {
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        List<String> parts = SourceQr.frames(new byte[310]);
        receiver.accept(parts.get(0));
        assertThrows(IOException.class, () -> receiver.accept("https://example.org/site"));
        assertThrows(IOException.class, () -> receiver.accept(SourceQr.frames(new byte[311]).get(1)));
        assertThrows(IOException.class, () -> receiver.accept(parts.get(0).replace(":1:2:", ":1:3:")));
        assertThrows(IOException.class, () -> receiver.accept(parts.get(0).replace(":1:2:A", ":1:2:B")));
        assertEquals(1, receiver.received());
        receiver.accept(parts.get(1));
        assertArrayEquals(new byte[310], receiver.data());
    }

    @Test public void staticLinksOnly() throws Exception {
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        for (String text : new String[]{null, "http://example.org/", "https://user@example.org/",
                "file:///demo", "javascript:alert(1)", "https:///empty", "https://example.org/\u202eabc",
                "https://example.org/" + new String(new char[2050]).replace('\0','a')}) {
            assertThrows(IOException.class, () -> receiver.accept(text));
        }
        String link = "https://example.org/a.json?x=1&b=2";
        receiver.accept(link);
        assertEquals(link, receiver.url());
        assertNull(receiver.data());
    }

    @Test public void actualQrPixelsToSourcePreview() throws Exception {
        JSONObject site = new JSONObject("{\"web\":{\"spider\":\"demo\"}}");
        byte[] raw = SourcePackage.encode(new SourcePackage.Data(site, new byte[]{97}, "测试", "1", ""));
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        for (String frame : SourceQr.frames(raw)) {
            BitMatrix matrix = new QRCodeWriter().encode(frame, BarcodeFormat.QR_CODE, 600, 600,
                    Collections.singletonMap(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M));
            int[] rgb = new int[600 * 600];
            for (int i = 0; i < rgb.length; i++) rgb[i] = matrix.get(i % 600, i / 600) ? 0 : 0xffffff;
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(600, 600, rgb)));
            receiver.accept(new QRCodeReader().decode(bitmap).getText());
        }
        assertArrayEquals(raw, receiver.data());
        assertEquals("测试", SourcePackage.read(new ByteArrayInputStream(receiver.data())).name);
    }
}
