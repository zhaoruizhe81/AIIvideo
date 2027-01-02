package com.huangguo.mobile;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Base64;
import android.util.LruCache;
import android.widget.ImageView;

import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/** 每次播放会话独立持有。主线程合并同一作品的头像和海报需求，后台只取图、解码。 */
final class VlcFeedCovers {
    static final int CACHE_BYTES = 8 * 1024 * 1024;
    private final Handler ui;
    private final int avatarPx;
    private final Consumer<Bitmap> avatar;
    private final Function<String, String> read;
    private final ExecutorService workers;
    private final Set<String> loading = new HashSet<>();
    private final WeakHashMap<ImageView, String> waiting = new WeakHashMap<>();
    private String avatarId;
    private boolean closed;

    static final class Images {
        final Bitmap poster, thumb;
        Images(Bitmap poster, Bitmap thumb) { this.poster = poster; this.thumb = thumb; }
    }

    // 不主动 recycle，已淘汰的位图可能仍由屏幕上的 ImageView 持有。
    final LruCache<String, Images> cache = new LruCache<String, Images>(CACHE_BYTES) {
        @Override protected int sizeOf(String id, Images images) {
            int bytes = images.thumb.getAllocationByteCount();
            if (images.poster != null && images.poster != images.thumb) bytes += images.poster.getAllocationByteCount();
            return bytes;
        }
    };

    VlcFeedCovers(Handler ui, int avatarPx, Consumer<Bitmap> avatar, Function<String, String> read) {
        this(ui, avatarPx, avatar, read, Executors.newFixedThreadPool(2, r -> new Thread(r, "vlc-feed-cover")));
    }

    VlcFeedCovers(Handler ui, int avatarPx, Consumer<Bitmap> avatar, Function<String, String> read,
                  ExecutorService workers) {
        this.ui = ui;
        this.workers = workers;
        this.avatarPx = Math.max(1, avatarPx);
        this.avatar = avatar;
        this.read = read;
    }

    void avatar(String id) {
        if (closed) return;
        Images hit = id == null ? null : cache.get(id);
        avatarId = hit == null && id != null && !id.isEmpty() ? id : null;
        avatar.accept(hit == null ? null : hit.thumb);
        pump();
    }

    void bind(String id, ImageView target) {
        if (closed) return;
        waiting.remove(target);
        target.setTag(null);
        Images hit = id == null ? null : cache.get(id);
        if (hit != null && hit.poster != null) target.setImageBitmap(hit.poster);
        else target.setImageDrawable(null);
        if (id == null || id.isEmpty() || (hit != null && hit.poster != null)) return;
        // 分页器回收时清除 tag，旧请求即失效。复用同一个 View 只保留最后一次绑定。
        target.setTag(id);
        waiting.put(target, id);
        pump();
    }

    private void pump() {
        if (closed) return;
        waiting.entrySet().removeIf(e -> e.getKey() == null || e.getKey().getTag() != e.getValue());
        if (avatarId != null) start(avatarId);
        for (String id : waiting.values()) {
            if (loading.size() >= 2) break;
            start(id);
        }
    }

    private void start(String id) {
        if (loading.size() < 2 && loading.add(id)) load(id, 0);
    }

    private void load(String id, int attempt) {
        if (closed) return;
        boolean poster = waiting.containsValue(id);
        if (!poster && !id.equals(avatarId)) {
            loading.remove(id);
            pump();
            return;
        }
        workers.execute(() -> {
            String data = read.apply(id);
            if ("?".equals(data) && attempt < 4) {
                ui.postDelayed(() -> load(id, attempt + 1), 150L << attempt);
                return;
            }
            Images images = "?".equals(data) ? null : decode(data, poster, avatarPx);
            ui.post(() -> finish(id, images));
        });
    }

    private void finish(String id, Images images) {
        if (closed) return;
        loading.remove(id);
        if (images != null) cache.put(id, images);
        if (id.equals(avatarId)) {
            avatarId = null;
            avatar.accept(images == null ? null : images.thumb);
        }
        // 只取头像期间新加入的海报需另按大图尺寸采样。
        if (images == null || images.poster != null) {
            waiting.entrySet().removeIf(entry -> {
                if (!id.equals(entry.getValue())) return false;
                ImageView view = entry.getKey();
                if (images != null && view != null && view.getTag() == entry.getValue()) view.setImageBitmap(images.poster);
                return true;
            });
        }
        pump();
    }

    void close() {
        closed = true;
        workers.shutdownNow();
        loading.clear();
        waiting.clear();
        cache.evictAll();
        avatar.accept(null);
    }

    static Images decode(String data, boolean poster, int avatarPx) {
        if (data == null || data.isEmpty() || data.length() > 12 * 1024 * 1024) return null;
        try {
            String payload = VlcRail.base64PayloadOf(data);
            if (payload == null || payload.isEmpty()) return null;
            byte[] bytes = Base64.decode(payload, Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
            opts.inSampleSize = sample(opts.outWidth, opts.outHeight, poster, avatarPx);
            opts.inJustDecodeBounds = false;
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (bitmap == null) return null;
            int w = bitmap.getWidth(), h = bitmap.getHeight(), side = Math.min(w, h);
            // 直接绘入小图，避免先按海报短边再分配一张大正方形。
            Bitmap small = bitmap;
            if (w != h || side > avatarPx) {
                int x = (w - side) / 2, y = (h - side) / 2;
                int size = Math.min(avatarPx, side);
                small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                new Canvas(small).drawBitmap(bitmap, new Rect(x, y, x + side, y + side),
                        new Rect(0, 0, size, size), new Paint(Paint.FILTER_BITMAP_FLAG));
            }
            return new Images(poster ? bitmap : null, small);
        } catch (RuntimeException | OutOfMemoryError error) {
            android.util.Log.w("HG.Vlc", "封面解码失败：" + error.getClass().getSimpleName());
            return null;
        }
    }

    static int sample(int width, int height, boolean poster, int avatarPx) {
        avatarPx = Math.max(1, avatarPx);
        int size = 1;
        int maxSide = poster ? 1280 : avatarPx * 4;
        // 头像尽可能保留一个完整的短边，细长图也要限制长边，避免仅凭短边放行原图。
        while (Math.max(width, height) / size > maxSide
                || (!poster && Math.min(width, height) / size / 2 >= avatarPx)) size *= 2;
        return size;
    }
}
