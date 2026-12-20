package com.huangguo.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.journeyapps.barcodescanner.BarcodeView;
import com.journeyapps.barcodescanner.CameraPreview;
import com.journeyapps.barcodescanner.DefaultDecoderFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** 只收集扫码结果，内容源校验和导入由调用方负责。 */
@SuppressWarnings("deprecation")
public final class SourceQrScanActivity extends Activity {
    private static final int CAMERA = 1, PHOTO = 2;
    private static final int DARK = 0xff101719, MINT = 0xff80efd1;
    private static final String GUIDE = "将二维码放入框内，动态码请保持对准";
    private static final String PHOTO_GUIDE = "可直接从相册选择二维码，使用相机扫码时再授权";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SourceQr.Receiver receiver = new SourceQr.Receiver();
    private Future<?> task;
    private int generation;
    private boolean resumed, running, picking, reading, busy, asked, cameraFailed;
    private BarcodeView camera;
    private Button enable;
    private TextView count, status;
    private ProgressBar progress;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        getWindow().setStatusBarColor(DARK);
        getWindow().setNavigationBarColor(DARK);
        getWindow().getDecorView().setSystemUiVisibility(0);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(DARK);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(6), dp(12), dp(6));
        header.addView(label("扫描内容源", 21, Color.WHITE), new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        header.addView(button("取消", false, v -> finish()));
        root.addView(header);

        FrameLayout preview = new FrameLayout(this);
        preview.setBackgroundColor(0xff060c0e);
        camera = new BarcodeView(this);
        camera.setDecoderFactory(new DefaultDecoderFactory(Collections.singleton(BarcodeFormat.QR_CODE)));
        preview.addView(camera);
        View finder = new Finder();
        preview.addView(finder);
        enable = button("开启相机", true, v -> requestCamera());
        preview.addView(enable, new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER));
        root.addView(preview, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        camera.addStateListener(new CameraPreview.StateListener() {
            public void previewSized() { finder.invalidate(); }
            public void previewStarted() { finder.invalidate(); }
            public void previewStopped() { finder.invalidate(); }
            public void cameraClosed() {}
            public void cameraError(Exception error) {
                if (running) showCameraError();
            }
        });
        camera.decodeContinuous(result -> {
            if (!running || busy || isFinishing()) return;
            String text = result.getText();
            if (text != null) scan(text, null);
        });

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(16), dp(20), dp(18));
        count = label("已收 0 / —", 18, MINT);
        panel.addView(count);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(MINT));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0xff304144));
        panel.addView(progress, MATCH_PARENT, dp(16));
        status = label(hasCameraPermission() ? GUIDE : PHOTO_GUIDE, 14, 0xffc1cdcf);
        status.setMinLines(2);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(10), 0, 0);
        actions.addView(button("重置", false, v -> reset()));
        LinearLayout.LayoutParams photo = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        photo.leftMargin = dp(12);
        actions.addView(button("从相册选择图片或 GIF", true, v -> pick()), photo);
        panel.addView(actions);
        root.addView(panel, MATCH_PARENT, WRAP_CONTENT);
        setContentView(root);
        asked = state != null && state.getBoolean("asked");
        picking = state != null && state.getBoolean("picking");
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("asked", asked);
        state.putBoolean("picking", picking);
        super.onSaveInstanceState(state);
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCamera() {
        cameraFailed = false;
        try {
            if (hasCameraPermission()) {
                status.setText(GUIDE);
                updateCamera();
            } else if (asked && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } else {
                asked = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
            }
        } catch (RuntimeException e) {
            showCameraError();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != CAMERA || isFinishing() || reading || picking) return;
        if (results.length == 0) asked = false;
        status.setText(hasCameraPermission() ? GUIDE : PHOTO_GUIDE);
        updateCamera();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (hasCameraPermission() && PHOTO_GUIDE.contentEquals(status.getText())) status.setText(GUIDE);
        updateCamera();
    }

    @Override protected void onPause() {
        resumed = false;
        updateCamera();
        super.onPause();
    }

    @Override protected void onDestroy() {
        generation++;
        worker.shutdownNow();
        super.onDestroy();
    }

    private void updateCamera() {
        boolean available = resumed && !picking && !reading && !isFinishing();
        boolean start = available && !cameraFailed && hasCameraPermission();
        enable.setVisibility(available && !start ? View.VISIBLE : View.GONE);
        enable.setText(cameraFailed ? "重试相机" : "开启相机");
        if (start == running) return;
        running = start;
        try {
            if (start) camera.resume();
            else camera.pause();
        } catch (RuntimeException e) {
            showCameraError();
        }
    }

    private void showCameraError() {
        cameraFailed = true;
        running = false;
        enable.setText("重试相机");
        enable.setVisibility(View.VISIBLE);
        status.setText("相机暂时不可用，请重试或从相册选择");
    }

    private void pick() {
        picking = true;
        cancelTask();
        updateCamera();
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE), PHOTO);
        } catch (RuntimeException e) {
            picking = false;
            status.setText("未找到可用的图片选择器");
            updateCamera();
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent intent) {
        super.onActivityResult(code, result, intent);
        if (code != PHOTO || isFinishing()) return;
        picking = false;
        Uri uri = result == RESULT_OK && intent != null ? intent.getData() : null;
        if (uri == null || !"content".equals(uri.getScheme())) {
            status.setText(uri == null ? "已取消选择，可继续扫码" : "请选择本机或相册中的图片");
            updateCamera();
            return;
        }
        scan(null, uri);
    }

    private void cancelTask() {
        generation++;
        if (task != null) task.cancel(true);
        busy = reading = false;
    }

    private void reset() {
        cancelTask();
        receiver = new SourceQr.Receiver();
        count.setText("已收 0 / —");
        progress.setProgress(0);
        status.setText(hasCameraPermission() ? GUIDE : PHOTO_GUIDE);
        updateCamera();
    }

    private void scan(String text, Uri uri) {
        busy = true;
        reading = uri != null;
        if (reading) {
            status.setText("正在读取图片…");
            updateCamera();
        }
        Scan scan = new Scan(generation, receiver);
        task = worker.submit(() -> {
            try {
                if (uri != null) scan.image(uri);
                else scan.accept(text);
                scan.publish(scan.message, true);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                scan.publish("图片损坏或过大，请换张图片重试", true);
            }
        });
    }

    static String receive(SourceQr.Receiver target, String text) {
        try {
            target.accept(text);
            return "请继续扫描同一组二维码";
        } catch (IOException e) {
            return e.getMessage() == null ? "请重新扫描二维码" : e.getMessage();
        } catch (RuntimeException e) {
            return "二维码无效或与当前进度不匹配，换组请先重置";
        }
    }

    // 接收器只在串行线程读写。主线程只取快照，重置后旧任务即使返回也不会交付结果。
    private final class Scan {
        final int id;
        final SourceQr.Receiver target;
        String message = "未识别到二维码，请选择更清晰的图片";
        byte[] bytes;
        String url;

        Scan(int id, SourceQr.Receiver target) {
            this.id = id;
            this.target = target;
        }

        void accept(String text) {
            message = receive(target, text);
            url = target.url();
            bytes = target.data();
            if (bytes != null && bytes.length > 128 * 1024) {
                bytes = null;
                message = "内容超过 128 KiB，请重置后换码";
            }
        }

        void publish(String hint, boolean done) {
            if (Thread.currentThread().isInterrupted()) return;
            int received = target.received(), total = target.total(), scanned = target.scanned();
            runOnUiThread(() -> {
                if (id != generation || isFinishing() || isDestroyed()) return;
                count.setText(scanned == 0 ? "已收 " + received + " / " + (total > 0 ? String.valueOf(total) : "—")
                        : "已恢复 " + received + " / " + total + "  ·  已扫 " + scanned + " 帧");
                progress.setMax(Math.max(1, total));
                progress.setProgress(received);
                if (!hint.contentEquals(status.getText())) status.setText(hint);
                if (!done) return;
                if (url != null || bytes != null) {
                    Intent result = new Intent();
                    if (url != null) result.putExtra("url", url);
                    else result.putExtra("bytes", bytes);
                    setResult(RESULT_OK, result);
                    finish();
                } else {
                    busy = reading = false;
                    updateCamera();
                }
            });
        }

        void image(Uri uri) throws IOException {
            byte[] data;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] chunk = new byte[16384];
                for (int n; (n = in.read(chunk)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) return;
                    if (n == 0 || out.size() + n > 12 * 1024 * 1024) throw new IOException();
                    out.write(chunk, 0, n);
                }
                data = out.toByteArray();
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
            int w = options.outWidth, h = options.outHeight;
            if (w <= 0 || h <= 0 || Math.max(w, h) > 16384 || (long) w * h > 64000000) throw new IOException();
            if ("image/gif".equals(options.outMimeType)) {
                Gif gif = new Gif(data);
                data = gif.data;
                int frames = gif.frames;
                Movie movie = Movie.decodeByteArray(data, 0, data.length);
                if (movie == null || movie.width() != w || movie.height() != h) throw new IOException();
                Bitmap frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                try {
                    Canvas canvas = new Canvas(frame);
                    int[] pixels = new int[w * h];
                    for (int i = 0; i < frames && !Thread.currentThread().isInterrupted(); i++) {
                        frame.eraseColor(Color.WHITE);
                        movie.setTime(100 * i + 50);
                        movie.draw(canvas, 0, 0);
                        decode(frame, pixels);
                        if (bytes != null || url != null) break;
                        publish("正在识别 GIF · 第 " + (i + 1) + " / " + frames + " 帧", false);
                    }
                } finally {
                    frame.recycle();
                }
            } else {
                options.inJustDecodeBounds = false;
                options.inSampleSize = 1;
                while (Math.max(w, h) > 2048 * options.inSampleSize) options.inSampleSize *= 2;
                Bitmap image = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                if (image == null) throw new IOException();
                try {
                    decode(image, new int[image.getWidth() * image.getHeight()]);
                } finally {
                    image.recycle();
                }
            }
        }

        void decode(Bitmap bitmap, int[] pixels) {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
            String text = readQr(w, h, pixels);
            if (text != null && !Thread.currentThread().isInterrupted()) accept(text);
        }
    }

    static String readQr(int width, int height, int[] pixels) {
        RGBLuminanceSource source = new RGBLuminanceSource(width, height, pixels);
        try {
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                    Collections.singletonMap(DecodeHintType.TRY_HARDER, true)).getText();
        } catch (ReaderException e) {
            return null;
        }
    }

    // 按 GIF 块边界读取，统一帧延时后在每帧中点取样，短帧和零延时帧也能被选中。
    static final class Gif {
        final byte[] data;
        int frames;

        Gif(byte[] source) throws IOException {
            int[] missing = new int[SourceQr.GIF_FRAMES];
            int count = 0;
            boolean delay = false;
            ByteBuffer buf = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN);
            buf.position(6);
            int width = buf.getChar(), height = buf.getChar();
            if (width < 1 || height < 1 || Math.max(width, height) > 1600) throw new IOException();
            int flags = buf.get() & 255;
            buf.getShort();
            skipPalette(buf, flags);
            while (true) {
                if (!buf.hasRemaining()) throw new IOException();
                int type = buf.get() & 255;
                if (type == 0x3b && frames > 0) break;
                if (type == 0x21) {
                    if ((buf.get() & 255) == 0xf9) {
                        if (buf.get(buf.position()) != 4) throw new IOException();
                        buf.putShort(buf.position() + 2, (short) 10);
                        delay = true;
                    }
                } else if (type == 0x2c) {
                    if (++frames > SourceQr.GIF_FRAMES || (long) frames * width * height > 192000000) throw new IOException();
                    if (!delay) missing[count++] = buf.position() - 1;
                    delay = false;
                    int x = buf.getChar(), y = buf.getChar(), w = buf.getChar(), h = buf.getChar();
                    if (w < 1 || h < 1 || x + w > width || y + h > height) throw new IOException();
                    skipPalette(buf, buf.get() & 255);
                    buf.get();
                } else throw new IOException();
                for (int n; (n = buf.get() & 255) != 0;) buf.position(buf.position() + n);
            }
            if (count == 0) {
                data = source;
                return;
            }
            // 部分编码器直接连续写图像块，没有帧控制扩展。
            byte[] control = {0x21, (byte) 0xf9, 4, 0, 10, 0, 0, 0};
            ByteBuffer output = ByteBuffer.allocate(source.length + count * control.length);
            int start = 0;
            for (int i = 0; i < count; i++) {
                output.put(source, start, missing[i] - start).put(control);
                start = missing[i];
            }
            data = output.put(source, start, source.length - start).array();
            data[4] = '9';
        }

        private static void skipPalette(ByteBuffer buf, int flags) {
            if ((flags & 128) != 0) buf.position(buf.position() + (6 << (flags & 7)));
        }
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String text, boolean primary, View.OnClickListener click) {
        Button view = new Button(this);
        view.setText(text);
        view.setAllCaps(false);
        view.setTextColor(primary ? DARK : Color.WHITE);
        view.setTextSize(15);
        view.setMinHeight(dp(48));
        view.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(16));
        shape.setColor(primary ? MINT : 0xff253236);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x36ffffff), shape, null));
        view.setOnClickListener(click);
        return view;
    }

    private final class Finder extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Finder() { super(SourceQrScanActivity.this); }

        @Override protected void onDraw(Canvas canvas) {
            Rect frame = camera.getFramingRect();
            if (frame == null) return;
            canvas.save();
            canvas.clipOutRect(frame);
            canvas.drawColor(0x99060c0e);
            canvas.restore();
            paint.setColor(MINT);
            paint.setStrokeWidth(dp(4));
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int dx = -1; dx <= 1; dx += 2) {
                for (int dy = -1; dy <= 1; dy += 2) {
                    int x = dx > 0 ? frame.left : frame.right;
                    int y = dy > 0 ? frame.top : frame.bottom;
                    canvas.drawLine(x, y, x + dx * dp(22), y, paint);
                    canvas.drawLine(x, y, x, y + dy * dp(22), paint);
                }
            }
        }
    }
}
