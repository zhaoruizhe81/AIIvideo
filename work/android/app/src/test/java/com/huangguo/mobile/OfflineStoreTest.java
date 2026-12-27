package com.huangguo.mobile;

import com.huangguo.mobile.OfflineDatabase.Item;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OfflineStoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void publishOnlyCompleteFilesAndRemovePartialData() throws Exception {
        File dir = temp.newFolder();
        File mp4 = new File(dir, "video.mp4");
        Files.write(mp4.toPath(), new byte[]{1,2,3});
        assertNull(OfflineStore.ready(dir));
        assertTrue(new File(dir, ".ready").createNewFile());
        assertEquals(mp4, OfflineStore.ready(dir));
        assertTrue(mp4.delete());
        File manifest = new File(dir, "index.m3u8");
        assertTrue(manifest.createNewFile());
        assertNull(OfflineStore.ready(dir));
        Files.write(manifest.toPath(), new byte[]{1});
        assertEquals(manifest, OfflineStore.ready(dir));
        assertTrue(new File(dir, "seg.part").createNewFile());
        assertTrue(OfflineStore.removeFiles(dir));
        assertFalse(dir.exists());
    }

    @Test public void pausedAndFinishedJobsCannotBeRestartedByAccident() {
        Item item = new Item();
        item.url = "https://example.org/video.mp4";
        for (String status : new String[]{"queued", "running", "waiting"}) {
            item.status = status;
            assertTrue(OfflineStore.transition(item, "pause"));
            assertFalse(item.pending());
            assertFalse(OfflineStore.transition(item, "pause"));
            assertTrue(OfflineStore.transition(item, "resume"));
            assertEquals("queued", item.status);
        }
        item.status = "done";
        assertFalse(OfflineStore.transition(item, "resume"));
        assertFalse(OfflineStore.transition(item, "pause"));
        item.status = "failed";
        item.url = "";
        assertFalse(OfflineStore.transition(item, "resume"));
    }

    @Test public void listingKeepsStringIdsAndHidesTransportCredentials() throws Exception {
        Item item = new Item();
        item.id = "007";
        item.url = "https://example.org/?signature=secret";
        item.profile = "secret";
        assertEquals("007", item.json().getString("id"));
        assertFalse(item.json().toString().contains("secret"));
    }

    @Test public void rejectNonHttpAndEmbeddedCredentials() throws Exception {
        for (String raw : new String[]{"file:///data/a", "offline:token", "https://u:p@example.org/a"}) {
            try {
                OfflineStore.address(new JSONObject().put("url", raw));
                fail(raw);
            } catch (IOException expected) { assertEquals("下载地址无效", expected.getMessage()); }
        }
    }
}
