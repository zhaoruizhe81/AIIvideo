package com.huangguo.mobile;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import org.json.JSONObject;

import android.util.Log;

/**
 * spider 宿主的独立进程（manifest 里 {@code android:process=":spider"}）。
 *
 * <p>══════ 为什么它必须是一个独立进程（2026-10-19 根治记录）════════
 * Android WebView 的所有实例共享<b>同一个渲染进程主线程</b>。之前 spider 宿主页
 * 挂在主进程里，yhdm 这类源一次抓取+解析要占住那条线程 1.7~2.4 秒，主页面的
 * rAF 在同一时刻整段断流 —— 用户看到的就是「点卡片、动画冻住、然后直接变大」。
 * 实测证据链在 {@code docs/history/2026-10-19-卡片动画卡顿排查.md}：spider detail 调用
 * 1781ms，主页面 rAF 断流 62→1730ms，完全重合，且渲染进程 JS 零长任务。
 *
 * <p>独立进程 = 独立渲染进程。spider 再怎么占线程，主 UI 的 WebView 有自己的
 * 渲染线程，动画满帧。代价是多一个进程的内存，和一次 Binder 往返（微秒级，
 * 相比秒级的网络调用可忽略）。
 *
 * <p>══════ 职责边界 ══════
 * 接收 JSON 并调用 {@link SpiderRuntime}。
 * 会话、白名单、复用、看门狗全在 SpiderRuntime 里，这个类不持状态 ——
 * 它是 binder 线程池上被调用的，持状态就要自己回答并发问题，而 SpiderRuntime
 * 已经回答过了（CALL_LOCK + GENERATION）。
 */
public class SpiderService extends Service {

    private static final String TAG = "HG.Spider";

    /**
     * 回程应答的预检上限。Binder 事务缓冲约 1MB（进程内所有在途事务共享），
     * 预序列化超过 700KB 就当场回一句明确错误，而不是让
     * TransactionTooLargeException 从 binder 层裸抛出来 —— 那种异常主进程
     * 只能看到类名，查起来不知道是请求大了还是结果大了。
     */
    private static final int MAX_REPLY_CHARS = 700 * 1024;

    @Override
    public void onCreate() {
        super.onCreate();
        // WebView 的数据目录锁：同一 app 只允许一个进程用同一数据目录的 WebView
        // （crbug.com/558377，Android 9+ 直接抛 RuntimeException）。主进程的
        // WebView 已经占了默认目录，这里给 spider 进程挂一个独立后缀 —— 官方
        // 指定的多进程用法。必须在它第一次建 WebView 之前调用（onCreate 是
        // 进程内最早的时机）。spider 的宿主页本来就关了 localStorage/DOM storage
        // （设计 §五），两套数据目录互不可见没有影响。
        try {
            android.webkit.WebView.setDataDirectorySuffix("spider");
        } catch (Throwable e) {
            // API < 28 上没有这个方法（minSdk 26）：那种设备上退回旧行为
            // —— :spider 进程建 WebView 会失败，调用报错但不崩。
            Log.w(TAG, "setDataDirectorySuffix 不可用：" + e);
        }
        // 过盾那个隐藏 WebView 要能在子进程里建（没有 Activity 可挂）。
        // 见 SiteFetchWebView.appContext 的注释：2026-10-19 宿主搬进程之后，
        // MissAV 的过盾就是卡在「拿不到 MainActivity.host」上。
        SiteFetchWebView.init(getApplicationContext());
    }


    @Override
    public IBinder onBind(Intent intent) {
        return new Channel();
    }

    private final class Channel extends ISpiderChannel.Stub {

        @Override
        public String call(String requestJson) {
            try {
                final JSONObject req = new JSONObject(requestJson == null ? "{}" : requestJson);
                // 主进程过好的盾搬进来（见 SiteFetchWebView.cookieHint 的注释）。
                SiteFetchWebView.setCookieHint(req.optString("cookieHint", ""));
                // 源码按「路径 + 大小 + 修改时间」在本进程自读（SpiderStore
                // .readInstalledSource）：全量传 js 会撞 Binder 事务上限，指纹对不上
                // 的话说明文件在门禁扫描之后被换过，直接报错不给执行。
                final String source = SpiderStore.readInstalledSource(
                        getApplicationContext(),
                        req.optString("sourcePath", ""),
                        req.optLong("sourceBytes", -1),
                        req.optLong("sourceMtime", -1));
                final JSONObject payload = SpiderRuntime.call(
                        getApplicationContext(),
                        source,
                        req.optString("cap", ""),
                        new JSONObject(req.optString("args", "{}")),
                        req.optInt("timeoutMs", 15_000),
                        req.has("catalogDeadlineNs") ? new CatalogBudget(req.getLong("catalogDeadlineNs")) : null);
                final String reply = new JSONObject()
                        .put("ok", true)
                        .put("payload", payload)
                        .toString();
                if (reply.length() > MAX_REPLY_CHARS) {
                    Log.w(TAG, "spider 结果太大带不回去：" + (reply.length() / 1024)
                            + "KB > " + (MAX_REPLY_CHARS / 1024) + "KB");
                    return new JSONObject()
                            .put("ok", false)
                            .put("error", "spider 返回的结果太大（" + (reply.length() / 1024)
                                    + "KB），超过跨进程传输上限（" + (MAX_REPLY_CHARS / 1024)
                                    + "KB），请让源减少一次返回的数据量。")
                            .toString();
                }
                return reply;
            } catch (ShieldSignal e) {
                // 盾后站点 headless 过不去（挑战要真窗口，clearance 也没有或失效）。
                // 应答带上被挡地址，主进程 SpiderClient 抛 ShieldSignal，bridge 命令层
                // 用有窗口的 SiteFetchWebView 过盾取 HTML 后回填重试（方案 1 兜底）。
                Log.w(TAG, "远端调用失败（盾后，转主进程过盾）");
                try {
                    return new JSONObject()
                            .put("ok", false)
                            .put("error", e.getMessage())
                            .put("shieldUrl", e.url)
                            .toString();
                } catch (Throwable ignored) {
                    return "{\"ok\":false,\"error\":\"盾后站点过盾失败\"}";
                }
            } catch (Throwable e) {
                final String message = e.getMessage() != null ? e.getMessage() : e.toString();
                Log.w(TAG, "远端调用失败：" + e.getClass().getSimpleName());
                try {
                    return new JSONObject()
                            .put("ok", false)
                            .put("error", message)
                            .toString();
                } catch (Throwable ignored) {
                    // 连 JSONObject 都建不出来只可能是极端内存压力；给一个还能 parse
                    // 的应答，让主进程那边抛一句人话，而不是 Binder 层的RuntimeException。
                    return "{\"ok\":false,\"error\":\"spider 服务进程内部错误\"}";
                }
            }
        }
    }

    @Override
    public void onDestroy() {
        // 进程回收前的收尾：销毁宿主 WebView，渲染进程随进程退出一起消失。
        // 不做这一步的话，被主进程 stopService 时 WebView 的渲染线程可能多活几秒。
        SpiderRuntime.shutdown();
        super.onDestroy();
    }
}
