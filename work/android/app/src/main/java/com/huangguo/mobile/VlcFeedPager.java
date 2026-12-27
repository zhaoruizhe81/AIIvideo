package com.huangguo.mobile;

import android.content.Context;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;
import java.util.HashMap;
import java.util.Map;

/** 管理分页视图和纹理生命周期，播放器只接收仍属当前列表的回调。 */
final class VlcFeedPager extends RecyclerView {
    interface Host {
        void settled(int pos);
        void available(PageView page);
        void resized(PageView page);
        void detached(PageView page);
    }

    private final Host host;
    private final VlcPlaylist list;
    private final LinearLayoutManager pagerLayout;
    private final FeedAdapter adapter = new FeedAdapter();
    private boolean closed;
    private int direction = 1;

    VlcFeedPager(Context context, VlcPlaylist list, Host host) {
        super(context);
        this.host = host;
        this.list = list;
        pagerLayout = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false) {
            @Override protected void calculateExtraLayoutSpace(RecyclerView.State state, int[] extra) {
                // 各保留一页，避免刚滑走的解码器失去输出面，回滑时只剩声音。
                extra[0] = extra[1] = getHeight();
            }
        };
        setLayoutManager(pagerLayout);
        setLayoutParams(new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        new PagerSnapHelper().attachToRecyclerView(this);
        setAdapter(adapter);
        if (list.initialPosition > 0) pagerLayout.scrollToPositionWithOffset(list.initialPosition, 0);
        addOnScrollListener(new OnScrollListener() {
            @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
                if (dy != 0) direction = Integer.signum(dy);
            }

            @Override public void onScrollStateChanged(RecyclerView rv, int state) {
                if (!closed && state == SCROLL_STATE_IDLE) {
                    int pos = centeredPosition();
                    if (pos >= 0) host.settled(pos);
                }
            }
        });
    }

    void close() { closed = true; }
    int direction() { return direction; }
    void itemsInserted(int start, int count) { adapter.notifyItemRangeInserted(start, count); }
    PageView pageAt(int pos) { return adapter.pageAt(pos); }

    private int centeredPosition() {
        if (pagerLayout == null) return -1;
        int first = pagerLayout.findFirstVisibleItemPosition();
        int last = pagerLayout.findLastVisibleItemPosition();
        if (first < 0 || last < 0) return -1;
        int best = -1;
        long bestArea = -1;
        android.graphics.Rect rect = new android.graphics.Rect();
        for (int i = first; i <= last; i++) {
            View view = pagerLayout.findViewByPosition(i);
            if (view == null) continue;
            view.getHitRect(rect);
            long area = (long) Math.max(0, rect.height()) * Math.max(0, rect.width());
            if (area > bestArea) { bestArea = area; best = i; }
        }
        return best;
    }

    /** 一页 = 一块全屏 TextureView + 取地址时的转圈 + 出错时的一行字。 */
    final class PageView extends FrameLayout implements TextureView.SurfaceTextureListener {
        final TextureView texture;
        final ProgressBar spin;
        final TextView error;
        int pos = -1;
        boolean surfaceReady;

        PageView(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture = new TextureView(context);
            texture.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture.setSurfaceTextureListener(this);
            addView(texture);

            spin = new ProgressBar(context);
            LayoutParams spinParams = new LayoutParams(dp(36), dp(36), Gravity.CENTER);
            spin.setLayoutParams(spinParams);
            spin.setVisibility(View.GONE);
            addView(spin);

            error = new TextView(context);
            error.setTextColor(0xFFE9E9EC);
            error.setTextSize(13f);
            error.setGravity(Gravity.CENTER);
            error.setPadding(dp(24), dp(24), dp(24), dp(24));
            error.setVisibility(View.GONE);
            addView(error, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER));
        }

        void showRetry(Runnable retry) {
            spin.setVisibility(View.GONE);
            error.setText("这一条播放失败，点此重试");
            error.setOnClickListener(v -> { if (!closed) retry.run(); });
            error.setVisibility(View.VISIBLE);
        }

        @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
            surfaceReady = true;
            if (!closed && pageAt(pos) == this) host.available(this);
        }

        private int dp(float dp) { return Math.round(dp * getResources().getDisplayMetrics().density); }

        @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
            // 横竖屏切换时等布局稳定，回调前排除已回收或被重用的视图。
            int target = pos;
            postDelayed(() -> {
                if (closed || !surfaceReady || target != pos || pageAt(pos) != this) return;
                host.resized(this);
            }, 160);
        }

        @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
            surfaceReady = false;
            if (!closed) host.detached(this);
            return true;
        }

        @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {}
    }

    private class FeedAdapter extends RecyclerView.Adapter<FeedViewHolder> {
        final Map<Integer, PageView> live = new HashMap<Integer, PageView>();

        @Override public FeedViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new FeedViewHolder(new PageView(parent.getContext()));
        }

        @Override public void onBindViewHolder(FeedViewHolder holder, int position) {
            PageView pv = holder.page;
            pv.pos = position;
            pv.spin.setVisibility(View.GONE);
            pv.error.setVisibility(View.GONE);
            pv.error.setOnClickListener(null);
            pv.texture.setSurfaceTextureListener(pv);
            // 复用的 View 上 SurfaceTexture 已经存在，setSurfaceTextureListener
            // 不会再回调 onSurfaceTextureAvailable。不在这儿补一手的话
            // surfaceReady 永远是 false，attachVout 次次跳过 —— 黑屏。
            pv.surfaceReady = pv.texture.isAvailable();
            live.put(position, pv);
            if (!closed && pv.surfaceReady) host.available(pv);
        }

        @Override public void onViewRecycled(FeedViewHolder holder) {
            PageView page = holder.page;
            live.remove(page.pos, page);
            if (!closed) host.detached(page);
            page.surfaceReady = false;
        }

        @Override public int getItemCount() { return list.pageCount(); }

        PageView pageAt(int pos) {
            PageView pv = live.get(pos);
            if (pv != null && pv.pos == pos) return pv;
            // findViewByPosition 兜底：live 表可能被回收时序打乱
            View view = pagerLayout == null ? null : pagerLayout.findViewByPosition(pos);
            return view instanceof PageView ? (PageView) view : null;
        }
    }

    private static class FeedViewHolder extends RecyclerView.ViewHolder {
        final PageView page;
        FeedViewHolder(PageView page) {
            super(page);
            this.page = page;
        }
    }
}
