package com.huangguo.mobile;

import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.widget.ImageView;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowBitmapFactory;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class VlcFeedCoversTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicInteger reads = new AtomicInteger();
    private Bitmap avatar;
    private final VlcFeedCovers covers = new VlcFeedCovers(ui, 48, b -> avatar = b, id -> {
        if (reads.getAndIncrement() == 0 && "slow".equals(id)) return "?";
        return image("001".equals(id) ? 120 : 240, 320);
    }, worker);

    private static String image(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, out));
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private void deliver() throws Exception {
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }

    @After public void close() { covers.close(); }

    @Test public void 头像与封面合并并在复用后只交付新图() throws Exception {
        ImageView target = new ImageView(RuntimeEnvironment.getApplication());
        covers.bind("001", target);
        covers.avatar("001");
        covers.bind("1", target);
        covers.avatar("1");
        assertNull(target.getDrawable());
        deliver();
        assertEquals(2, reads.get());
        assertSame(covers.cache.get("1").thumb, avatar);
        assertEquals(48, avatar.getWidth());
        assertEquals(48, avatar.getHeight());
        assertEquals(240, ((BitmapDrawable) target.getDrawable()).getBitmap().getWidth());
        covers.bind("001", target);
        assertEquals(120, ((BitmapDrawable) target.getDrawable()).getBitmap().getWidth());
        covers.bind("", target);
        assertNull(target.getDrawable());
        assertEquals(2, reads.get());
    }

    @Test public void 分页器回收或会话关闭后旧图失效() throws Exception {
        ImageView target = new ImageView(RuntimeEnvironment.getApplication());
        covers.bind("abc-002", target);
        target.setTag(null);
        deliver();
        assertNull(target.getDrawable());
        covers.bind("001", target);
        covers.avatar("001");
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        covers.close();
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(avatar);
        assertNull(target.getDrawable());
        assertEquals(0, covers.cache.size());
    }

    @Test public void 缓慢回包可重读且头像不会替代大图() throws Exception {
        covers.avatar("slow");
        deliver();
        assertNull(avatar);
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS);
        deliver();
        assertEquals(48, avatar.getWidth());
        assertNull(covers.cache.get("slow").poster);
        ImageView target = new ImageView(RuntimeEnvironment.getApplication());
        covers.bind("slow", target);
        assertNull(target.getDrawable());
        deliver();
        assertEquals(240, ((BitmapDrawable) target.getDrawable()).getBitmap().getWidth());
    }

    @Test public void 采样分别约束海报和头像且拒绝坏图() {
        // Robolectric 默认把无效字节也解成占位图。
        ShadowBitmapFactory.setAllowInvalidImageData(false);
        assertEquals(4, VlcFeedCovers.sample(3840, 2160, true, 96));
        assertEquals(16, VlcFeedCovers.sample(3840, 2160, false, 96));
        assertEquals(1, VlcFeedCovers.sample(32, 32, false, 96));
        assertEquals(256, VlcFeedCovers.sample(1, 65535, false, 96));
        assertNull(VlcFeedCovers.decode("data:image/png;base64,QUJD", true, 48));
        assertNull(VlcFeedCovers.decode("", false, 48));
        VlcFeedCovers.Images images = VlcFeedCovers.decode(image(1600, 960), true, 96);
        assertEquals(800, images.poster.getWidth());
        assertEquals(480, images.poster.getHeight());
        assertEquals(96, images.thumb.getWidth());
    }

    @Test public void 连刷五百条按实际分配字节淘汰且不回收在用位图() {
        Bitmap first = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888);
        covers.cache.put("0", new VlcFeedCovers.Images(first, first));
        assertEquals(first.getAllocationByteCount(), covers.cache.size());
        for (int i = 1; i < 500; i++) {
            Bitmap thumb = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
            covers.cache.put(String.valueOf(i), new VlcFeedCovers.Images(null, thumb));
            assertTrue(covers.cache.size() <= VlcFeedCovers.CACHE_BYTES);
        }
        assertNull(covers.cache.get("0"));
        assertFalse(first.isRecycled());
        assertNotNull(covers.cache.get("499"));
        assertEquals(VlcFeedCovers.CACHE_BYTES / (96 * 96 * 4), covers.cache.snapshot().size());
    }
}
