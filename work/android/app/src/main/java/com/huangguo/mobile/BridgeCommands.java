package com.huangguo.mobile;

import android.util.Log;
import com.parse.ParseUser;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import org.json.JSONArray;
import org.json.JSONObject;

/** 每个主界面创建一份命令表，服务与该界面同寿命。 */
final class BridgeCommands {
    private static final int SHIELD_RETRY_MAX = 3;
    private final Map<String, Command> commands = new HashMap<>();
    private final MainActivity activity;
    private final DualContentRepository repository;
    private final AppStore store;
    private final AccountService account;
    private final Executor requests;
    private final UpdateManager updates;
    private final UpdateInstaller installer;

    BridgeCommands(MainActivity activity, DualContentRepository repository, AppStore store,
                   AccountService account, Executor requests, UpdateManager updates, UpdateInstaller installer) {
        this.activity = activity;
        this.repository = repository;
        this.store = store;
        this.account = account;
        this.requests = requests;
        this.updates = updates;
        this.installer = installer;
        registerCommands();
    }

    String pendingWriteOwner(String action) {
        return "bookmark".equals(action) || "clear-history".equals(action) || "clear-bookmarks".equals(action)
                ? store.libraryOwner() : null;
    }

    Object dispatchQueued(String action, JSONObject args, String owner) throws Exception {
        if (owner == null) return dispatch(action, args);
        Object result = store.writeForUser(owner, () -> dispatch(action, args));
        syncIfSignedIn(action);
        return result;
    }

    Object dispatch(String action, JSONObject args) throws Exception {
        // 旧页面启动时先查询内容状态，必须在查表前固定应答。
        if ("content-status".equals(action)) {
            return new JSONObject()
                    .put("source", "hongguo")
                    .put("unlocked", true)
                    .put("needsAgeConfirmation", false);
        }
        Command command = this.commands.get(action);
        if (command == null) {
            throw new IllegalArgumentException("未知请求");
        }
        long startedAt = System.currentTimeMillis();
        try {
            return command.run(args);
        } catch (Exception error) {
            if (!QUIET_COMMANDS.contains(action) && !Report.isOnce(error)) {
                Report.bridgeFailure(action, error, System.currentTimeMillis() - startedAt);
            }
            throw error;
        }
    }

