package com.huangguo.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import com.huangguo.mobile.OfflineDatabase.Item;
import com.huangguo.mobile.OfflineDatabase.Records;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** 一次只写一集，重新启动后按入队顺序接管被中断的任务。 */
public final class OfflineService extends Service {
    private static final String CHANNEL = "offline-video";
    private static final int NOTICE = 1841;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static volatile OfflineService current;
    private volatile Attempt active;
    private volatile int latest;
    private volatile boolean stopped;
    private ConnectivityManager network;
    private NotificationManager notifications;
    private PendingIntent open;

    static void start(Context context) {
        OfflineService service = current;
        if (service != null && !service.stopped && service.active != null) return;
        try {
            context.startForegroundService(new Intent(context, OfflineService.class));
        } catch (IllegalStateException | SecurityException e) {
            // 后台启动受限时保留队列，下次进入前台重新接管。
            Log.w("HG.Offline", "等待应用回到前台", e);
        }
    }

    static void wake() {
        OfflineService service = current;
        if (service != null && !service.stopped) service.schedule();
    }

    static void cancel(String token) {
        OfflineService service = current;
        Attempt job = service == null ? null : service.active;
        if (job != null && token.equals(job.item.token)) job.stop();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        network = getSystemService(ConnectivityManager.class);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "视频下载",
                NotificationManager.IMPORTANCE_LOW));
        Intent intent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        startForeground(NOTICE, notice("正在准备下载", "", -1));
        current = this;
        network.registerDefaultNetworkCallback(callback);
    }

    private Notification notice(String title, String text, int percent) {
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(open).setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true)
                .setProgress(100, Math.max(0, percent), percent < 0).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        latest = id;
        schedule();
        return START_STICKY;
    }

    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network net, NetworkCapabilities caps) { changed(); }
        @Override public void onLost(Network net) { changed(); }
        private void changed() {
            Attempt job = active;
            if (job != null && !allowed(job.item)) job.stop();
            schedule();
        }
    };

    private boolean allowed(Item item) {
        return allowed(network, item.wifi);
    }

    static boolean allowed(ConnectivityManager network, boolean wifiOnly) {
        NetworkCapabilities caps = network.getNetworkCapabilities(network.getActiveNetwork());
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && (!wifiOnly || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
    }

    private void schedule() {
        int id = latest;
        if (stopped || id == 0) return;
        WORKER.execute(() -> {
            try {
                while (!stopped && latest == id) {
                    Attempt next = take(id);
                    if (next == null) return;
                    next.run();
                }
            } catch (RuntimeException e) {
                Log.e("HG.Offline", "下载队列中断", e);
                stopSelfResult(id);
            }
        });
    }

    private Attempt take(int id) {
        synchronized (OfflineStore.class) {
            if (stopped || latest != id) return null;
            Records records = OfflineDatabase.records(this);
            boolean waiting = false, wifiOnly = true;
            for (Item item : records.queue()) {
                if (!allowed(item)) {
                    waiting = true;
                    wifiOnly &= item.wifi;
                    if (!"waiting".equals(item.status)) {
                        item.status = "waiting";
                        records.update(item);
                    }
                    continue;
                }
                item.status = "running";
                records.update(item);
                active = new Attempt(records, item);
                return active;
            }
            if (waiting) notifications.notify(NOTICE, notice(wifiOnly ? "等待 Wi-Fi" : "等待网络连接", "连接后继续下载", -1));
            else stopSelfResult(id);
            return null;
        }
    }

    private final class Attempt implements OfflineTransfer.Observer {
        final Records records;
        final Item item;
        volatile OfflineTransfer transfer;
        volatile boolean interrupted;
        long last;

        Attempt(Records records, Item item) { this.records = records; this.item = item; }

        void stop() {
            interrupted = true;
            OfflineTransfer task = transfer;
            if (task != null) task.cancel();
        }

        @Override public boolean cancelled() { return stopped || interrupted; }

        @Override public void progress(long bytes, long total) {
            item.bytes = bytes;
            item.total = total;
            long now = SystemClock.elapsedRealtime();
            if (now - last < 700) return;
            last = now;
            synchronized (OfflineStore.class) {
                if (cancelled()) return;
                records.update(item);
                int percent = total > 0 ? (int) Math.min(99, 100.0 * bytes / total) : -1;
                String text = percent >= 0 ? percent + "%" : bytes / 1024 + " KiB";
                notifications.notify(NOTICE, notice(item.title + " · 第 " + item.episode + " 集", text, percent));
            }
        }

        void run() {
            File dir = new File(OfflineStore.root(OfflineService.this), item.token);
            String failure = null;
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
                if (OfflineStore.ready(dir) == null) {
                    SiteProfile profile = SiteProfile.candidate(OfflineService.this, new JSONObject(item.profile));
                    transfer = new OfflineTransfer(profile, this);
                    if (cancelled()) return;
                    progress(item.bytes, item.total);
                    String name = transfer.download(item.url, dir, item.height);
                    if (!("video.mp4".equals(name) || "index.m3u8".equals(name)) || new File(dir, name).length() == 0) {
                        throw new IOException();
                    }
                }
            } catch (Exception e) {
                failure = e instanceof OfflineTransfer.Failure ? e.getMessage() : "下载中断，请检查网络和存储空间后重试";
                if (failure == null || failure.isEmpty()) failure = "下载失败，请重试";
                if (!cancelled()) Log.w("HG.Offline", "传输失败 " + e.getClass().getSimpleName());
            } finally {
                synchronized (OfflineStore.class) {
                    active = null;
                    if (cancelled()) {
                        if (records.find(item.token) == null) OfflineStore.removeFiles(dir);
                    } else {
                        if (failure == null) finish(dir);
                        else if (!allowed(item)) item.status = "waiting";
                        else { item.status = "failed"; item.error = failure; }
                        records.update(item);
                    }
                }
            }
        }

        private void finish(File dir) {
            File marker = new File(dir, ".ready");
            try {
                if (!marker.isFile() && !marker.createNewFile()) throw new IOException();
                File[] files = dir.listFiles();
                if (files == null || OfflineStore.ready(dir) == null) throw new IOException();
                item.bytes = 0;
                for (File file : files) if (file.isFile()) item.bytes += file.length();
                item.total = item.bytes;
                item.status = "done";
                item.url = item.profile = "";
            } catch (IOException error) {
                item.status = "failed";
                item.error = "离线文件保存失败，请检查剩余空间";
            }
        }
    }

    @Override public void onTimeout(int id, int type) {
        stopped = true;
        Attempt job = active;
        if (job != null) job.stop();
        stopSelf();
    }

    @Override public void onDestroy() {
        stopped = true;
        if (current == this) current = null;
        Attempt job = active;
        if (job != null) job.stop();
        network.unregisterNetworkCallback(callback);
        super.onDestroy();
    }
}
