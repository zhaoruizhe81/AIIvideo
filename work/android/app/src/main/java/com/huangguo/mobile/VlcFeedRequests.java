package com.huangguo.mobile;

import com.huangguo.mobile.VlcPageBridge.EpisodeResolution;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 主线程管理当前页和一个邻页。中断只代表取消桥轮询，网页已发出的请求另计。 */
final class VlcFeedRequests {
    interface Resolver { EpisodeResolution resolve(String id, int episode); }
    interface Listener { void resolved(int pos, boolean prefetch, EpisodeResolution result); }

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2), r -> new Thread(r, "vlc-episode"));
    private final Map<Integer, Job> pending = new HashMap<>();
    private final VlcSession session;
    private final VlcPlaylist list;
    private final Executor ui;
    private final Resolver resolver;
    private final Listener listener;

    VlcFeedRequests(VlcSession session, VlcPlaylist list, Executor ui, Resolver resolver, Listener listener) {
        this.session = session;
        this.list = list;
        this.ui = ui;
        this.resolver = resolver;
        this.listener = listener;
    }

    private final class Job {
        final int generation = session.generation();
        final int pos;
        final String id, source;
        final int episode;
        boolean prefetch;
        Future<?> task;

        Job(int pos, boolean prefetch) {
            this.pos = pos;
            this.prefetch = prefetch;
            id = list.pageVideoId(pos);
            source = list.pageSource(pos);
            episode = list.pageEpisode(pos);
        }

        void finish(EpisodeResolution result) {
            if (!pending.remove(pos, this) || generation != session.generation()) return;
            session.endResolve(pos);
            if (id.equals(list.pageVideoId(pos)) && source.equals(list.pageSource(pos))
                    && episode == list.pageEpisode(pos)) listener.resolved(pos, prefetch, result);
        }
    }

    void request(int pos, boolean prefetch) {
        if (workers.isShutdown() || pos < 0 || pos >= list.pageCount()) return;
        for (Job other : new ArrayList<>(pending.values())) {
            if (other.pos != pos && other.prefetch == prefetch) cancel(other);
        }
        Job existing = pending.get(pos);
        if (existing != null) {
            if (!prefetch) existing.prefetch = false;
            return;
        }
        if (!session.beginResolve(pos)) return;
        Job job = new Job(pos, prefetch);
        pending.put(pos, job);
        job.task = workers.submit(() -> {
            try {
                EpisodeResolution result = resolver.resolve(job.id, job.episode);
                ui.execute(() -> job.finish(result));
            } catch (RuntimeException error) {
                ui.execute(() -> job.finish(null));
            }
        });
    }

    void retain(int current) {
        for (Job job : new ArrayList<>(pending.values())) {
            if (job.pos != current) cancel(job);
            else job.prefetch = false;
        }
    }

    private void cancel(Job job) {
        pending.remove(job.pos);
        if (job.generation == session.generation()) session.endResolve(job.pos);
        job.task.cancel(true);
        workers.purge();
        android.util.Log.d("HG.Vlc", "feed-poll-cancel page=" + job.pos);
    }

    void close() {
        retain(-1);
        workers.shutdownNow();
    }
}
