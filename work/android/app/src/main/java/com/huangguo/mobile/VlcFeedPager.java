package com.huangguo.mobile;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;

/** 管理分页视图和纹理生命周期，播放器只接收仍属当前列表的回调。 */
final class VlcFeedPager extends RecyclerView {
    interface Host {
        void settled(int pos);
        void available(PageView page);
        void resized(PageView page);
        void detached(PageView page);
        void moving();
        void updated(PageView page);
        void cover(PageView page);
    }

    private final Host host;
    private final VlcPlaylist list;
    private final LinearLayoutManager pagerLayout;
    private int dragStart = NO_POSITION, releaseTarget = NO_POSITION;
    private float downY;
    private final PagerSnapHelper snap = new PagerSnapHelper() {
        @Override public int findTargetSnapPosition(LayoutManager layout, int vx, int vy) {
            return releaseTarget >= 0 ? releaseTarget : super.findTargetSnapPosition(layout, vx, vy);
        }

        @Override public View findSnapView(LayoutManager layout) {
            View target = releaseTarget >= 0 ? layout.findViewByPosition(releaseTarget) : null;
            return target != null ? target : super.findSnapView(layout);
        }
    };
    // 过滤仅改变适配器坐标。会话、桥游标、事件和播放器始终使用原列表页码。
    private final ArrayList<Integer> visible = new ArrayList<>();
    private final HashSet<String> hidden = new HashSet<>();
    private final FeedAdapter adapter = new FeedAdapter();
    private boolean closed;
    private int direction = 1;
    private int settled = NO_POSITION;
    private final Runnable commit = this::commitSnap;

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
        snap.attachToRecyclerView(this);
        append(0, list.pageCount());
        setItemAnimator(null);
        adapter.setHasStableIds(true);
        setAdapter(adapter);
        if (list.initialPosition > 0) pagerLayout.scrollToPositionWithOffset(list.initialPosition, 0);
        addOnScrollListener(new OnScrollListener() {
            @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
                if (dy != 0) direction = Integer.signum(dy);
                if (getScrollState() == SCROLL_STATE_IDLE) scheduleSnap();
            }

            @Override public void onScrollStateChanged(RecyclerView rv, int state) {
                if (closed) return;
                if (state == SCROLL_STATE_IDLE) scheduleSnap();
                else {
                    settled = NO_POSITION;
                    host.moving();
                }
            }
        });
    }

    // 抬手时最后几帧的速度可能反向或为零。长拖以整段手势为准，短划仍由系统判速。
    static int dragTarget(int start, int count, float travel, int height) {
        if (start < 0 || start >= count || height <= 0 || Math.abs(travel) < height / 3f) return NO_POSITION;
        return Math.max(0, Math.min(count - 1, start + (travel > 0 ? 1 : -1)));
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            dragStart = settledAt(settled) ? visible.indexOf(settled) : NO_POSITION;
            downY = event.getY();
        } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_CANCEL) {
            dragStart = NO_POSITION;
        } else if (action == MotionEvent.ACTION_UP && getScrollState() == SCROLL_STATE_DRAGGING) {
            releaseTarget = dragTarget(dragStart, visible.size(), downY - event.getY(), getHeight());
        }
        try { return super.dispatchTouchEvent(event); }
        finally { releaseTarget = NO_POSITION; }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        scheduleSnap();
    }

    void scheduleSnap() {
        if (closed) return;
        removeCallbacks(commit);
        post(commit);
    }

    void close() { closed = true; removeCallbacks(commit); }
    int direction() { return direction; }
    boolean settledAt(int pos) {
        return !closed && pos >= 0 && settled == pos && getScrollState() == SCROLL_STATE_IDLE
                && !pagerLayout.isSmoothScrolling();
    }

    private void append(int start, int count) {
        for (int pos = start; pos < start + count; pos++) {
            if (!hidden.contains(list.pageVideoId(pos))) visible.add(pos);
        }
    }

    void itemsInserted(int start, int count) {
        int before = visible.size();
        append(start, count);
        if (visible.size() > before) adapter.notifyItemRangeInserted(before, visible.size() - before);
    }

    void setHidden(String id, boolean hide) {
        if (hide) {
            hidden.add(id);
            return;
        }
        if (!hidden.remove(id)) return;
        // 撤销只插回被隐藏的页。全量重绑会销毁当前纹理，并让紧随其后的手势从旧下标起步。
        for (int pos = 0; pos < list.pageCount(); pos++) {
            if (!id.equals(list.pageVideoId(pos))) continue;
            int index = java.util.Collections.binarySearch(visible, pos);
            if (index >= 0) return;
            visible.add(~index, pos);
            adapter.notifyItemInserted(~index);
            return;
        }
    }

    boolean hidden(int pos) { return hidden.contains(list.pageVideoId(pos)); }

    int neighbor(int pos, int step) {
        int delta = step < 0 ? -1 : 1;
        for (int p = pos + delta; p >= 0 && p < list.pageCount(); p += delta) {
            if (!hidden(p)) return p;
        }
        return NO_POSITION;
    }

    int skipTarget(int pos, int step) {
        int target = neighbor(pos, step);
        return target >= 0 ? target : neighbor(pos, -step);
    }

    void refreshVisible(int anchor) {
        visible.clear();
        append(0, list.pageCount());
        int index = visible.indexOf(anchor);
        settled = NO_POSITION;
        adapter.notifyDataSetChanged();
        if (index >= 0) pagerLayout.scrollToPositionWithOffset(index, 0);
    }

    void goTo(int pos) {
        int index = visible.indexOf(pos);
        if (index >= 0) smoothScrollToPosition(index);
    }

    PageView pageAt(int pos) { return adapter.pageAt(pos); }

    void commitSnap() {
        if (closed || getScrollState() != SCROLL_STATE_IDLE || pagerLayout.isSmoothScrolling() || isComputingLayout()
                || hasPendingAdapterUpdates() || getHeight() == 0) return;
        View item = snap.findSnapView(pagerLayout);
        if (!(item instanceof PageView)) return;
        int index = getChildAdapterPosition(item);
        if (index < 0 || index >= visible.size()) return;
        int pos = visible.get(index);
        if (pageAt(pos) != item || hidden(pos)) return;
        int[] distance = snap.calculateDistanceToFinalSnap(pagerLayout, item);
        if (distance == null) return;
        if (distance[0] != 0 || distance[1] != 0) {
            smoothScrollBy(distance[0], distance[1]);
            return;
        }
        if (settled == pos) return;
        settled = pos;
        host.settled(pos);
    }

    /** 一页 = 一块全屏 TextureView + 取地址时的转圈 + 出错时的一行字。 */
    final class PageView extends FrameLayout implements TextureView.SurfaceTextureListener {
        final TextureView texture;
        final FrameLayout poster;
        final ImageView image;
        final TextView title;
        final ProgressBar spin;
        final TextView error;
        int pos = -1;
        boolean surfaceReady;
        Object token;

        PageView(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture = new TextureView(context);
            texture.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture.setSurfaceTextureListener(this);
            addView(texture);

            poster = new FrameLayout(context);
            poster.setBackgroundColor(0xff121318);
            title = new TextView(context);
            title.setTextColor(0xffe9e9ec);
            title.setTextSize(20);
            title.setGravity(Gravity.CENTER);
            title.setMaxLines(3);
            title.setPadding(dp(32), 0, dp(32), dp(144));
            poster.addView(title);
            image = new ImageView(context);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            poster.addView(image);
            addView(poster);

            spin = new ProgressBar(context);
            LayoutParams spinParams = new LayoutParams(dp(36), dp(36), Gravity.CENTER);
            spin.setLayoutParams(spinParams);
            spin.setVisibility(View.GONE);
            addView(spin);

            error = new TextView(context);
            error.setTextColor(0xFFE9E9EC);
            error.setTextSize(13f);
            error.setBackgroundColor(0xb0101014);
            error.setGravity(Gravity.CENTER);
            error.setPadding(dp(24), dp(24), dp(24), dp(24));
            error.setVisibility(View.GONE);
            addView(error, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER));
        }

        void message(String text, Runnable retry) {
            spin.setVisibility(View.GONE);
            error.setText(text);
            Object expected = token;
            error.setOnClickListener(v -> {
                if (!closed && token == expected && pageAt(pos) == this && error.getVisibility() == VISIBLE) retry.run();
            });
            error.setVisibility(View.VISIBLE);
        }

        void clearMessage() {
            error.setVisibility(GONE);
            error.setOnClickListener(null);
            error.setClickable(false);
        }

        @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
            if (texture.getSurfaceTexture() != st) return;
            surfaceReady = true;
            if (!closed && pageAt(pos) == this) host.available(this);
        }

        private int dp(float dp) { return Math.round(dp * getResources().getDisplayMetrics().density); }

        @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
            // 横竖屏切换时等布局稳定，回调前排除已回收或被重用的视图。
            Object expected = token;
            postDelayed(() -> {
                if (closed || !surfaceReady || expected != token || texture.getSurfaceTexture() != st || pageAt(pos) != this) return;
                host.resized(this);
            }, 160);
        }

        @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
            if (texture.getSurfaceTexture() != st) return true;
            surfaceReady = false;
            if (!closed) host.detached(this);
            token = new Object();
            poster.setVisibility(VISIBLE);
            return true;
        }

        @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {
            if (!closed && surfaceReady && texture.getSurfaceTexture() == st && pageAt(pos) == this) host.updated(this);
        }
    }

    private class FeedAdapter extends RecyclerView.Adapter<FeedViewHolder> {
        final Map<Integer, PageView> live = new HashMap<Integer, PageView>();

        @Override public FeedViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new FeedViewHolder(new PageView(parent.getContext()));
        }

        @Override public void onBindViewHolder(FeedViewHolder holder, int position) {
            PageView pv = holder.page;
            if (pv.pos >= 0) unbind(pv);
            pv.pos = visible.get(position);
            pv.token = new Object();
            pv.poster.setVisibility(VISIBLE);
            pv.title.setText(list.pageTitle(pv.pos));
            pv.spin.setVisibility(View.GONE);
            pv.clearMessage();
            pv.texture.setSurfaceTextureListener(pv);
            // 复用的 View 上 SurfaceTexture 已经存在，setSurfaceTextureListener
            // 不会再回调 onSurfaceTextureAvailable。不在这儿补一手的话
            // surfaceReady 永远是 false，attachVout 次次跳过 —— 黑屏。
            pv.surfaceReady = pv.texture.isAvailable();
            live.put(pv.pos, pv);
            if (!closed && list.feedListMode) host.cover(pv);
            if (!closed && pv.surfaceReady) host.available(pv);
        }

        @Override public void onViewRecycled(FeedViewHolder holder) {
            unbind(holder.page);
        }

        private void unbind(PageView page) {
            live.remove(page.pos, page);
            if (!closed) host.detached(page);
            page.pos = NO_POSITION;
            page.token = null;
            page.surfaceReady = false;
            page.image.setTag(null);
            page.image.setImageDrawable(null);
            page.clearMessage();
        }

        @Override public long getItemId(int index) { return visible.get(index); }
        @Override public int getItemCount() { return visible.size(); }

        PageView pageAt(int pos) {
            PageView pv = live.get(pos);
            return pv != null && pv.pos == pos ? pv : null;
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
