package com.huangguo.mobile;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class VlcOfflinePlaybackTest {
    private static final String KEY = "f09dd921-d288-4db0-8c02-e577f6eeaa10";
    private static final String URL = "offline:" + KEY;
    private static final String SOURCE = "hgsrc:spider|original";

    private static JSONObject payload() throws Exception {
        return new JSONObject().put("id", "001").put("episode", 7).put("source", SOURCE)
                .put("url", URL).put("start", 12345).put("at", 1)
                .put("alts", new JSONArray().put("https://example.test/other"));
    }

    @Test public void onlyExactDownloadIdsCanSelectLocalMedia() throws Exception {
        for (String bad : new String[]{"offline:", "offline:1-2-3-4-5", "offline:" + KEY.toUpperCase(java.util.Locale.ROOT),
                "OFFLINE:" + KEY, "offline://" + KEY, "offline:../" + KEY, URL + "/../video.mp4", URL + "%2f",
                URL + "?name=x", URL + "#x", URL + "\n", " " + URL, "file:///data/file.mp4", "/data/file.mp4",
                "content://media/1", "fd://3"}) {
            assertFalse(bad, OfflinePlayback.isUrl(bad));
            assertNull(bad, OfflinePlayback.media(null, bad));
            assertNull(bad, VlcPageBridge.parseEpisodeResolution(bad));
            JSONObject input = payload().put("url", bad);
            assertNull(bad, VlcPageBridge.parseEpisodeResolution(input.toString()));
            VlcSession session = new VlcSession();
            VlcPageBridge.seedEpisode(session, 0, input);
            assertNull(bad, session.urlOf(0));
        }
        assertFalse(VlcPageBridge.isHttpUrl(URL));
        assertEquals(URL, VlcPageBridge.parseEpisodeResolution(URL).url);
        assertEquals(URL, VlcPageBridge.parseEpisodeResolution(JSONObject.quote(URL)).url);
    }

    @Test public void localSeedAndResolvedEpisodeNeverExpireOrSwitchToNetwork() throws Exception {
        VlcSession session = new VlcSession();
        VlcPageBridge.seedEpisode(session, 0, payload());
        VlcPageBridge.EpisodeResolution local = VlcPageBridge.parseEpisodeResolution(payload().toString());
        assertEquals(0, local.alts.length);
        assertTrue(session.accept(1, local.url, new String[]{"https://example.test/ignored"}, local.at));
        for (int pos = 0; pos < 2; pos++) {
            session.beginPlayback(pos);
            assertEquals(URL, session.reusableUrl(pos));
            assertNull(session.altsOf(pos));
            assertNull(session.failOver(pos));
            assertFalse(session.requestRefresh(pos));
            assertEquals(URL, session.reusableUrl(pos));
        }
        JSONObject stream = payload().put("url", "https://example.test/stream")
                .put("alts", new JSONArray().put(URL).put("file:///tmp/test").put("https://example.test/backup"));
        assertArrayEquals(new String[]{"https://example.test/backup"},
                VlcPageBridge.parseEpisodeResolution(stream.toString()).alts);
    }

    @Test public void localResumeHonorsShortAndNearEndOffsets() {
        assertTrue(VlcProgress.shouldSeek(URL, 1200, 10000));
        assertTrue(VlcProgress.shouldSeek(URL, 9800, 10000));
        assertFalse(VlcProgress.shouldSeek(URL, 0, 10000));
        assertFalse(VlcProgress.shouldSeek(URL, 10000, 10000));
        assertFalse(VlcProgress.shouldSeek("https://example.test/video", 9800, 10000));
        assertTrue(VlcProgress.shouldSeek("https://example.test/video", 5300, 10000));
    }

    @Test public void localUriRequiresFinishedPrivateFileAndNoActiveSource() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SourceConfig.clear(context);
        ShadowBuild.setSupportedAbis(new String[]{"x86"});
        String command = PlayerControl.PREFIX + "native?payload=" + payload();
        File dir = new File(OfflineStore.root(context), KEY);
        assertTrue(dir.mkdirs());
        File file = new File(dir, "video.mp4");
        Files.write(file.toPath(), new byte[]{1});
        assertNull(OfflinePlayback.media(context, URL));
        assertEquals(OfflinePlayback.MISSING, UserSource.handle(context, null, command).getString("error"));
        File marker = new File(dir, ".ready");
        assertTrue(marker.createNewFile());
        assertEquals(Uri.fromFile(file), OfflinePlayback.media(context, URL));
        // 无源时可通过入口校验，走到测试设备的 ABI 检查。
        assertTrue(UserSource.handle(context, null, command).getBoolean("fallback"));
        JSONObject fileInput = payload().put("url", Uri.fromFile(file).toString())
                .put("feedList", new JSONArray().put(new JSONObject().put("id", "001")));
        assertEquals("没有有效的播放地址", PlayerControl.nativePlayer(context, fileInput.toString(),
                new JSONObject()).getString("error"));
        assertNull(OfflinePlayback.media(context, Uri.fromFile(file).toString()));
        assertTrue(file.delete());
        assertNull(OfflinePlayback.media(context, URL));
        File playlist = new File(dir, "index.m3u8");
        Files.write(playlist.toPath(), "#EXTM3U\n#EXTINF:2,\nseg0.ts\n#EXT-X-ENDLIST\n".getBytes("UTF-8"));
        assertEquals(Uri.fromFile(playlist), OfflinePlayback.media(context, URL));
        assertTrue(marker.delete());
        assertNull(OfflinePlayback.media(context, URL));
    }

    @Test public void progressFollowsDownloadAndOriginalLibraryAcrossSourceChanges() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> {
                OfflineDatabase.Records tasks = OfflineDatabase.records(context);
                OfflineDatabase.Item item = new OfflineDatabase.Item();
                item.token = KEY;
                item.id = "001";
                item.episode = 7;
                item.source = SOURCE;
                item.status = "done";
                tasks.insert(item);
                SourceConfig.save(context, new JSONObject("{web:{spider:'other'}}"));
                AppStore store = new AppStore(context);
                VlcPlaylist single = new VlcPlaylist(payload());
                VlcProgress.save(context, VlcProgress.record(single, 0, URL, 12345, 90000, false, ""));
                JSONObject last = PlayerControl.lastNativeSession(context, new JSONObject()).getJSONObject("session");
                assertEquals("single", last.getString("mode"));
                assertEquals(URL, last.getString("url"));
                assertEquals(SOURCE, last.getString("source"));
                assertTrue(PlayerControl.lastNativeSession(context, new JSONObject()).isNull("session"));
                store.recordProgress(last.put("completed", last.getBoolean("finished")));
                assertNull(store.getProgress("001", 7));
                assertEquals(12345, awaitProgress(tasks, false).position);

                SourceConfig.clear(context);
                VlcPlaylist list = new VlcPlaylist(payload().put("eps", new JSONArray("[2,7]")));
                VlcSession session = new VlcSession();
                session.finished(1);
                VlcProgress.save(context, VlcProgress.feedRecord(list, session, 1, URL, 0, 90000));
                assertTrue(awaitProgress(tasks, true).completed);
                JSONObject ended = PlayerControl.lastNativeSession(context, new JSONObject()).getJSONObject("session");
                assertEquals("feed", ended.getString("mode"));
                assertEquals(7, ended.getInt("episode"));
                store.recordProgress(ended.put("completed", ended.getBoolean("finished")));
                assertNull(store.getProgress("001", 7));
                SourceConfig.save(context, new JSONObject("{web:{spider:'original'}}"));
                assertTrue(store.getProgress("001", 7).getBoolean("completed"));

                VlcProgress.save(context, last.put("source", ""));
                assertTrue(PlayerControl.lastNativeSession(context, new JSONObject()).isNull("session"));
                assertEquals(12345, awaitProgress(tasks, false).position);
                return null;
            }).get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    private static OfflineDatabase.Item awaitProgress(OfflineDatabase.Records tasks, boolean completed) throws Exception {
        for (int i = 0; i < 200; i++) {
            OfflineDatabase.Item item = tasks.find(KEY);
            if (item.duration == 90000 && item.completed == completed) return item;
            Thread.sleep(10);
        }
        throw new AssertionError("离线进度未写入");
    }
}
