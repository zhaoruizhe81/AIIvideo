package com.huangguo.mobile;

import static org.junit.Assert.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.Test;

public class LibraryTransferTest {
    @Test public void readsOneUtf8Document() throws Exception {
        assertEquals("片单", LibraryTransfer.readBackup(new ByteArrayInputStream(
                " {\"title\":\"片单\"}\n".getBytes(StandardCharsets.UTF_8))).getString("title"));
    }

    @Test public void rejectsInvalidFilesBeforeImport() {
        for (String input : new String[]{"", "[]", "{}{}", "{}\0", "{\"title\":", "[".repeat(30000)}) {
            assertThrows(Exception.class, () -> LibraryTransfer.readBackup(new ByteArrayInputStream(
                    input.getBytes(StandardCharsets.UTF_8))));
        }
        assertThrows(IOException.class, () -> LibraryTransfer.readBackup(new ByteArrayInputStream(
                new byte[]{'{', '}', (byte) 0xff})));
        assertThrows(LibraryTransfer.BackupTooLarge.class, () -> LibraryTransfer.readBackup(new ByteArrayInputStream(
                new byte[LibraryTransfer.LIMIT + 1])));
    }

    @Test public void exportLimitCountsUtf8Bytes() throws Exception {
        JSONObject data = new JSONObject().put("title", "片");
        int padding = LibraryTransfer.LIMIT - LibraryTransfer.encodeBackup(data).length;
        String title = "片" + "a".repeat(padding);
        assertEquals(LibraryTransfer.LIMIT, LibraryTransfer.encodeBackup(data.put("title", title)).length);
        assertThrows(LibraryTransfer.BackupTooLarge.class,
                () -> LibraryTransfer.encodeBackup(data.put("title", title + "a")));
    }
}
