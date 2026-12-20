package com.huangguo.mobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/** 每份本地源占用 spiders 下一个独立目录，顶层的旧脚本扫描和远端安装都不会碰到它。 */
final class SourcePackageStore {
    private static final String PREFIX = "aiisource://";

    private SourcePackageStore() {}

    static boolean local(String url) {
        return url != null && url.startsWith(PREFIX);
    }

    static File directory(Context context, String url) throws IOException {
        if (!local(url) || !url.substring(PREFIX.length()).matches("[0-9a-f]{64}")) {
            throw new IOException("本地源地址无效");
        }
        return new File(SpiderStore.installDir(context), url.substring(PREFIX.length()));
    }

    private static String url(SourcePackage.Data data) throws Exception {
        JSONArray fields = new JSONArray().put(data.site).put(data.name).put(data.version).put(data.author)
                .put(data.script == null ? "" : SourcePackage.digest(data.script));
        return PREFIX + SourcePackage.digest(fields.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String scriptId(JSONObject site) throws Exception {
        JSONObject web = site.optJSONObject("web");
        Object raw = web == null ? null : web.opt("spider");
        if (raw == null) return "";
        if (!(raw instanceof String)) throw new IOException("web.spider 请填写脚本 id 或 HTTPS 地址");
        String id = ((String) raw).trim();
        if (id.isEmpty()) return "";
        if (id.regionMatches(true, 0, "https://", 0, 8)) {
            URI uri = new URI(id);
            if (uri.getHost() == null || uri.getUserInfo() != null) throw new IOException("脚本地址无效");
            String path = uri.getRawPath().replaceAll("/+$", "");
            id = path.substring(path.lastIndexOf('/') + 1).replaceFirst("(?i)\\.js$", "");
        }
        if (!id.matches("[a-z0-9][a-z0-9_-]{0,31}")) throw new IOException("脚本 id 无效");
        return id;
    }

    private static SourcePackage.Data clean(SourcePackage.Data data) throws Exception {
        JSONObject site = new JSONObject(data.site.toString());
        site.remove("__url");
        if (site.has("spider")) throw new IOException("请在 web.spider 中声明唯一的脚本引用");
        return new SourcePackage.Data(site, data.script, data.name, data.version, data.author);
    }

    private static String verify(Context context, SourcePackage.Data data) throws Exception {
        String id = scriptId(data.site);
        if (id.isEmpty() && data.script != null) throw new IOException("源配置没有声明脚本");
        if (!id.isEmpty() && data.script == null) throw new IOException("源文件缺少脚本：" + id);
        if (data.script != null) SpiderStore.checkPackage(id, data.script);
        String problem = SourceConfig.verify(context, data.site);
        if (problem != null) throw new IOException(problem);
        return id;
    }

    private static void hosts(Set<String> out, JSONObject part, String key) {
        JSONArray values = part == null ? null : part.optJSONArray(key);
        if (values == null) return;
        for (int i = 0; i < values.length(); i++) {
            Object host = values.opt(i);
            if (host instanceof String && !((String) host).isEmpty()) out.add((String) host);
        }
    }

    static JSONObject inspect(Context context, SourcePackage.Data input) throws Exception {
        SourcePackage.Data data = clean(input);
        String id = verify(context, data);
        Set<String> hosts = new LinkedHashSet<>();
        if (data.script != null) SpiderStore.declaredHosts(data.script, hosts);
        hosts(hosts, data.site.optJSONObject("http"), "hosts");
        hosts(hosts, data.site.optJSONObject("cover"), "allowedHosts");
        String url = url(data);
        return new JSONObject().put("name", data.name).put("version", data.version).put("author", data.author)
                .put("origin", data.site.optString("origin", "")).put("hosts", new JSONArray(hosts))
                .put("spiderId", id).put("installed", directory(context, url).isDirectory());
    }

    private static SourcePackage.Data load(Context context, String url) throws Exception {
        File dir = directory(context, url);
        JSONObject record = SourceConfig.readJson(new File(dir, "source.json"));
        if (record == null) throw new IOException("本地源文件缺失或损坏，请重新导入");
        JSONObject site = record.getJSONObject("site");
        String id = scriptId(site);
        byte[] script = id.isEmpty() ? null : SpiderStore.scriptBytes(new File(dir, id + ".js"));
        SourcePackage.Data data = new SourcePackage.Data(site, script, record.getString("name"),
                record.getString("version"), record.getString("author"));
        if (!url.equals(url(data))) throw new IOException("本地源文件校验失败，请重新导入");
        verify(context, data);
        return data;
    }

    static void remove(File dir) {
        StringBuilder failed = new StringBuilder();
        SourceConfig.wipe(dir, failed);
        if (failed.length() > 0) UserSource.log("清理本地源失败：" + failed);
    }

    static JSONObject install(Context context, SourcePackage.Data input) throws Exception {
        SourcePackage.Data data = clean(input);
        String id = verify(context, data);
        String url = url(data);
        File dir = directory(context, url);
        JSONObject result = new JSONObject().put("name", data.name);
        synchronized (SourceConfig.class) {
            File backup = new File(dir.getParentFile(), dir.getName() + ".old");
            if (backup.exists()) remove(backup);
            boolean replace = dir.exists();
            if (replace && !dir.renameTo(backup)) throw new IOException("备份本地源失败");
            try {
                if (!dir.mkdirs()) throw new IOException("创建本地源目录失败");
                if (data.script != null) SpiderStore.writePackage(dir, id, data.script);
                SourceConfig.writeJson(new File(dir, "source.json"), new JSONObject().put("site", data.site)
                        .put("name", data.name).put("version", data.version).put("author", data.author));
                activate(context, url);
            } catch (Exception failure) {
                remove(dir);
                if (replace && !backup.renameTo(dir)) throw new IOException("恢复本地源失败", failure);
                throw failure;
            }
            if (replace) remove(backup);
        }
        AiiHttp.resetForSourceChange();
        SiteRepository.resetCoverFailureCache();
        return result;
    }

    static void activate(Context context, String url) throws Exception {
        synchronized (SourceConfig.class) {
            SourcePackage.Data data = load(context, url);
            File list = SourceConfig.listFile(context);
            JSONObject next = SourceConfig.remembered(context, url, data.name);
            // 保存旧清单副本，磁盘写满时仍可直接改名回滚。
            File backup = new File(list.getParentFile(), list.getName() + ".old");
            boolean hadList = list.exists();
            if (hadList) SourceConfig.writeJson(backup, SourceConfig.readJson(list));
            try {
                SourceConfig.writeJson(list, next);
                SourceConfig.save(context, data.site.put("__url", url));
            } catch (Exception failure) {
                if (!hadList) remove(list);
                else if (!backup.renameTo(list)) throw new IOException("恢复源清单失败", failure);
                throw failure;
            }
            if (hadList) remove(backup);
        }
    }

    static SourcePackage.Data current(Context context) throws Exception {
        synchronized (SourceConfig.class) {
            JSONObject site = SourceConfig.read(context);
            if (site == null) throw new IOException("当前没有已配置的源");
            String url = site.optString("__url", "");
            if (local(url)) return load(context, url);
            String id = scriptId(site);
            byte[] script = id.isEmpty() ? null : SpiderStore.legacyScript(context, id);
            String name = site.optString("name", "").trim();
            if (name.isEmpty()) name = SourceConfig.label(site);
            if (name.isEmpty()) name = SourceConfig.guessName(url);
            SourcePackage.Data data = clean(new SourcePackage.Data(site, script, name.isEmpty() ? "本地源" : name,
                    site.optString("version", ""), site.optString("author", "")));
            verify(context, data);
            return data;
        }
    }
}
