package com.huangguo.mobile;

import java.io.*;
import java.util.zip.*;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class SourcePackageTest {
    private static SourcePackage.Data sample(byte[] script) throws Exception {
        return new SourcePackage.Data(new JSONObject().put("title", "中文}\\\""), script, "测试", "2", "作者");
    }

    private static SourcePackage.Data read(byte[] file) throws Exception {
        return SourcePackage.read(new ByteArrayInputStream(file));
    }

    @Test public void roundTrip() throws Exception {
        for (byte[] script : new byte[][]{null, "// 测试".getBytes(UTF_8)}) {
            SourcePackage.Data original = sample(script);
            SourcePackage.Data copy = read(SourcePackage.encode(original));
            assertEquals(original.site.toString(), copy.site.toString());
            assertEquals("测试", copy.name);
            assertEquals("2", copy.version);
            assertEquals("作者", copy.author);
            assertArrayEquals(script, copy.script);
        }
    }

    @Test public void rejectsTruncationAndInvalidEncoding() throws Exception {
        byte[] file = SourcePackage.encode(sample(null));
        assertThrows(IOException.class, () -> read(java.util.Arrays.copyOf(file, file.length - 1)));
        assertThrows(IOException.class, () -> read(new byte[4194305]));
        assertThrows(IOException.class, () -> SourcePackage.encode(sample(new byte[]{(byte) 0xff})));
    }

    private static byte[] zip(String name, byte[] site, int version, String hash) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry("manifest.json"));
            out.write(new JSONObject().put("format", "aiisource").put("name", "测试").put("formatVersion", version)
                    .put("siteSha256", hash).toString().getBytes(UTF_8));
            out.putNextEntry(new ZipEntry(name));
            out.write(site);
        }
        return bytes.toByteArray();
    }

    @Test public void rejectsTamperingUnknownVersionAndPath() throws Exception {
        byte[] site = "{}".getBytes(UTF_8);
        String hash = SourcePackage.digest(site);
        assertEquals("", read(zip("site.json", site, 1, hash)).author);
        assertThrows(IOException.class, () -> read(zip("../site.json", site, 1, hash)));
        assertThrows(IOException.class, () -> read(zip("site.json", site, 2, hash)));
        assertThrows(IOException.class, () -> read(zip("site.json", site, 1, "bad")));
        assertThrows(IOException.class, () -> read(zip("site.json", new byte[1048577], 1, hash)));
        byte[] deep = ("{\"a\":".repeat(65) + "0" + "}".repeat(65)).getBytes(UTF_8);
        assertThrows(IOException.class, () -> read(zip("site.json", deep, 1, SourcePackage.digest(deep))));
    }
}
