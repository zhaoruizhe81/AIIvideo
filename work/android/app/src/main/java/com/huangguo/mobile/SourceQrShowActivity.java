package com.huangguo.mobile;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.IOException;
import java.util.EnumMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SourceQrShowActivity extends Activity {
    private static final int PAPER = 0xfff5f2e9, INK = 0xff27251e, MUTED = 0xff676256;
    private static final int GOLD = 0xffffd45b;
    private static final int[] DELAYS = {400, 600, 800, 1000, 250};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable advance = this::showNext;
    // 仅在 worker 上初始化和读取，预取时顺序推进喷泉码。
    private SourceQr.Sender sender;
    private String checkedUrl;
    private BitMatrix next;
    private int total, speed;
    private long shown, shownAt;
    private boolean active, paused, encoding, stepPending, failed;
    private CodeView code;
    private TextView status;
    private LinearLayout controls;
    private ProgressBar progress;
    private Button toggle, step, rate;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (state != null) {
            speed = state.getInt("speed");
            paused = state.getBoolean("paused");
        }
        byte[] bytes = getIntent().getByteArrayExtra("bytes");
        String url = getIntent().getStringExtra("url");
        buildPage(bytes == null);
        worker.execute(() -> {
            try {
                if (bytes == null) checkedUrl = SourceQr.checkedUrl(url);
                else sender = new SourceQr.Sender(bytes);
                int count = sender == null ? 1 : sender.total();
                if (count < 1) throw new IOException();
                main.post(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    total = count;
                    schedule();
                });
            } catch (IOException | RuntimeException e) {
                main.post(this::showError);
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("speed", speed);
        state.putBoolean("paused", paused);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        shownAt = SystemClock.uptimeMillis();
        schedule();
    }

    @Override protected void onPause() {
        active = false;
        main.removeCallbacks(advance);
        super.onPause();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // 只保留屏上帧和下一帧。编码慢时延长展示时间，不跳帧追赶时钟。
    private void schedule() {
        main.removeCallbacks(advance);
        if (!active || failed || total == 0 || isFinishing() || isDestroyed()) return;
        boolean first = code.matrix == null;
        if (!first && (total == 1 || (paused && !stepPending))) return;
        if (next != null) {
            if (first || stepPending) showNext();
            else main.postAtTime(advance, shownAt + DELAYS[speed]);
        } else if (!encoding) {
            encoding = true;
            worker.execute(() -> {
                try {
                    String value = sender == null ? checkedUrl : sender.next();
                    BitMatrix matrix = encode(value, sender != null);
                    main.post(() -> {
                        encoding = false;
                        next = matrix;
                        schedule();
                    });
                } catch (IOException | WriterException | RuntimeException e) {
                    main.post(this::showError);
                }
            });
        }
    }

    private static BitMatrix encode(String value, boolean sourcePackage) throws WriterException {
        EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.MARGIN, 4);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        // 大写 BC-UR 由 ZXing 自动选用字母数字模式，只有链接指定 UTF-8。
        if (sourcePackage) hints.put(EncodeHintType.QR_VERSION, 17);
        else hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        return new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 0, 0, hints);
    }

    private void showNext() {
        shown++;
        code.matrix = next;
        next = null;
        code.invalidate();
        shownAt = SystemClock.uptimeMillis();
        stepPending = false;
        if (total == 1) {
            status.setText("静态二维码 · 扫描一次即可");
            return;
        }
        controls.setVisibility(View.VISIBLE);
        progress.setMax(total);
        progress.setProgress((int) Math.min(shown, total));
        refreshControls();
    }

    private void refreshControls() {
        String frame = shown <= total ? "原始帧 " + shown + " / " + total : "冗余帧 " + (shown - total);
        status.setText((paused ? "已暂停" : "发送中") + " · " + frame);
        toggle.setText(paused ? "继续" : "暂停");
        step.setEnabled(!stepPending);
        rate.setText("调速 · " + DELAYS[speed] + "ms");
        rate.setContentDescription("切换速度，当前每帧 " + DELAYS[speed] + " 毫秒");
        schedule();
    }

    private void showError() {
        if (isDestroyed() || isFinishing()) return;
        failed = true;
        main.removeCallbacks(advance);
        controls.setVisibility(View.GONE);
        code.setVisibility(View.GONE);
        status.setText("生成二维码失败，请返回检查源包或链接");
    }

    private void buildPage(boolean link) {
        ScrollView scroll = new ScrollView(this);
        if (android.os.Build.VERSION.SDK_INT >= 29) scroll.setForceDarkAllowed(false);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(PAPER);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(dp(16), dp(16), dp(16), dp(16));
        scroll.addView(page);
        label(page, link ? "分享源链接" : "分享当前源包", 24, INK).setTypeface(Typeface.DEFAULT_BOLD);
        label(page, link ? "用另一台设备扫描，打开源链接" : "用另一台设备持续扫码，直到接收完成", 14, MUTED);
        code = new CodeView();
        code.setContentDescription("内容源二维码");
        code.setBackground(surface(Color.WHITE, 20));
        code.setElevation(dp(2));
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(-1, -2);
        square.setMargins(0, dp(16), 0, dp(12));
        page.addView(code, square);
        status = label(page, "正在生成二维码…", 15, INK);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setVisibility(View.GONE);
        page.addView(controls, -1, -2);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(0xffbc8200));
        controls.addView(progress, -1, dp(20));
        LinearLayout row = new LinearLayout(this);
        controls.addView(row, -1, -2);
        toggle = button(row, "暂停", GOLD, v -> {
            paused = !paused;
            shownAt = SystemClock.uptimeMillis();
            refreshControls();
        });
        step = button(row, "下一帧", Color.WHITE, v -> {
            paused = true;
            stepPending = true;
            refreshControls();
        });
        rate = button(row, "", Color.WHITE, v -> {
            speed = (speed + 1) % DELAYS.length;
            shownAt = SystemClock.uptimeMillis();
            refreshControls();
        });
        button(page, "结束分享", Color.TRANSPARENT, v -> finish());
        setContentView(scroll);
    }

    private TextView label(LinearLayout parent, String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setGravity(Gravity.CENTER);
        view.setPadding(0, dp(4), 0, dp(4));
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String title, int color, View.OnClickListener action) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextColor(INK);
        b.setTextSize(14);
        b.setMinHeight(dp(48));
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000), surface(color, 16),
                surface(Color.WHITE, 16)));
        b.setOnClickListener(action);
        LinearLayout.LayoutParams params = parent.getOrientation() == LinearLayout.HORIZONTAL
                ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(dp(3), dp(8), dp(3), 0);
        parent.addView(b, params);
        return b;
    }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class CodeView extends View {
        private final Paint ink = new Paint(0);
        private BitMatrix matrix;

        CodeView() {
            super(SourceQrShowActivity.this);
            ink.setColor(Color.BLACK);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int side = Math.min(dp(440), MeasureSpec.getSize(widthSpec));
            setMeasuredDimension(side, side);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (matrix == null) return;
            int n = matrix.getWidth();
            int scale = (getWidth() - dp(12)) / n;
            if (scale < 1) {
                post(SourceQrShowActivity.this::showError);
                return;
            }
            int offset = (getWidth() - n * scale) / 2;
            // 按连续黑块绘制，避免位图缩放插值和半像素边缘。
            for (int y = 0; y < n; y++) {
                int top = offset + y * scale;
                for (int x = 0; x < n; ) {
                    if (!matrix.get(x, y)) {
                        x++;
                        continue;
                    }
                    int start = x++;
                    while (x < n && matrix.get(x, y)) x++;
                    canvas.drawRect(offset + start * scale, top, offset + x * scale, top + scale, ink);
                }
            }
        }
    }
}
