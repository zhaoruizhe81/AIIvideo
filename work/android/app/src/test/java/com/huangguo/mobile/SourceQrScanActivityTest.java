package com.huangguo.mobile;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class SourceQrScanActivityTest {
    private static String scan(String text) throws Exception {
        BitMatrix qr = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 512, 512);
        int[] pixels = new int[512 * 512];
        for (int y = 0; y < 512; y++) {
            for (int x = 0; x < 512; x++) pixels[512 * y + x] = qr.get(x, y) ? 0xff101719 : 0xffffffff;
        }
        return SourceQrScanActivity.readQr(512, 512, pixels);
    }

    @Test public void staticUrlAndBlankImage() throws Exception {
        String url = "https://example.org/source?id=0123";
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        receiver.accept(scan(url));
        assertEquals(url, receiver.url());
        assertNull(receiver.data());
        assertNull(SourceQrScanActivity.readQr(80, 80, new int[6400]));
    }

    @Test public void denseFramesCanArriveOutOfOrderAndRepeat() throws Exception {
        byte[] bytes = new byte[800];
        new Random(17).nextBytes(bytes);
        List<String> frames = SourceQr.frames(bytes);
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        for (int i : new int[]{1, 2, 1}) receiver.accept(scan(frames.get(i)));
        assertEquals(2, receiver.received());
        assertEquals(3, receiver.total());
        assertNull(receiver.data());
        receiver.accept(scan(frames.get(0)));
        assertArrayEquals(bytes, receiver.data());
        assertNull(receiver.url());
    }

    @Test public void checksumFailureKeepsReceiverMessage() throws Exception {
        String frame = SourceQr.frames(new byte[]{1}).get(0);
        String changed = scan(frame.substring(0, frame.lastIndexOf(':') + 1) + "Ag");
        SourceQr.Receiver receiver = new SourceQr.Receiver();
        IOException error = assertThrows(IOException.class, () -> new SourceQr.Receiver().accept(changed));
        assertEquals(error.getMessage(), SourceQrScanActivity.receive(receiver, changed));
        assertEquals(0, receiver.received());
        assertNull(receiver.data());
    }

    private static byte[] animation(int frames) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'G','I','F','8','9','a',1,0,1,0,(byte) 128,0,0,0,0,0,-1,-1,-1});
        // 注释块中的图像标记和结束标记不应改变帧数。
        out.write(new byte[]{0x21,-2,2,0x2c,0x3b,0});
        for (int i = 0; i < frames; i++) {
            if (i != 1) out.write(new byte[]{0x21,-7,4,0,(byte) (i * 10),0,0,0});
            out.write(new byte[]{0x2c,0,0,0,0,1,0,1,0,0,2,2,0x44,1,0});
        }
        out.write(0x3b);
        return out.toByteArray();
    }

    @Test public void zeroMissingAndLongDelaysBecomeDistinctFrames() throws Exception {
        SourceQrScanActivity.Gif gif = new SourceQrScanActivity.Gif(animation(3));
        assertEquals(3, gif.frames);
        for (int i = 0; i < 3; i++) {
            int offset = 25 + 23 * i;
            assertEquals(0x21, gif.data[offset]);
            assertEquals(10, gif.data[offset + 4]);
            assertEquals(0x2c, gif.data[offset + 8]);
        }
    }

    @Test public void rejectsExcessiveFrameCountAndPixelBudgetBeforeRendering() throws Exception {
        assertEquals(874, new SourceQrScanActivity.Gif(animation(874)).frames);
        assertThrows(IOException.class, () -> new SourceQrScanActivity.Gif(animation(875)));
        byte[] large = animation(200);
        large[7] = large[9] = 4;
        assertThrows(IOException.class, () -> new SourceQrScanActivity.Gif(large));
        byte[] wide = animation(1);
        wide[7] = 7;
        assertThrows(IOException.class, () -> new SourceQrScanActivity.Gif(wide));
    }
}