    private static final java.util.Set<String> QUIET_COMMANDS =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "app-version", "content-status", "hot-ready", "cached"));

    private interface Command {
        Object run(JSONObject args) throws Exception;
    }

    private void registerCommands() {
        registerWindow();
        registerContent();
        registerAccount();
        registerDiagnostics();
        commands.put("check-update", args -> updates.check(args.optBoolean("manual")));
        commands.put("cached-update", args -> updates.cached());
        commands.put("download-update", args -> {
            installer.download(updates);
            return true;
        });

        // 旧版页面仍可能查询已经停用的热更接口。
        commands.put("hot-ready", args -> true);
        commands.put("apply-hot-update", args -> true);
        commands.put("check-hot-update", args -> new JSONObject().put("enabled", false));
        commands.put("hot-update-status", args -> new JSONObject().put("enabled", false));
    }

    private void registerWindow() {
        commands.put("app-version", args -> new JSONObject()
                .put("version", activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName)
                // debug 标志给前端做「封面诊断」入口的显隐（仅 debug 构建可见）。
                .put("debug", (activity.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0));
        commands.put("theme", args -> {
            String mode = args.optString("mode");
            if (mode.isEmpty()) {
                return activity.dark();
            }
            ThemeBridge.applyMode(activity, mode);
            return true;
        });
        commands.put("window-insets", args -> activity.statusBarInsetDp());
        commands.put("screen-corners", args -> activity.screenCorners());
        commands.put("quit", args -> {
            activity.runOnUiThread(() -> activity.finish());
            return true;
        });
    }

    private void registerContent() {
        commands.put("open-player", args -> {
            args.put("source", "hongguo");
            return true;
        });
        commands.put("cached", args -> store.cached(args.optString("key")));
        commands.put("detail", args -> {
            String id = args.optString(Text.ATTR_ID);
            JSONObject detail = repository.detail(id);
            store.saveCache("detail:" + id, detail);
            return detail;
        });
        commands.put("source", args ->
                control(UserSource.PREFIX, args));
        commands.put("player", args ->
                control(UserSource.PLAYER_PREFIX, args));
        commands.put("proxy", args ->
                control(UserSource.PROXY_PREFIX, args));
        commands.put("progress", args ->
                control(UserSource.PROGRESS_PREFIX, args));
        commands.put("http", args ->
                control(UserSource.HTTP_PREFIX, args));
        commands.put("cover", args -> repository.coverData(args.optString("url")));
        commands.put("library", args -> store.library());
        commands.put("clear-content-cache", args -> {
            store.clearCache();
            repository.clearCovers();
            return true;
        });
        commands.put("bookmark-state", args -> Boolean.valueOf(store.hasBookmark(args.optString(Text.ATTR_ID))));
        commands.put("get-progress", args -> store.getProgress(args.optString(Text.ATTR_ID), args.optInt("episode", 1)));
        commands.put("bookmark", args -> store.toggleBookmark(args));
        commands.put("clear-history", args -> {
            store.clearHistory();
            return true;
        });
        commands.put("clear-bookmarks", args -> {
            store.clearBookmarks();
            return true;
        });
        commands.put("spider", this::spider);
    }

    private void syncIfSignedIn(String action) {
        if (ParseUser.getCurrentUser() == null) return;
        requests.execute(() -> {
            try {
                account.sync();
            } catch (Exception error) {
                UserSource.log(action + " 后同步失败：" + AiiHttp.describe(error));
            }
        });
    }

    private void registerAccount() {
        commands.put("account", args -> account.profile());
        commands.put("logout", args -> {
            account.logout();
            return account.profile();
        });
        commands.put("change-password", args -> account.changePassword(args.optString("oldPassword"), args.optString("newPassword")));
        commands.put("register", args -> account.register(args.optString("username"), args.optString("password")));
        commands.put("sync", args -> account.sync());
        commands.put("login", args -> account.login(args.optString("username"), args.optString("password")));
        commands.put("choose-avatar", args -> {
            if (ParseUser.getCurrentUser() == null) {
                throw new IllegalStateException("请先登录");
            }
            activity.runOnUiThread(activity::pickAvatar);
            return true;
        });
    }

    private void registerDiagnostics() {
        commands.put("cover-diag", args -> {
            JSONObject out = new JSONObject();
            out.put("observations", CoverTrustStore.dump(activity, repository.profileForControl().fingerprint));
            out.put("recentFailures", SiteRepository.recentCoverFailureDump());
            out.put("frozenHosts", SiteRepository.frozenCoverHostDump());
            return out;
        });
        commands.put("report", args -> {
            Report.fromFrontend(args);
            return true;
        });
        commands.put("diag", args -> {
            String mode = args.optString("mode");
            if ("crash".equals(mode)) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    throw new IllegalStateException("diag: 手动触发的崩溃（验证上报链路，不是 bug）");
                });
                return new JSONObject().put("ok", true).put("note", "主线程即将崩溃");
            }
            // 异步触发才能让页面的全局错误钩子捕获异常。
            if ("js".equals(mode) || "rejection".equals(mode)) {
                final String script = "js".equals(mode)
                        ? "setTimeout(function(){throw new Error('diag: 手动触发的 JS 异常（验证上报链路，不是 bug）')},0)"
                        : "Promise.reject(new Error('diag: 手动造一个未处理 rejection（不是 bug）'))";
                if (!activity.postScript(script)) {
                    return new JSONObject().put("ok", false).put("note", "webView 还没起来");
                }
                return new JSONObject().put("ok", true).put("note",
                        "js".equals(mode) ? "主线程 setTimeout 里抛一个" : "一个没人 catch 的 Promise");
            }
            return Report.state();
        });
    }

    private Object spider(JSONObject args) throws Exception {
        String op = args.optString("op", "list");
        if ("list".equals(op)) {
            JSONObject out = new JSONObject();
            JSONArray arr = new JSONArray();
            for (JSONObject one : SpiderStore.list(activity)) arr.put(one);
            out.put("spiders", arr);
            out.put("abi", SpiderRuntime.ABI);
            return out;
        }
        if ("install".equals(op)) {
            return SpiderStore.install(activity, args.optString("url"));
        }
        if ("remove".equals(op)) {
            JSONObject out = new JSONObject();
            out.put("removed", SpiderStore.remove(activity, args.optString("id")));
            return out;
        }
        if ("call".equals(op)) {
            final String id = args.optString("id");
            final String cap = args.optString("cap", "home");
            final JSONObject callArgs = args.optJSONObject("args") == null
                    ? new JSONObject() : args.optJSONObject("args");
            final int timeoutMs = args.optInt("timeoutMs", 15000);
            // 多个地址的回填结果跨轮累积，同址再次被挡时停止重试。
            final JSONObject shieldPages = new JSONObject();
            for (int round = 0; ; round++) {
                try {
                    return SpiderStore.call(activity, id, cap, callArgs, timeoutMs);
                } catch (ShieldSignal e) {
                    if (round >= SHIELD_RETRY_MAX) throw e;
                    if (shieldPages.has(e.url)) {
                        throw new IOException("盾后回填无效（同一地址再次被挡）：" + e.url
                                + "；原始失败：" + AiiHttp.describe(e), e);
                    }
                    Log.w("HG.Spider", "cap=" + cap + " 撞盾（" + e.url + "），主进程过盾后重试，第 "
                            + (round + 1) + " 轮");
                    final String html;
                    try {
                        html = SiteFetchWebView.fetchPage(e.url);
                    } catch (Throwable fetchError) {
                        throw new IOException("盾后过盾失败（主进程）：" + AiiHttp.describe(fetchError)
                                + "；原始失败：" + AiiHttp.describe(e), e);
                    }
                    shieldPages.put(e.url, html);
                    callArgs.put(SpiderRuntime.ARG_SHIELD_PAGES, shieldPages);
                }
            }
        }
        throw new IllegalArgumentException("spider 运行时的 op 还不支持：" + op);
    }

    private Object control(String prefix, JSONObject args) throws Exception {
        String command = prefix + (args == null ? "" : args.optString(Text.ATTR_ID));
        return UserSource.handle(activity, repository.profileForControl(), command);
    }
}
