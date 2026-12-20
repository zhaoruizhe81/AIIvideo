package com.huangguo.mobile;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, shadows = SourcePackageStoreTest.TestAssets.class)
public class SourcePackageStoreTest {
    private Context context;

    // 测试构建将真实 assets 放在 JVM 资源路径下。
    @Implements(AssetManager.class)
    public static class TestAssets extends org.robolectric.shadows.ShadowArscAssetManager9 {
        @Implementation protected java.io.InputStream open(String name) {
            return SourcePackageStoreTest.class.getResourceAsStream("/" + name);
        }
    }

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
    }

    private SourcePackage.Data source(String ref, String id, int version) throws Exception {
        JSONObject site = new JSONObject().put("web", new JSONObject().put("spider", ref));
        String js = "window.__spiderSite = {id:'" + id + "', version:" + version
                + ", hosts:['a.test', /* 注释 */ 'b.test'], requires:'>=1'}";
        return new SourcePackage.Data(site, id == null ? null : js.getBytes(StandardCharsets.UTF_8),
                "测试源", String.valueOf(version), "作者");
    }

    @Test public void previewInstallSwitchAndExport() throws Exception {
        SourcePackage.Data first = source("https://a.test/demo.js?v=2#x", "demo", 1);
        first.site.put("__url", "https://injected.test/site.json");
        JSONObject info = SourcePackageStore.inspect(context, first);
        assertFalse(info.getBoolean("installed"));
        assertEquals("demo", info.getString("spiderId"));
        assertEquals("b.test", info.getJSONArray("hosts").getString(1));
        assertFalse(SpiderStore.installDir(context).exists());
        assertFalse(SourceConfig.listFile(context).exists());
        assertFalse(SourceConfig.has(context));
        SourcePackageStore.install(context, first);
        String url = SourceConfig.activeUrl(context);
        assertTrue(url.matches("aiisource://[0-9a-f]{64}"));
        assertTrue(SourcePackageStore.inspect(context, first).getBoolean("installed"));
        assertFalse(SpiderStore.has(context, "demo"));
        SourceConfig.note(context, url, "备注");
        SourcePackageStore.install(context, source("demo", "demo", 2));
        assertEquals(2, SpiderStore.forCall(context, "demo").version);
        SpiderStore.installBytes(context, "https://remote.test/demo.js", source("demo", "demo", 3).script);
        boolean[] cached = {false};
        assertNull(SourceConfig.applySource(context, url, false, cached));
        assertTrue(cached[0]);
        assertEquals(SourceConfig.identity(first.site), SourceConfig.identity(SourceConfig.read(context)));
        assertEquals(1, SpiderStore.forCall(context, "demo").version);
        assertEquals(2, SourceConfig.list(context).getJSONArray("saved").length());
        assertEquals("备注", SourceConfig.list(context).getJSONArray("saved").getJSONObject(0).getString("alias"));
        SourcePackage.Data exported = SourcePackage.read(new ByteArrayInputStream(
                SourcePackage.encode(SourcePackageStore.current(context))));
        assertFalse(exported.site.has("__url"));
        assertArrayEquals(first.script, exported.script);
        assertEquals("作者", exported.author);
        assertEquals("1", exported.version);
        assertTrue(SpiderStore.forCall(context, "demo").file.delete());
        assertThrows(IOException.class, () -> SpiderStore.forCall(context, "demo"));
        assertThrows(IOException.class, () -> SourcePackageStore.current(context));
        assertNotNull(SourceConfig.applySource(context, url, true, cached));
        SourceConfig.forget(context, url);
        assertFalse(SourcePackageStore.directory(context, url).exists());
        assertEquals(3, SpiderStore.forCall(context, "demo").version);
    }

    @Test public void rejectsInvalidPackagesWithoutWriting() throws Exception {
        assertThrows(IOException.class, () -> SourcePackageStore.inspect(context, source("demo", null, 1)));
        assertThrows(IOException.class, () -> SourcePackageStore.install(context, source("demo", "other", 1)));
        assertThrows(IOException.class, () -> SourcePackageStore.install(context, source("", "other", 1)));
        SourcePackage.Data bad = source("demo", "demo", 1);
        bad.site.put("cover", new JSONObject().put("transformation", "broken"));
        assertThrows(IOException.class, () -> SourcePackageStore.inspect(context, bad));
        assertFalse(SpiderStore.installDir(context).exists());
        assertFalse(SourceConfig.listFile(context).exists());
        assertFalse(SourceConfig.has(context));
    }

    @Test public void saveFailureRollsBackListAndPackage() throws Exception {
        SourcePackageStore.install(context, source("demo", "demo", 1));
        String url = SourceConfig.activeUrl(context);
        File blocked = new File(context.getFilesDir(), SourceConfig.FILE_NAME + ".tmp");
        assertTrue(blocked.mkdir());
        SourcePackage.Data next = source("other", "other", 2);
        assertThrows(IOException.class, () -> SourcePackageStore.install(context, next));
        assertEquals(url, SourceConfig.activeUrl(context));
        assertEquals(1, SourceConfig.list(context).getJSONArray("saved").length());
        assertFalse(SourcePackageStore.inspect(context, next).getBoolean("installed"));
        assertEquals(1, SpiderStore.forCall(context, "demo").version);
    }

    @Test public void legacyExportUsesDeclaredIdEvenWhenRenamed() throws Exception {
        SourcePackage.Data data = source("https://a.test/demo.js?v=1", "demo", 1);
        SourceConfig.save(context, data.site.put("__url", "https://a.test/source.json"));
        assertThrows(IOException.class, () -> SourcePackageStore.current(context));
        SpiderStore.installBytes(context, "https://a.test/demo.js", data.script);
        File dir = SpiderStore.installDir(context);
        assertTrue(new File(dir, "demo.js").renameTo(new File(dir, "legacy.js")));
        assertArrayEquals(data.script, SourcePackageStore.current(context).script);
        assertFalse(SourcePackageStore.current(context).site.has("__url"));
    }

    @Test public void restPackageNeedsNoScript() throws Exception {
        JSONObject web = new JSONObject().put("paths", new JSONObject().put("home", "/home").put("detail", "/{id}"))
                .put("categories", new JSONObject().put("a", "a"));
        JSONObject site = new JSONObject().put("origin", "https://a.test").put("web", web);
        SourcePackageStore.install(context, new SourcePackage.Data(site, null, "REST", "", ""));
        assertNull(SourcePackageStore.current(context).script);
        assertEquals(SourceConfig.identity(site), SourceConfig.identity(SourceConfig.read(context)));
    }
}
