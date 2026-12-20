package com.huangguo.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

/**
 * 内置播放器（libVLC）。
 *
 * ── 为什么要有这个 Activity ───────────────────────────────────────────
 * 主播放界面是 WebView 里的 &lt;video&gt;，用哪个解码器由系统 WebView 决定，页面
 * 拿不到任何旋钮。于是同一部片在 A 手机上能放、B 手机上 MediaError 4
 * （SRC_NOT_SUPPORTED）—— 差别只有设备有没有那个硬解、WebView 版本里带没带
 * 那个解码器。软件解码这条路在 WebView 里根本不存在。
 *
 * libVLC 自带完整的 FFmpeg，HEVC、10bit、AV1、AC3/E-AC3 一律软解，和设备的
 * MediaCodec 能力脱钩。所以「别的手机放不了」这个问题只能在原生播放器里解决，
 * 而不是抛给用户去装 MX Player。
 *
 * ── 和页面的关系 ─────────────────────────────────────────────────────
 * 页面通过 `__player:native?payload=<json>` 把它拉起来；退出时这里把播放位置
 * 写进 SharedPreferences（hg_player/last），页面回到前台后读 `__player:last`
 * 拿回去，走原来那套 remember()/report() —— WebView 和原生两边的进度因此是
 * 同一份数据，不各存各的。
 *
 * 这也是**不**用 startActivityForResult 的原因：MainActivity 的
 * onActivityResult 在 smali 里，加一段得动 dispatch 区，而进度只要落到
 * prefs，页面一回到前台就能取，多一条无谓的链路没有必要。
 */
public class VlcPlayerActivity extends Activity {
    private final VlcEventGate events = new VlcEventGate();

    /** 页面传进来的那份 JSON。字段见 JS 侧 nativePayload()。 */
    public static final String EXTRA_PAYLOAD = "payload";

    /** 进度落盘。和 Java 侧的源配置分开放 —— 那是用户的设置，这是一次播放的现场。 */
    private static final String PREFS = "hg_player";
    private static final String KEY_LAST = "last";

    private static final long HIDE_CONTROLS_MS = 3200;
    private static final long SINGLE_START_TIMEOUT_MS = 15_000L;
    private static final long SEEK_SPAN_MS = 180000;   // 横划满屏 = 3 分钟
    private static final float TOUCH_SLOP_DP = 14f;

    private int surfaceWidth;
    private int surfaceHeight;

    private LibVLC libVLC;
    private MediaPlayer player;
    private SurfaceView surface;
    private View topScrim, bottomScrim;

    private final JSONObject payload = new JSONObject();

    private long durationMs = 0;

    // 起播耗时打点。tag 固定成 HG.Vlc，`adb logcat -s HG.Vlc` 就能读到。
    // 这几个数是决定「能不能把整条流搬进原生」的唯一硬指标，所以写进产品里
    // 留着，而不是临时加一行测完就删。
    private long tCreate;
    private long tVlcReady;
    private long tPlay;
    private boolean tLogged;
    private long startedAt = 0;      // 页面要求从哪开始（ms）
    private boolean ended = false;
    private String errorText = "";
    private long savedPosition = 0;
    private Runnable singleTimeout;
    private boolean resumed;
    private boolean singlePaused;
    private boolean singleErrorPending;

    private long playStartedAt;
    private boolean playErrorReported;
    /**
     * 这一场里至少有一集播到了 EndReached。
     *
     * 不能直接用 {@code ended}：feed 模式在 EndReached 里是「置 true → 落进度 →
     * 立刻置回 false」（紧接着要自动滑下一集），所以退出时报的是 false 就算播完了
     * 一整集也看不出来。单集模式的 ended 会一直留着，两者取或。
     */
    private boolean sawEnd;
    private boolean hwDecode = true;

    private FrameLayout root;

    /**
     * 控制层：顶栏/底栏/进度条/倍速面板/提示/错误块，以及那套手绘控件工厂。
     * 2026-10-18 从本类搬进 {@link VlcControlsView}。之前 buildUi() 一个人占
     * 270 行、还带一整套自制控件 —— 等于把 mini UI 框架焊死在播放器里。
     */
    private VlcControlsView controls;

    /** 当前倍速。控制层只负责显示，值在这儿 —— 换集要沿用。 */
    /** 上一次写进副标题的文本。逐帧比较用，避免每帧都 setText。 */
    private String lastMeta = "";

    private float feedRate = 1f;
    private static final float[] RATE_CHOICES = {2f, 1.5f, 1.25f, 1f, 0.75f, 0.5f};

    // ── mini-feed（整部剧上下滑）──────────────────────────────────────
    //
    // payload 里带 eps（全部集数）+ index（从第几集进来）时走这一套：
    // 竖向 RecyclerView + PagerSnapHelper 当翻页器，两个 MediaPlayer 固定身份
    // 轮转（A/B 各认一页），地址按需经 MainActivity 的 WebView 向页面要 ——
    // 解密、wasm、多线路那套逻辑全在页面里，原生不重复实现。
    private boolean feedMode;
    /**
     * 刷视频模式（跨视频竖滑，FEED_LIST）。
     *
     * <p>{@link #feedMode} 语义保留「用 pager（SERIES 或 FEED_LIST 都为 true）」，
     * 现有所有 {@code if (feedMode)} 的 pager 逻辑不动；本字段只用来区分
     * 「pager 里一页是一部剧的一集（SERIES）」还是「一条独立视频（FEED_LIST）」，
     * 只在「集号语义」处加分支。
     */
    private boolean feedListMode;
    private int[] eps = new int[0];
    private int curPos;

    // ── FEED_LIST（刷视频：跨视频条目数组）──────────────────────────
    //
    // 与 SERIES 的区别：一页 = 一个视频条目（{@link FeedItem}），每条只播**第 1 集**，
    // 上下滑切到下一/上一条目，不在剧内滑集。地址按需回调 __hgNativeEpisode(id,1)。
    private final java.util.List<FeedItem> feedList = new java.util.ArrayList<FeedItem>();
    /** 列表身份（前端生成）。续页回包时校验：listToken 变了就丢弃，防串台。 */
    private String listToken = "";
    /** 这份列表还能不能续页（前端 hasMore）。 */
    private boolean hasMore;
    /** 续页请求在飞：去重，避免同一次滑到底重复问前端。 */
    private boolean feedMorePending;

    /**
     * 已解出的圆形封面头像 Bitmap 缓存（id → Bitmap）。封面是 AES 加密的，要经前端
     * __hgFeedCoverData 解密回 data URL 才拿得到；切回同一条不必重复反射解密。上限按
     * LRU 收口（120 条，约与正常浏览规模同量级；超了丢最旧）。
     */
    private final java.util.LinkedHashMap<String, android.graphics.Bitmap> coverCache =
            new java.util.LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, android.graphics.Bitmap> e) {
                    return size() > 120;
                }
            };
    /** 某条封面正在后台取：去重，避免连续 activate 同条重复反射。 */
    private final java.util.Set<String> coverLoading = new java.util.HashSet<String>();

    /** FEED_LIST 一页的最小描述。包内可见（字段 package-private）以便单测直接构造。 */
    static final class FeedItem {
        final String id;
        final String title;
        final String cover;
        final String source;
        FeedItem(String id, String title, String cover, String source) {
            this.id = id; this.title = title; this.cover = cover; this.source = source;
        }
    }
    private RecyclerView pager;
    private LinearLayoutManager pagerLayout;
    private FeedAdapter feedAdapter;
    private MediaPlayer playerA, playerB;
    private int pageA = -1, pageB = -1;
    private MediaPlayer activeFeedPlayer;
    /** 退到后台的那一刻是不是正在播。回来时只在这条为真才自动续播。 */
    /**
     * 这一集的全部状态：地址缓存、解析令牌、失败标记、player↔地址、换线游标、续播现场。
     *
     * 以前是五个集合平铺在 Activity 字段里，加第六个时很容易漏一句 clear()，
     * 表现是「上一部的地址被当成这一部的」—— 对着日志猜很久。规则全在
     * {@link VlcSession}，那边有单测钉着；这里只调，不再自己维护集合。
     */
    private final VlcSession session = new VlcSession();

    /**
     * 每个 player 当前挂在哪块 TextureView 上。
     *
     * 用来做 attachVout 的幂等：每次 detachViews + attachViews 都会让 VLC 重建
     * 整条视频输出链（vout 线程、窗口、首个关键帧），几百毫秒里画面是黑的，而
     * 音频输出早就起来了 —— 用户听到声音、屏幕全黑，滑回上一集时最明显。
     * 同一块 view 已经挂着就只更新窗口尺寸，不拆不挂。
     */
    private final java.util.IdentityHashMap<MediaPlayer, android.view.TextureView> attachedTo =
            new java.util.IdentityHashMap<MediaPlayer, android.view.TextureView>();

    /**
     * 换页后等第一帧再放声音。
     *
     * 音频输出起来得比视频输出早：play() 一提交，aout 几十毫秒就能出声，而 vout
     * 要建窗口、解出第一个关键帧，几百毫秒到一秒不等。这段时间用户听到新一集的
     * 声音，屏幕上却是黑的 —— 滑回上一集时最明显。所以换页时先把音量压到 0，
     * 等 VLC 报 Vout（视频输出就绪）再抬回来；万一没有 Vout（纯音频流），
     * {@link #unmuteRunnable} 那个兜底定时器也会把声音放出来。
     */
    private boolean awaitingFirstFrame;
    private final Runnable unmuteRunnable = new Runnable() {
        @Override public void run() { unmute(); }
    };

    /**
     * 相邻页预热。
     *
     * 两页固定落在不同的 player 上（奇偶绑定），所以「另一个槽位」正好空着 ——
     * 把它拿去把用户最可能滑到的那一页先起播、静音、停在第一帧上。滑过去时
     * 只需要 play()，demuxer 和第一帧都现成，翻页基本是即时的。
     *
     * 只预一条，按滑动方向挑：上下两个邻居奇偶相同，抢的是同一个槽位，
     * 同时预两条就得塞第三个 player，多一份硬解实例 —— 不值得。
     *
     * warmPos/warmUrl 是「已就绪」的账，warmingPos 是「正在等第一帧」。
     * 只有 Vout 事件真的来了才算就绪：没就绪就滑过去，仍然走完整重开，
     * 不能让 playPage 误以为手上有一条暖着的流。
     */
    private int warmDirection = 1;   // +1 下一集，-1 上一集
    private int warmPos = -1;
    private String warmUrl = "";
    private int warmingPos = -1;
    /** 防抖：等当前这一页的硬解实例建好再去抢第二份，见 prewarmNeighbor。 */
    private int prewarmPending = -1;
    /**
     * play() 之后欠着没落的续播点。play() 一回来 demuxer 还没建，setTime 会被
     * 直接丢掉 —— 等 LengthChanged 事件到了再落，和单集模式 startedAt 一套机制。
     */
    private long pendingResume;
    private final Runnable prewarmRunnable = new Runnable() {
        @Override public void run() {
            int pos = prewarmPending;
            prewarmPending = -1;
            if (pos >= 0) prewarmNeighborNow(pos);
        }
    };


    /** 没有备选线路时的空表，省得每处都判 null。 */
    private static final String[] NO_ALTS = new String[0];

    /** 已销毁后迟到的后台回包一律丢弃，别再碰视图/会话。 */
    private volatile boolean destroyed;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable hideControls = new Runnable() {
        @Override public void run() {
            MediaPlayer current = feedMode ? activeFeedPlayer : player;
            if (current != null && current.isPlaying()) setControlsVisible(false);
        }
    };

    // ── 起播入口 ─────────────────────────────────────────────────────

    /** 页面桥调这里。context 通常是 MainActivity。 */
    public static void start(Context context, JSONObject config) {
        Intent intent = new Intent(context, VlcPlayerActivity.class);
        intent.putExtra(EXTRA_PAYLOAD, config.toString());
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /** 只探测一次：loadLibraries 会把 45MB 的 libvlc.so 映射进来，别反复试。 */
    private static Boolean nativeReady;

    /**
     * 这台设备上到底能不能用内置播放器。
     *
     * 判据是「试着加载一次」：LibVLC.loadLibraries() 在 so 缺失/ABI 不匹配时抛
     * UnsatisfiedLinkError，拿到就算能用。
     *
     * **不要改成查 nativeLibraryDir 里有没有 libvlc.so。** 那个目录的内容取决于
     * manifest 的 android:extractNativeLibs，两种取值都出现过：
     *
     *   "false"（1.0.23 及以前）so 留在 APK 里，链接器直接 mmap，目录永远是空的
     *   "true" （1.0.24 起）   安装时解压，目录里才有实体文件
     *
     * 也就是说「目录非空」只在当前配置下成立，换个配置就静默判错（表现为播放器
     * 起不来、页面退回网页播放器）。试加载在两种配置下都对。
     *
     * 为什么从 false 换成 true：下载体积 56.0 → 26.2 MB（libvlc.so 能 deflate 了），
     * 代价是多占 23MB 磁盘。真机实测冷启动无可测差异，播放路径完全等价。
     *
     * 结果缓存住，理由见上面那句 45MB。
     */
    public static boolean available(Context context) {
        if (nativeReady != null) return nativeReady.booleanValue();
        boolean ok = false;
        try {
            ok = supportsAbi();
            if (ok) {
                LibVLC.loadLibraries();
            }
        } catch (Throwable e) {
            ok = false;
        }
        nativeReady = Boolean.valueOf(ok);
        return ok;
    }

    private static boolean supportsAbi() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis == null) return false;
            for (int i = 0; i < abis.length; i++) {
                if ("arm64-v8a".equals(abis[i])) return true;
            }
            return false;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String abi() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            return abis != null && abis.length > 0 ? abis[0] : "";
        } catch (Throwable e) {
            return "";
        }
    }

    /** 页面回到前台时读走一次，读完就清 —— 同一条记录不能被算了两次。 */
    public static JSONObject takeLastSession(Context context) {
        try {
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_LAST, "");
            if (raw == null || raw.length() == 0) return null;
            prefs.edit().remove(KEY_LAST).apply();
            return new JSONObject(raw);
        } catch (Throwable e) {
            return null;
        }
    }

    // ── 生命周期 ─────────────────────────────────────────────────────

    @Override protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        tCreate = System.currentTimeMillis();
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);

        try {
            String raw = getIntent().getStringExtra(EXTRA_PAYLOAD);
            if (raw != null) {
                JSONObject parsed = new JSONObject(raw);
                java.util.Iterator<String> keys = parsed.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    payload.put(key, parsed.opt(key));
                }
            }
        } catch (Throwable ignored) {}

        // 把当前源交给中继：取流请求要套它的 headers 模板（Referer/UA），
        // 否则防盗链的 CDN 对分片一律 403。见 VlcRelay.applySourceHeaders。
        try { VlcRelay.setSourceProfile(SiteProfile.current(this)); } catch (Throwable ignored) {}

        startedAt = payload.optLong("start", 0L);
        savedPosition = startedAt;

        // mini-feed：eps 至少要两集才值得起翻页器，单集走老路。
        readPayloadShape();

        controls = new VlcControlsView(this, new ControlsHost());
        buildUi();
        if (!feedMode) installSurfaceCallback();
        VlcControlsView.applyImmersive(this);
        startPlayback();
    }

    /** 按 payload 算播放形态：feedList 非空→FEED_LIST；eps 至少两集→SERIES；否则单集。 */
    private void readPayloadShape() {
        feedList.clear();
        feedListMode = false;
        feedMode = false;
        feedMorePending = false;
        listToken = "";
        hasMore = false;
        int shape = classifyShape(payload);
        if (shape == SHAPE_FEED_LIST) {
            org.json.JSONArray listRaw = payload.optJSONArray("feedList");
            for (int i = 0; i < listRaw.length(); i++) {
                org.json.JSONObject one = listRaw.optJSONObject(i);
                if (one == null) continue;
                String id = one.optString("id", "").trim();
                if (id.length() == 0) continue;   // 没有 id 的条目播不了，直接不当一页
                feedList.add(new FeedItem(id,
                        one.optString("title", ""), one.optString("cover", ""), one.optString("source", "")));
            }
            listToken = payload.optString("listToken", "");
            hasMore = payload.optBoolean("hasMore", false);
            feedMorePending = false;
            // 数组被过滤（空 id）后可能为空：退回单集，别起一个没有内容的翻页器。
            if (feedList.isEmpty()) {
                feedMode = false;
                return;
            }
            feedListMode = true;
            feedMode = true;
            curPos = clampIndex(payload.optInt("index", 0), feedList.size());
            return;
        }
        if (shape == SHAPE_SERIES) {
            org.json.JSONArray epsRaw = payload.optJSONArray("eps");
            feedMode = true;
            eps = new int[epsRaw.length()];
            for (int i = 0; i < epsRaw.length(); i++) eps[i] = epsRaw.optInt(i, i + 1);
            curPos = clampIndex(payload.optInt("index", 0), eps.length);
        } else {
            eps = new int[0];
            curPos = 0;
        }
        seedEpisode(session, curPos, payload);
    }

    /** 单集和多集起播共用一次线路装载。换线时只推进游标，避免再次读入坏地址。 */
    static void seedEpisode(VlcSession session, int pos, JSONObject payload) {
        String seed = payload.optString("url", "");
        if (isHttpUrl(seed)) session.accept(pos, seed, payloadAlts(payload),
                payload.optLong("at", System.currentTimeMillis()));
    }

    // ── 形态判定与页访问器（纯函数，供单测钉住）──────────────────────
    static final int SHAPE_SINGLE = 0;
    static final int SHAPE_SERIES = 1;
    static final int SHAPE_FEED_LIST = 2;

    /**
     * 三形态判定（互斥）：feedList 非空 → FEED_LIST；否则 eps.length&gt;1 → SERIES；否则 SINGLE。
     *
     * <p>纯函数：只看 payload 里 feedList / eps 的形状，不碰任何状态，单测直接钉。
     */
    static int classifyShape(org.json.JSONObject payload) {
        if (payload == null) return SHAPE_SINGLE;
        org.json.JSONArray list = payload.optJSONArray("feedList");
        if (list != null) {
            // 至少要有一个带 id 的条目才算 FEED_LIST —— 全是脏数据的数组当没有。
            for (int i = 0; i < list.length(); i++) {
                org.json.JSONObject one = list.optJSONObject(i);
                if (one != null && one.optString("id", "").trim().length() > 0) return SHAPE_FEED_LIST;
            }
        }
        org.json.JSONArray epsRaw = payload.optJSONArray("eps");
        if (epsRaw != null && epsRaw.length() > 1) return SHAPE_SERIES;
        return SHAPE_SINGLE;
    }

    /** index 越界钳制到 [0, count-1]；count&lt;=0 返回 0。纯函数。 */
    static int clampIndex(int index, int count) {
        if (count <= 0) return 0;
        if (index < 0) return 0;
        if (index >= count) return count - 1;
        return index;
    }

    // ── 页访问器：把「一页是什么」从 eps[]/payload 里收敛出来 ─────────
    //
    // SERIES：一页 = 一部剧的一集（videoId 恒为 payload.id，episode 取 eps[pos]）。
    // FEED_LIST：一页 = 一条独立视频（videoId 取 feedList[pos].id，episode 恒为 1）。
    // 其余读取点（activate/preload/prewarm/altsOf/updateEpisodeUi/persistFeedProgress）
    // 一律走这里，别再各自写 eps[curPos] / payload.id。

    /** 总页数。 */
    private int pageCount() {
        return feedListMode ? feedList.size() : eps.length;
    }

    /** 这一页对应的视频 id。 */
    private String pageVideoId(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).id : "";
        }
        return payload.optString("id", "");
    }

    /** 这一页播放的集号。FEED_LIST 恒为第 1 集。 */
    private int pageEpisode(int pos) {
        if (feedListMode) return 1;
        return (pos >= 0 && pos < eps.length) ? eps[pos] : 1;
    }

    /** 这一页标题。 */
    private String pageTitle(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).title : "";
        }
        return payload.optString("title", "");
    }

    /** 这一页封面。 */
    private String pageCover(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).cover : "";
        }
        return payload.optString("cover", "");
    }

    /** 这一页的源身份（观影历史按源隔离）。 */
    private String pageSource(int pos) {
        if (feedListMode) {
            return (pos >= 0 && pos < feedList.size()) ? feedList.get(pos).source : "";
        }
        return payload.optString("source", "");
    }

    /** 日志用的一页标签：FEED_LIST「视频 id=…」，SERIES「第N集」。 */
    private String pageLabel(int pos) {
        if (feedListMode) return "视频 id=" + pageVideoId(pos);
        return "第 " + pageEpisode(pos) + " 集";
    }

    /** 单集模式的 surface 回调：把 SurfaceView 的像素尺寸记下来交给 applyWindowSize。 */
    private void installSurfaceCallback() {
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {}
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                surfaceWidth = width;
                surfaceHeight = height;
                applyWindowSize();
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceWidth = 0;
                surfaceHeight = 0;
            }
        });
    }

    private void startPlayback() {
        playStartedAt = System.currentTimeMillis();
        playErrorReported = false;
        if (feedMode) {
            if (!available(this)) {
                showError("unavailable", "这个安装包没有带内置播放器（只带了 arm64-v8a）。可以在设置里换回网页播放器。");
                return;
            }
            try {
                initFeedVlc();
            } catch (Throwable e) {
                showError("init-throw", e.getClass().getSimpleName(), "内置播放器起不来："
                        + AiiHttp.describe(e));
                return;
            }
            // 首次布局尚未创建 TextureView，由目标页的 surface 回调发起播放。
            PageView initial = feedAdapter.pageAt(curPos);
            if (initial != null && initial.texture.isAvailable()) activate(curPos);
            return;
        }
        final String url = payload.optString("url", "");
        if (url.length() == 0) {
            showError("no-url", "payload 里没有播放地址 —— 解析链上游就没拿到。");
            return;
        }
        if (!available(this)) {
            showError("unavailable", "这个安装包没有带内置播放器（只带了 arm64-v8a）。可以在设置里换回网页播放器。");
            return;
        }
        try {
            startVlc(url);
        } catch (Throwable e) {
            // libVLC 在加载 so 或建实例时抛的都是 native 的错，能读到的只有消息。
            showError("init-throw", e.getClass().getSimpleName(), "内置播放器起不来："
                    + AiiHttp.describe(e));
        }
    }

    private final java.util.Map<MediaPlayer, RelayTrace> relayTraces = new java.util.WeakHashMap<>();
    private RelayTrace singleTrace;

    private String relayUrl(MediaPlayer target, String url) {
        RelayTrace trace = RelayTrace.open();
        if (feedMode) relayTraces.put(target, trace);
        else singleTrace = trace;
        return VlcRelay.playbackUrl(url, trace);
    }

    private RelayTrace currentTrace() {
        return feedMode ? relayTraces.get(playerFor(curPos)) : singleTrace;
    }

    private void startVlc(String url) {
        ArrayList<String> options = new ArrayList<String>();
        options.add("--no-video-title-show");
        options.add("--audio-time-stretch");
        options.add("--network-caching=" + payload.optInt("cache", 1500));

        String decode = payload.optString("decode", "auto");
        hwDecode = !"sw".equals(decode);
        if (!hwDecode) options.add("--avcodec-hw=none");

        try {
            libVLC = new LibVLC(this, options);
        } catch (Throwable e) {
            // 参数被 libvlc_new 拒掉时会走到这里（它只回 0，异常消息里没有原因）。
            // 退到默认参数再试一次：宁可少几个偏好项，也别让用户对着黑屏。
            android.util.Log.w("HG.Vlc", "带参数创建失败：" + e + "，改用默认参数重试");
            libVLC = new LibVLC(this);
        }
        tVlcReady = System.currentTimeMillis();
        player = new MediaPlayer(libVLC);

        IVLCVout vout = player.getVLCVout();
        vout.setVideoView(surface);
        vout.attachViews();
        // 这一步不能省。不设窗口尺寸时 android_window 会把画面按**视频原始分辨率**
        // （比如 320×192）铺在左下角 —— 表现是「有声音、画面缩在角落一小块」。
        applyWindowSize();

        playSingleLine(url, (float) payload.optDouble("rate", 1.0));
    }

    private void playSingleLine(String url, float rate) {
        Media media = new Media(libVLC, Uri.parse(relayUrl(player, url)));
        // 有些站的 CDN 会校验 Referer/UA，缺了就只回一小段或直接 403。页面那边
        // 拿不到这两个头（同样是 WebView 的限制），在这里补上。
        String referer = payload.optString("referer", "");
        String agent = payload.optString("ua", "");
        if (referer.length() > 0) media.addOption(":http-referrer=" + referer);
        if (agent.length() > 0) media.addOption(":http-user-agent=" + agent);
        media.setHWDecoderEnabled(hwDecode, false);
        VlcEventGate.Binding binding = setMedia(player, media, curPos);

        if (rate > 0.1f && Math.abs(rate - 1.0f) > 0.01f) player.setRate(rate);

        tPlay = System.currentTimeMillis();
        player.play();
        android.util.Log.i("HG.Vlc", "play() 提交：libVLC " + (tVlcReady - tCreate)
                + "ms，建播放器到提交 " + (tPlay - tVlcReady) + "ms");
        singleTimeout = () -> {
            if (!resumed || singlePaused || destroyed || isFinishing() || feedMode || ended
                    || !events.matches(binding, player, curPos, session.generation())) return;
            android.util.Log.w("HG.Vlc", "单集起播超时，等待视频输出 " + SINGLE_START_TIMEOUT_MS + "ms");
            failSingleLine(true);
        };
        resumeSingleChecks();
        controls.setSpinnerVisible(true);
        controls.setMeta((hwDecode ? "硬解优先" : "软解") + " · " + abi());
        ui.removeCallbacks(hideControls);
        ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
    }

    private void cancelSingleTimeout() {
        if (singleTimeout != null) ui.removeCallbacks(singleTimeout);
        singleTimeout = null;
    }

    private void resumeSingleChecks() {
        if (!resumed || singlePaused || feedMode || destroyed || isFinishing() || player == null) return;
        if (singleErrorPending) {
            failSingleLine(false);
        } else if (singleTimeout != null) {
            ui.removeCallbacks(singleTimeout);
            ui.postDelayed(singleTimeout, SINGLE_START_TIMEOUT_MS);
        }
    }

    /** 新流的早期时钟可能从零开始，LengthChanged 补回续播点之前保留原位置。 */
    static long singlePosition(long pending, long saved, long live) {
        if (pending > 2000) return pending;
        return live > 0 ? live : saved;
    }

    private void failSingleLine(boolean timeout) {
        if (destroyed || isFinishing() || ended || player == null) return;
        cancelSingleTimeout();
        events.forget(player);
        // 后台或手动暂停时只记下失败，恢复前不消耗备选、不启动新的取流。
        singleErrorPending = !resumed || singlePaused;
        if (singleErrorPending) return;
        savedPosition = singlePosition(startedAt, savedPosition, player.getTime());
        if (durationMs <= 0) durationMs = player.getLength();
        String next = session.failOver(curPos);
        if (next == null) {
            closePlayer();
            if (timeout) showError("vlc-error", "StartTimeout", "等待播放超时，请检查网络或更换来源。");
            else showError("vlc-error", "EncounteredError", playbackFailureText());
            return;
        }
        try {
            float rate = player.getRate();
            player.stop();
            startedAt = savedPosition;
            tLogged = false;
            lastMeta = "";
            android.util.Log.i("HG.Vlc", "换线：单集 → 备选 " + session.altCursor(curPos) + "，续播 " + startedAt + "ms");
            showHint(timeout ? "起播超时，正在换线" : "正在切换备用线路");
            hideHintSoon();
            playSingleLine(next, rate);
        } catch (Throwable e) {
            closePlayer();
            showError("init-throw", e.getClass().getSimpleName(), "切换线路失败：" + AiiHttp.describe(e));
        }
    }

    /**
     * 把 SurfaceView 的像素尺寸交给 vout。
     *
     * IVLCVout.setWindowSize 是「渲染区域占多大」的唯一来源，VLC 不会自己去问
     * View 有多大：不设的话它按视频原始分辨率铺在左下角。
     */
    private void applyWindowSize() {
        // mini-feed：认中心页的 TextureView。旋转时 Activity 不重建
        //（configChanges 里声明了），TextureView 尺寸变化会走
        // onSurfaceTextureSizeChanged → attachVout，这里兜底转屏瞬间。
        if (feedMode) {
            PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(curPos);
            if (pv != null && pv.getWidth() > 0 && pv.getHeight() > 0) {
                setWindowSizeFor(playerFor(curPos), pv.getWidth(), pv.getHeight());
            }
            return;
        }
        try {
            if (player == null) return;
            int width = surfaceWidth > 0 ? surfaceWidth : surface.getWidth();
            int height = surfaceHeight > 0 ? surfaceHeight : surface.getHeight();
            if (width <= 0 || height <= 0) return;
            IVLCVout vout = player.getVLCVout();
            if (vout != null) vout.setWindowSize(width, height);
        } catch (Throwable ignored) {}
    }

    /** 窗口尺寸改完必须 updateVideoSurfaces，否则 vout 还按旧尺寸铺画面。 */
    private void setWindowSizeFor(MediaPlayer mp, int width, int height) {
        if (mp == null || width <= 0 || height <= 0) return;
        try {
            IVLCVout vout = mp.getVLCVout();
            if (vout == null) return;
            vout.setWindowSize(width, height);
            mp.updateVideoSurfaces();
        } catch (Throwable ignored) {}
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        resumeSingleChecks();
    }

    private void pauseSingle() {
        singlePaused = true;
        if (singleTimeout != null) ui.removeCallbacks(singleTimeout);
        player.pause();
    }

    /**
     * 退到后台就闭嘴。
     *
     * 上一版只 pause 了单集模式的 player，feed 模式的两个 player 没人管 ——
     * 按 home 键、切到别的 app，画面走了声音还在放。onStop 再兜一次，
     * 因为有些 ROM 的 onPause 与 onStop 中间隔了几百毫秒，够放好几秒声音。
     */
    @Override protected void onPause() {
        resumed = false;
        if (feedMode) {
            pauseFeedForBackground();
            persistFeedProgress();
        } else {
            if (singleTimeout != null) ui.removeCallbacks(singleTimeout);
            persist(false);
            if (player != null && player.isPlaying()) pauseSingle();
        }
        super.onPause();
    }

    @Override protected void onStop() {
        if (feedMode) pauseFeedForBackground();
        else if (player != null && player.isPlaying()) pauseSingle();
        super.onStop();
    }

    @Override protected void onStart() {
        super.onStart();
        // 只恢复「是被后台打断的播放」。用户自己按暂停退出去，回来还该是暂停。
        if (feedMode && session.wasPlaying()) {
            session.setWasPlaying(false);
            resumeFeedAfterBackground();
        }
    }

    /**
     * 从后台回来接着放。
     *
     * 和起播同一个顺序问题：后台期间 TextureView 的 buffer 基本都被系统回收了，
     * 回来时 surface 要重建。先 play() 的话音频立刻响，画面要等 surface 恢复、
     * vout 重挂、第一个关键帧解出来 —— 又是有声黑屏。
     *
     * 所以先挂 surface 再出声，并且静音起播，等画面真的有了再抬音量。
     *
     * 兜底只给 600ms，不像起播那样给 3 秒：从后台回来时数据本来就在缓冲区里，
     * 只要 vout 挂上，一两百毫秒就有帧了。VLC 也可能认得出是同一条流、不重发
     * Vout 事件，那时候靠这个短定时器兜住，不能让用户干等。
     */
    private void resumeFeedAfterBackground() {
        final MediaPlayer mp = activeFeedPlayer;
        if (mp == null || mp != playerFor(curPos)) return;
        // surface 还在的话这一下就够；不在了就等 onSurfaceTextureAvailable 那边补挂。
        attachVout(curPos, true);
        awaitingFirstFrame = true;
        ui.removeCallbacks(unmuteRunnable);
        ui.postDelayed(unmuteRunnable, 600);
        try { mp.setVolume(0); } catch (Throwable ignored) {}
        try { if (!mp.isPlaying()) mp.play(); } catch (Throwable ignored) {}
        // 刚回到前台时 View 可能还没量好（窗口尺寸是 0），等布局落定再挂一次。
        ui.postDelayed(new Runnable() {
            @Override public void run() { attachVout(curPos, true); }
        }, 150);
    }

    /** 两个 player 全静下来；记录「退后台前是不是在播」。 */
    private void pauseFeedForBackground() {
        ui.removeCallbacks(prewarmRunnable);
        prewarmPending = -1;
        MediaPlayer[] all = { playerA, playerB };
        for (int i = 0; i < all.length; i++) {
            MediaPlayer mp = all[i];
            if (mp == null) continue;
            try {
                if (mp.isPlaying()) {
                    if (mp == activeFeedPlayer) session.setWasPlaying(true);
                    mp.pause();
                }
            } catch (Throwable ignored) {}
        }
    }

    @Override protected void onDestroy() {
        destroyed = true;
        railRequests.clear();
        if (feedMode) {
            // 顺序要紧：先落盘再释放。反过来 getTime() 全是 0。
            persistFeedProgress();
            releaseFeedPlayers();
        } else {
            persist(ended);
        }
        ui.removeCallbacksAndMessages(null);
        closePlayer();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        ui.post(new Runnable() {
            @Override public void run() { applyWindowSize(); }
        });
        // 布局动画第二拍再兜一次，防止单靠 TextureView 回调时序不齐。
        ui.postDelayed(new Runnable() {
            @Override public void run() { applyWindowSize(); }
        }, 320);
    }

    /**
     * 同一个 Activity 被再次拉起（比如用户在播放页又点了一次「内置」）。
     * 默认行为是把 intent 丢掉，画面还停在上一条流上 —— 这里重新解析参数、重开一次，
     * 免得用户以为按钮没反应。
     */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 先落旧现场再换：feed 和单集各有一份（persist 在 feed 模式直接 return，
        // 对照 onBackPressed 的写法）。
        if (feedMode) persistFeedProgress();
        else persist(ended);
        try {
            String raw = intent.getStringExtra(EXTRA_PAYLOAD);
            if (raw == null) return;
            JSONObject parsed = new JSONObject(raw);
            railRequests.clear();
            // payload 是 final 字段，「整体替换」= 先清空旧键再装入新 payload。
            // 以前是 merge：上一部戏的 alts/start/referer 会残留进新会话，
            // 表现是新集拿着旧集的备选线路表、从旧集的位置起播。
            java.util.List<String> stale = new ArrayList<String>();
            java.util.Iterator<String> oldKeys = payload.keys();
            while (oldKeys.hasNext()) stale.add(oldKeys.next());
            for (int i = 0; i < stale.size(); i++) payload.remove(stale.get(i));
            java.util.Iterator<String> keys = parsed.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                payload.put(key, parsed.opt(key));
            }
        } catch (Throwable ignored) { return; }

        ended = false;
        sawEnd = false;
        tCreate = System.currentTimeMillis();
        tLogged = false;
        android.util.Log.i("HG.Vlc", "换集：重开 media");
        startedAt = payload.optLong("start", 0L);
        savedPosition = startedAt;
        lastPersistAt = 0;
        durationMs = 0;
        errorText = "";
        lastMeta = "";
        if (feedMode) {
            // feed 用的是一对 player，closePlayer 只管单集那个 —— 不在这里收掉
            // 旧的一对，再 initFeedVlc 就是两个实例叠着放，声音会双重。
            releaseFeedPlayers();
            // 预热账本都是上一部的，不复位的话换集后 playPage 会把
            // 旧页当成暖的直接 play。
            warmPos = -1;
            warmUrl = "";
            warmingPos = -1;
            pendingResume = 0;
        }
        // 换集：地址/备选缓存 + 换线游标 + 续播现场一起清，代际递增让上一场
        // 仍挂在后台的解析回包作废（否则会把旧集的 URL/备选写进新会话）。
        session.reset();
        closePlayer();
        // feedMode/eps/curPos 是按 payload 算出来的。上面那套清理用的是换集前的形态
        // （该收的旧 player 都收掉了），现在按新 payload 重算 —— 不重算的话换集后
        // 还停在上一部戏的集数表和起播集上。
        readPayloadShape();
        // 视图树是按旧形态搭的（feed = 翻页器、单集 = SurfaceView），换集可能换形态。
        // 照 onCreate 的顺序重建一遍，startPlayback 在新形态上走。
        controls = new VlcControlsView(this, new ControlsHost());
        buildUi();
        if (!feedMode) installSurfaceCallback();
        VlcControlsView.applyImmersive(this);
        startPlayback();
    }

    private void closePlayer() {
        cancelSingleTimeout();
        singleErrorPending = false;
        singlePaused = false;
        releaseOne(player);
        player = null;
        try { if (libVLC != null) { libVLC.release(); libVLC = null; } } catch (Throwable ignored) {}
    }

    @Override public void onBackPressed() {
        // 锁着的时候返回键不退出 —— 误触锁的一大半用途就是防这个。
        if (locked) {
            controls.flashLockPrompt();
            return;
        }
        if (feedMode) persistFeedProgress();
        else persist(ended);
        super.onBackPressed();
    }

    /** 上一次落盘的时间。onPause 和 onDestroy 都会写，别让后者把前者的记录再写一遍。 */
    private long lastPersistAt;

    /** 把这一次播放的现场落到 prefs。finished=true 表示播完了。 */
    private void persist(boolean finished) {
        // feed 模式有自己那份（persistFeedProgress）：集数、当前集地址都不一样。
        // 这里再写一条会把刚写好的覆盖成「payload 里 index 那一集 + 位置 0」，
        // 页面收回去就成了「回滑到第一集、从头开始」。
        if (feedMode) return;
        // 退出时 onPause → onDestroy 会连着来两次。两次都写的话，页面收回第一条之后
        // prefs 里还会剩一条一模一样的 —— 下次回到前台它又被收一遍，把更新的进度盖回旧的。
        long now = System.currentTimeMillis();
        if (!finished && now - lastPersistAt < 1500) return;
        lastPersistAt = now;
        try {
            long position = singlePosition(startedAt, savedPosition, player == null ? 0 : player.getTime());
            if (durationMs <= 0 && player != null) durationMs = player.getLength();

            JSONObject record = new JSONObject();
            String cached = session.urlOf(curPos);
            record.put("url", cached != null ? cached : payload.optString("url", ""));
            record.put("id", payload.optString("id", ""));
            record.put("episode", payload.optInt("episode", 1));
            record.put("title", payload.optString("title", ""));
            record.put("cover", payload.optString("cover", ""));
            record.put("source", payload.optString("source", ""));
            record.put("position", Math.max(0, position));
            record.put("duration", Math.max(0, durationMs));
            record.put("finished", finished || ended);
            // 来源形态：本方法只在 !feedMode 时被调用（feed 模式 :792 早退），
            // 所以恒为 single。两份进度共用同一个 prefs key "last"，前端靠它区分
            // 「这一场是单集还是整部剧的某集」，别把单集当成 feed 去续播/翻页。
            record.put("mode", progressMode(feedMode));
            record.put("error", errorText);
            record.put("at", System.currentTimeMillis());
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LAST, record.toString()).apply();
        } catch (Throwable e) {
            // 静默落盘失败 = 用户进度悄悄丢，至少留一行日志能对着查。
            android.util.Log.d("AIIvideo", "[player] 进度落盘失败：" + e);
        }
    }

    // ── 界面 ─────────────────────────────────────────────────────────

    /** 手势阈值要用 dp；实现归 VlcControlsView。 */
    private int dp(float value) { return controls.dp(value); }
    /** 控制层回调用到这里。只转「用户做了什么」，不搬状态。 */
    private final class ControlsHost implements VlcControlsView.Host {
        @Override public void onBack() { finish(); }
        @Override public void onPlayPause() { togglePlay(); }
        @Override public void onSeekBy(long deltaMs) { seekBy(deltaMs); }
        @Override public void onSeekTo(long permille) {
            MediaPlayer target = feedMode ? activeFeedPlayer : player;
            if (target != null && durationMs > 0) target.setTime(durationMs * permille / 1000);
        }
        @Override public void onSpeedToggle() { toggleSpeedPanel(); }
        @Override public void onScrubStart() { ui.removeCallbacks(hideControls); }
        @Override public void onScrubEnd() { ui.postDelayed(hideControls, HIDE_CONTROLS_MS); }
        @Override public int durationMs() { return (int) durationMs; }
        @Override public void onLockToggle() { setLocked(!locked); }
        @Override public void onOpenDetail() { openFeedDetail(); }
        @Override public void onToggleBookmark() { requestMark(RailMark.BOOKMARK, true); }
        @Override public void onToggleLike() { requestMark(RailMark.LIKE, true); }
    }

    /**
     * 防误触锁。
     *
     * 锁上之后：单击不再出控制栏（只提示怎么解）、横划不再拖进度、竖划不再切集、
     * 系统返回键也不退出。屏幕上只留左边缘那个锁，点它才解开。
     *
     * 为什么不只藏控件：藏了控件，手势还在 —— 兜里蹭一下照样跳进度、切到下一集，
     * 这才是用户真正被咬到的地方。
     */
    private boolean locked;

    private void setLocked(boolean value) {
        if (locked == value) return;
        locked = value;
        controls.setLocked(value);
        ui.removeCallbacks(hideControls);
        if (value) {
            // 锁上：立刻浮现小锁+提示，约 2 秒后自动淡出（屏幕平时干净）。
            controls.flashLockPrompt();
        } else {
            controls.showHint("已解锁");
            setControlsVisible(true);
            // 解锁后把右侧竖排入口放回来（刷视频才显示）。
            controls.showRightRail(feedListMode);
        }
        controls.hideHintAfter(1800);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (feedMode) {
            pagerLayout = new LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false) {
                @Override protected void calculateExtraLayoutSpace(RecyclerView.State state, int[] extra) {
                    // 各保留一页，避免刚滑走的解码器失去输出面，回滑时只剩声音。
                    extra[0] = extra[1] = getHeight();
                }
            };
            pager = new RecyclerView(this);
            pager.setLayoutManager(pagerLayout);
            pager.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            new PagerSnapHelper().attachToRecyclerView(pager);
            feedAdapter = new FeedAdapter();
            pager.setAdapter(feedAdapter);
            if (curPos > 0) pagerLayout.scrollToPositionWithOffset(curPos, 0);
            pager.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
                    // dy>0 = 手指往上推 = 看下一集；dy<0 = 回上一集。
                    // 有的 ROM 翻页只报一次小位移，所以谁非零就记谁。
                    if (dy > 0) warmDirection = 1;
                    else if (dy < 0) warmDirection = -1;
                }

                @Override public void onScrollStateChanged(RecyclerView rv, int newState) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        int pos = centeredPosition();
                        if (pos >= 0 && pos != curPos) activate(pos);
                        // 停在原地但换过方向（推了一半又回弹），也要把预热的目标换掉。
                        else if (pos >= 0) prewarmNeighbor(pos);
                    }
                }
            });
            pager.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
                private float downX, downY;
                private long downAt;
                private boolean seekMode;

                @Override public boolean onInterceptTouchEvent(RecyclerView rv, MotionEvent e) {
                    if (locked) {
                        // 全吃掉：翻页、横划拖进度、单击出控件都不该发生。
                        // 只留一句提示告诉用户怎么解开。
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            float dx = e.getX() - downX, dy = e.getY() - downY;
                            if (Math.abs(dx) < dp(TOUCH_SLOP_DP) && Math.abs(dy) < dp(TOUCH_SLOP_DP)) {
                                controls.flashLockPrompt();
                            }
                        }
                        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                            downX = e.getX(); downY = e.getY(); downAt = System.currentTimeMillis();
                            seekMode = false;
                        }
                        return true;
                    }
                    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        downX = e.getX(); downY = e.getY(); downAt = System.currentTimeMillis();
                        seekMode = false;
                        return false;
                    }
                    // 单击（没挪、够快）= 出/收控件。RecyclerView 自己会吞 DOWN，
                    // OnClickListener 收不到，所以 tap 的识别只能放在这里。
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && !seekMode
                            && System.currentTimeMillis() - downAt < 300) {
                        float dx = e.getX() - downX, dy = e.getY() - downY;
                        if (Math.abs(dx) < dp(TOUCH_SLOP_DP) && Math.abs(dy) < dp(TOUCH_SLOP_DP)) {
                            toggleControls();
                        }
                    }
                    if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                        float dx = e.getX() - downX, dy = e.getY() - downY;
                        // 横向够长就归 seek；竖向还给翻页器
                        if (!seekMode && Math.abs(dx) > dp(TOUCH_SLOP_DP) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                            seekMode = true;
                        }
                        if (seekMode) return true;
                    }
                    return false;
                }

                @Override public void onTouchEvent(RecyclerView rv, MotionEvent e) {
                    if (locked) {
                        // 锁定时 DOWN 已经被 intercept 吃掉，后续的 MOVE/UP 走到这里。
                        // 提示只能在这儿给 —— 拦到 intercept 之后不会再回调它。
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            float dx = e.getX() - downX, dy = e.getY() - downY;
                            if (Math.abs(dx) < dp(TOUCH_SLOP_DP) && Math.abs(dy) < dp(TOUCH_SLOP_DP)) {
                                controls.flashLockPrompt();
                            }
                        }
                        return;
                    }
                    if (e.getActionMasked() == MotionEvent.ACTION_MOVE && seekMode) {
                        float dx = e.getX() - downX;
                        long target = feedTimeOf(curPos) + (long) (dx / Math.max(1, rv.getWidth()) * SEEK_SPAN_MS);
                        long dur = feedDurationOf(curPos);
                        if (dur > 0) target = Math.max(0, Math.min(dur, target));
                        showHint((target >= feedTimeOf(curPos) ? "快进 " : "回退 ")
                                + Math.abs((target - feedTimeOf(curPos)) / 1000) + " 秒 · "
                                + fmt(target) + (dur > 0 ? " / " + fmt(dur) : ""));
                        gestureTarget = target;
                        return;
                    }
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && seekMode) {
                        MediaPlayer mp = activeFeedPlayer;
                        if (mp != null && gestureTarget >= 0) mp.setTime(gestureTarget);
                        hideHintSoon();
                    }
                }

                @Override public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) {}
            });
            root.addView(pager);
        } else {
            surface = new SurfaceView(this);
            surface.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(surface);
        }

        // 控制层：顶栏/底栏/进度条/倍速面板/提示/错误块 —— 全在 VlcControlsView。
        controls.attach(root, payload.optString("title", ""), !feedMode,
                new View.OnTouchListener() {
                    @Override public boolean onTouch(View v, MotionEvent event) {
                        return onRootTouch(event);
                    }
                });
        setContentView(root);
        controls.setVisible(true);
        // 右侧竖排入口只在刷视频（FEED_LIST）形态出现；单集/SERIES 不显示。
        controls.showRightRail(feedListMode);
    }
    private void setControlsVisible(boolean visible) {
        controls.setVisible(visible);
        MediaPlayer current = feedMode ? activeFeedPlayer : player;
        if (visible) {
            ui.removeCallbacks(hideControls);
            if (current != null && current.isPlaying()) ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
        } else {
            ui.removeCallbacks(hideControls);
        }
    }
    private void toggleControls() {
        setControlsVisible(!controls.isBarVisible());
    }

    // ── 手势 ─────────────────────────────────────────────────────────

    private float downX, downY;
    private long downAt, gestureStartMs;
    private int gesture = 0;              // 0 未定 / 1 拖进度 / 2 亮度 / 3 音量
    private float downBrightness;
    private int downVolume, maxVolume;

    private boolean onRootTouch(MotionEvent event) {
        // root（父 FrameLayout）的 OnTouchListener 在 dispatch 阶段先于子 View 收到事件；
        // 对 DOWN 返回 true 会消费掉整条事件，子按钮（右侧头像/收藏、左上锁）就点不到。
        // 所以 DOWN 先做命中判断：按在某个「可见的 overlay 按钮」上就 return false 放行。
        // 坐标口径统一：getRawX/Y（屏幕）配 getGlobalVisibleRect（屏幕）。
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                && controls.hitOverlayButton((int) event.getRawX(), (int) event.getRawY())) {
            // 不消费、不记手势状态 —— 让子 View 正常拿到这次点击。
            return false;
        }
        if (locked) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getX(); downY = event.getY(); downAt = System.currentTimeMillis();
                gesture = 0;
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                float dx = event.getX() - downX, dy = event.getY() - downY;
                if (Math.abs(dx) < dp(TOUCH_SLOP_DP) && Math.abs(dy) < dp(TOUCH_SLOP_DP)
                        && System.currentTimeMillis() - downAt < 300) {
                    controls.flashLockPrompt();
                }
            }
            return true;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX(); downY = event.getY(); downAt = System.currentTimeMillis();
                gesture = 0;
                try { downBrightness = getWindow().getAttributes().screenBrightness; } catch (Throwable ignored) {}
                if (downBrightness < 0) downBrightness = 0.5f;
                try {
                    AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    downVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
                } catch (Throwable ignored) { maxVolume = 0; }
                if (player != null) gestureStartMs = player.getTime();
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (gesture == 0) {
                    if (Math.abs(dx) < dp(TOUCH_SLOP_DP) && Math.abs(dy) < dp(TOUCH_SLOP_DP)) return true;
                    if (Math.abs(dx) > Math.abs(dy)) gesture = 1;
                    else gesture = event.getX() < root.getWidth() / 2f ? 2 : 3;
                    if (gesture == 1) ui.removeCallbacks(hideControls);
                }
                if (gesture == 1) {
                    long target = gestureStartMs + (long) (dx / Math.max(1, root.getWidth()) * SEEK_SPAN_MS);
                    if (durationMs > 0) target = Math.max(0, Math.min(durationMs, target));
                    gestureTarget = Math.max(0, target);
                    long delta = (gestureTarget - gestureStartMs) / 1000;
                    showHint((delta >= 0 ? "快进 " : "回退 ") + Math.abs(delta) + " 秒 · "
                            + fmt(gestureTarget) + (durationMs > 0 ? " / " + fmt(durationMs) : ""));
                } else if (gesture == 2) {
                    float value = downBrightness - dy / Math.max(1, root.getHeight());
                    value = Math.max(0.02f, Math.min(1f, value));
                    WindowManager.LayoutParams attrs = getWindow().getAttributes();
                    attrs.screenBrightness = value;
                    getWindow().setAttributes(attrs);
                    showHint("亮度 " + Math.round(value * 100) + "%");
                } else if (gesture == 3 && maxVolume > 0) {
                    float ratio = downVolume - dy / Math.max(1f, root.getHeight()) * maxVolume;
                    int value = Math.max(0, Math.min(maxVolume, Math.round(ratio)));
                    try {
                        AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
                    } catch (Throwable ignored) {}
                    showHint("音量 " + Math.round(value * 100f / maxVolume) + "%");
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                long spent = System.currentTimeMillis() - downAt;
                if (gesture == 1) {
                    if (player != null) player.setTime(gestureTarget);
                    ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
                } else if (gesture == 0 && spent < 260) {
                    toggleControls();
                }
                hideHintSoon();
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                hideHintSoon();
                return true;
            default:
                return false;
        }
    }

    private long gestureTarget = 0;

    private void showHint(String text) {
        controls.showHint(text);
        ui.removeCallbacks(hideHint);
    }

    private void hideHintSoon() {
        ui.removeCallbacks(hideHint);
        ui.postDelayed(hideHint, 700);
    }

    private final Runnable hideHint = new Runnable() {
        @Override public void run() { controls.hideHint(); }
    };

    // ── 播放控制 ─────────────────────────────────────────────────────

    private MediaPlayer feedTarget() {
        return feedMode ? activeFeedPlayer : player;
    }

    private void seekBy(long delta) {
        MediaPlayer player = feedTarget();
        if (player == null) return;
        long target = Math.max(0, player.getTime() + delta);
        if (durationMs > 0) target = Math.min(durationMs, target);
        player.setTime(target);
        showHint((delta > 0 ? "快进 " : "回退 ") + Math.abs(delta / 1000) + " 秒");
        hideHintSoon();
    }

    private void togglePlay() {
        MediaPlayer player = feedTarget();
        if (player == null) return;
        boolean wasPlaying = player.isPlaying();
        if (wasPlaying) {
            if (feedMode) player.pause();
            else pauseSingle();
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
        } else {
            if (feedMode || !singlePaused) {
                player.play();
            } else {
                singlePaused = false;
                if (!singleErrorPending) player.play();
                resumeSingleChecks();
            }
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
        }
        setControlsVisible(true);
    }

    private static final float[] SPEEDS = {1f, 1.25f, 1.5f, 2f, 0.75f};
    private int speedIndex = 0;

    private void toggleSpeedPanel() {
        MediaPlayer player = feedTarget();
        float current = player == null ? feedRate : player.getRate();
        if (current <= 0.01f) current = feedRate;
        // 面板的搭建（选项、高亮、显隐）归控制层；这边只说「现在是多少倍速」。
        controls.toggleSpeedPanel(current, RATE_CHOICES, new VlcControlsView.RatePicker() {
            @Override public void onPick(float rate) { chooseRate(rate); }
        });
        ui.removeCallbacks(hideControls);
    }

    private void chooseRate(float rate) {
        feedRate = rate;
        MediaPlayer player = feedTarget();
        if (player != null) player.setRate(rate);
        controls.setSpeedLabel(trimRate(rate) + "×");
        controls.hideSpeedPanel();
        showHint("倍速 " + trimRate(rate) + "×");
        hideHintSoon();
        ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
    }

    private static String trimRate(float rate) {
        String text = String.format(Locale.US, "%.2f", rate);
        if (text.endsWith("0")) text = text.substring(0, text.length() - 1);
        if (text.endsWith(".0")) text = text.substring(0, text.length() - 2);
        return text;
    }

    /**
     * 播放失败的唯一收口。
     *
     * stage 说明死在哪一环，是这些报错里唯一能拿来做归因的东西：
     *   no-url          没有地址（上游解析链就没拿到）
     *   unavailable     这个包没带内置播放器（32 位机 / so 缺失）
     *   init-throw      libVLC 起不来（so 加载、建实例时 native 抛错）
     *   vlc-error       起来了但解不了（EncounteredError）
     *   alts-exhausted  feed 模式备选线路全试完了
     */
    private void showError(String stage, String code, String text) {
        errorText = text;
        controls.setSpinnerVisible(false);
        controls.setError(text + "\n\n点返回可以换一个源试试。");
        controls.setMeta("播放失败");
        reportPlayFailure(stage, code, text);
    }

    private void showError(String stage, String text) {
        showError(stage, "", text);
    }

    private void reportPlayFailure(String stage, String code, String text) {
        if (playErrorReported) return;
        playErrorReported = true;
        JSONObject props = new JSONObject();
        try {
            props.put("stage", stage);
            if (code != null && code.length() > 0) props.put("code", code);
            props.put("msg", text == null ? "" : text);
            props.put("mode", progressMode(feedMode, feedListMode));
            props.put("ms", (int) Math.min(Math.max(0, System.currentTimeMillis() - playStartedAt), 600000L));
            RelayTrace trace = currentTrace();
            int up = trace == null ? 0 : trace.status();
            if (up > 0) props.put("up", up);
        } catch (Throwable ignored) {}
        Report.event("play", "play_error", props);
    }

    // ── libVLC 回调（跑在 VLC 自己的线程上） ──────────────────────────

    private VlcEventGate.Binding setMedia(MediaPlayer mp, Media media, int pos) {
        // 换流期间让旧流的收尾事件失效。libVLC 默认已在主线程回调，避免再排一次队。
        events.forget(mp);
        try {
            mp.setEventListener(null);
            mp.setMedia(media);
        } finally {
            media.release();
        }
        VlcEventGate.Binding binding = events.bind(mp, pos, session.generation());
        mp.setEventListener(event -> {
            if (destroyed) return;
            if (!feedMode) {
                if (!isFinishing() && mp == player && events.matches(binding, mp, curPos, session.generation())) {
                    handleEvent(event);
                }
                return;
            }
            VlcEventGate.Route route = events.feedRoute(binding, mp, pageOf(mp), session.generation(),
                    activeFeedPlayer, curPos, warmingPos, warmPos);
            if (route == VlcEventGate.Route.ACTIVE) {
                handleFeedEvent(mp, event);
            } else if (route == VlcEventGate.Route.WARM) {
                // Playing 还没有画面。只认 Vout，预热失败也不消耗当前页的换线游标。
                if (event.type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) onWarmReady(binding.pos);
                else if (event.type == MediaPlayer.Event.EncounteredError) onWarmError(mp);
            }
        });
        return binding;
    }

    private void handleEvent(MediaPlayer.Event event) {
        final int type = event.type;
        if (player == null) return;
        if (type == MediaPlayer.Event.LengthChanged) {
            long length = player.getLength();
            if (length <= 0) return;
            durationMs = length;
            if (startedAt > 0) {
                if (startedAt > 2000 && durationMs > startedAt + 3000) player.setTime(startedAt);
                startedAt = 0;
            }
        } else if (type == MediaPlayer.Event.TimeChanged) {
            long time = player.getTime();
            savedPosition = singlePosition(startedAt, savedPosition, time);
            // 纯音频没有 Vout，时钟实际前进后也应解除起播超时。
            if (singleTimeout != null && time > 0 && player.getVideoTracksCount() == 0) cancelSingleTimeout();
            if (time % 1000 < 400) {
                updateClock(time);
                describeTrack();
            }
        } else if (type == MediaPlayer.Event.Playing) {
            if (!resumed || singlePaused) {
                pauseSingle();
                return;
            }
            if (!tLogged) {
                tLogged = true;
                long now = System.currentTimeMillis();
                android.util.Log.i("HG.Vlc", "起播：onCreate→播放 " + (now - tCreate)
                        + "ms（其中 play() 之后 " + (now - tPlay) + "ms）");
            }
            controls.setSpinnerVisible(false);
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
            describeTrack();
        } else if (type == MediaPlayer.Event.Buffering) {
            if (event.getBuffering() < 100f && !player.isPlaying()) controls.setSpinnerVisible(true);
            else controls.setSpinnerVisible(false);
        } else if (type == MediaPlayer.Event.Paused) {
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            setControlsVisible(true);
        } else if (type == MediaPlayer.Event.EndReached) {
            cancelSingleTimeout();
            ended = true;
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            setControlsVisible(true);
            persist(true);
        } else if (type == MediaPlayer.Event.Vout) {
            if (singleTimeout != null && event.getVoutCount() > 0) {
                cancelSingleTimeout();
                android.util.Log.i("HG.Vlc", "视频输出就绪：play() 之后 " + (System.currentTimeMillis() - tPlay) + "ms");
            }
        } else if (type == MediaPlayer.Event.EncounteredError) {
            failSingleLine(false);
        }
    }

    private String playbackFailureText() {
        RelayTrace trace = currentTrace();
        return trace == null ? "播放中断，请重新获取地址。" : trace.message();
    }

    private void describeTrack() {
        try {
            if (player == null) return;
            IMedia.VideoTrack track = player.getCurrentVideoTrack();
            if (track == null) return;
            String codec = track.codec == null ? "" : track.codec.toUpperCase(Locale.US);
            String text = track.width + "×" + track.height
                    + (codec.length() > 0 ? " " + codec : "")
                    + " · " + (hwDecode ? "硬解优先" : "软解");
            if (!text.equals(lastMeta)) { lastMeta = text; controls.setMeta(text); }
        } catch (Throwable ignored) {}
    }

    private void updateClock(long time) {
        if (durationMs <= 0) durationMs = player == null ? 0 : player.getLength();
        controls.setClock(fmt(time) + " / " + (durationMs > 0 ? fmt(durationMs) : "--:--"));
        if (durationMs > 0) {
            int progress = (int) Math.min(1000, time * 1000 / durationMs);
            if (!controls.seekBar.isPressed()) controls.seekBar.setProgress(progress);
        }
    }

    private static String fmt(long ms) {
        if (ms <= 0) return "00:00";
        long total = ms / 1000;
        long hour = total / 3600;
        long minute = (total % 3600) / 60;
        long second = total % 60;
        if (hour > 0) return String.format(Locale.US, "%d:%02d:%02d", hour, minute, second);
        return String.format(Locale.US, "%02d:%02d", minute, second);
    }

    // ══ mini-feed：两个轮转 + 按需取地址 ══════════════════════════════

    private void initFeedVlc() throws Throwable {
        ArrayList<String> options = new ArrayList<String>();
        options.add("--no-video-title-show");
        options.add("--audio-time-stretch");
        options.add("--network-caching=" + payload.optInt("cache", 1500));
        hwDecode = !"sw".equals(payload.optString("decode", "auto"));
        if (!hwDecode) options.add("--avcodec-hw=none");
        try {
            libVLC = new LibVLC(this, options);
        } catch (Throwable e) {
            android.util.Log.w("HG.Vlc", "带参数创建失败：" + e + "，改用默认参数重试");
            libVLC = new LibVLC(this);
        }
        playerA = new MediaPlayer(libVLC);
        playerB = new MediaPlayer(libVLC);
    }

    /**
     * 某一页固定用哪个 player：按奇偶绑死（偶数页 → A，奇数页 → B）。
     *
     * 上一版是「挑一个不在当前页的」，滑相邻两集时会挑到正在播的那个，
     * 于是 stop 掉用户正在看的流 —— 表现就是「上一集还有声音，新的一集黑屏」。
     * 奇偶绑定后相邻页永远落在两个不同的 player 上，互不干扰，滑回上一集
     * 还能从暂停的位置接着播。
     */
    private MediaPlayer slotFor(int pos) {
        if (playerA == null) return null;
        return (pos % 2 == 0) ? playerA : playerB;
    }

    private int pageOf(MediaPlayer mp) {
        if (mp == null) return -1;
        return mp == playerA ? pageA : (mp == playerB ? pageB : -1);
    }

    /** 认领着这一页的 player。没认领（或认领的是别的页）就给 null。 */
    private MediaPlayer playerFor(int pos) {
        MediaPlayer mp = slotFor(pos);
        return pageOf(mp) == pos ? mp : null;
    }

    /** 播某页。同一槽位换页时先停旧流，vout 拆了再接。 */
    private void playPage(int pos, String url) {
        MediaPlayer mp = slotFor(pos);
        if (mp == null) return;
        int claimed = pageOf(mp);
        if (claimed >= 0 && claimed == warmingPos) {
            // 首帧还没到就滑入，不能把预热流当作暂停过的正片复用。
            warmingPos = -1;
            session.clearPlayingUrl(mp);
        }
        if (claimed == warmPos && (claimed != pos || !url.equals(warmUrl))) {
            warmPos = -1;
            warmUrl = "";
        }
        if (claimed != pos) {
            if (claimed >= 0) {
                // 这个槽位之前认领的是同奇偶的另一页（0↔2、1↔3）。必须停掉，
                // 否则 setMedia 会在旧流上叠加 —— VLC 会报 Cancellation 然后黑屏。
                try { mp.stop(); } catch (Throwable ignored) {}
            }
            try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
            session.clearPlayingUrl(mp);
            if (mp == playerA) pageA = pos; else pageB = pos;
        }
        // 预热已经就绪的那一页：demuxer、硬解、第一帧都在手上，play() 就能出画。
        // 这条必须排在幂等分支前面 —— 幂等分支是「暂停过的地方接着放」，
        // 预热是「从一开始放」，位置和音量都不一样。
        PageView warmPage = feedAdapter == null ? null : feedAdapter.pageAt(pos);
        boolean warmSurfaceOk = warmPage != null && warmPage.texture.isAvailable()
                && attachedTo.get(mp) == warmPage.texture && mp.getVLCVout().areViewsAttached();
        if (pos == warmPos && pageOf(mp) == pos && url.equals(warmUrl) && warmSurfaceOk) {
            try {
                long resume = resumeOf(pos);
                if (resume > 2000 && mp.getTime() < resume - 500) mp.setTime(resume);
                if (!mp.isPlaying()) mp.play();
                mp.setVolume(100);
            } catch (Throwable ignored) {}
            awaitingFirstFrame = false;
            warmPos = -1;
            warmUrl = "";
            if (Math.abs(feedRate - 1f) > 0.01f) {
                try { mp.setRate(feedRate); } catch (Throwable ignored) {}
            }
            attachVout(pos, true);
            activeFeedPlayer = mp;
            MediaPlayer otherWarm = (mp == playerA) ? playerB : playerA;
            try { if (otherWarm.isPlaying()) otherWarm.pause(); } catch (Throwable ignored) {}
            controls.setSpinnerVisible(false);
            setControlsVisible(false);
            updateEpisodeUi();
            return;
        }
        if (pos == warmPos && !warmSurfaceOk) {
            // 暖着的那一页的 TextureView 已经被回收了，暖的那份用不上。
            warmPos = -1;
            warmUrl = "";
            session.clearPlayingUrl(mp);
        }
        // 幂等：这一页就挂在这个 player 上、地址也没变。滑走又滑回来走这条。
        if (pos == claimed && warmSurfaceOk && url.equals(session.playingUrlOf(mp))) {
            try {
                if (!mp.isPlaying()) mp.play();
                mp.setVolume(100);
            } catch (Throwable ignored) {}
            if (Math.abs(feedRate - 1f) > 0.01f) {
                try { mp.setRate(feedRate); } catch (Throwable ignored) {}
            }
            attachVout(pos, true);
            activeFeedPlayer = mp;
            MediaPlayer otherQuiet = (mp == playerA) ? playerB : playerA;
            try { if (otherQuiet.isPlaying()) otherQuiet.pause(); } catch (Throwable ignored) {}
            controls.setSpinnerVisible(false);
            updateEpisodeUi();
            return;
        }
        if (claimed == pos) {
            // 同页换线或重开预热流也要先停旧输入，避免尾部事件进入新监听器。
            try { mp.stop(); } catch (Throwable e) {
                android.util.Log.d("HG.Vlc", "同页重开前停流失败：" + e);
            }
        }
        Media media = new Media(libVLC, Uri.parse(relayUrl(mp, url)));
        media.setHWDecoderEnabled(hwDecode, false);
        String referer = payload.optString("referer", "");
        String agent = payload.optString("ua", "");
        if (referer.length() > 0) media.addOption(":http-referrer=" + referer);
        if (agent.length() > 0) media.addOption(":http-user-agent=" + agent);
        // 先接 surface 再起播。反过来的话 play() 一提交，音频输出立刻起来，
        // 而视频输出还在等 attach —— 声音先到、画面后到，中间那段就是黑屏。
        // 单集模式那条路（startVlc）一直是先 attach 再 play，这里对齐。
        attachVout(pos, true);
        setMedia(mp, media, pos);
        session.setPlayingUrl(mp, url);
        long resume = resumeOf(pos);
        // 先静音起播，等第一帧（Vout 事件）再把声音抬起来 —— 见 awaitingFirstFrame。
        mp.setVolume(0);
        awaitingFirstFrame = true;
        ui.removeCallbacks(unmuteRunnable);
        // 兜底给到 3 秒：--network-caching 是 1500ms，首帧常常 1.5~2 秒才来，
        // 1.5 秒就抬音量等于没等。
        ui.postDelayed(unmuteRunnable, 3000);
        mp.play();
        // play() 后立刻 setTime 会被丢（还没有 demuxer，见单集模式 startVlc 里
        // 那段注释），先记下来，等 LengthChanged 事件再落。
        pendingResume = resume;
        if (Math.abs(feedRate - 1f) > 0.01f) mp.setRate(feedRate);
        // 兜底：setMedia 之后 VLC 有可能重建 vout，而页面此时可能才布局完。
        attachVout(pos, true);
        activeFeedPlayer = mp;
        // 另一个若在响，静下来（它认领着别的页，回滑时从原地继续）
        MediaPlayer other = (mp == playerA) ? playerB : playerA;
        try { if (other.isPlaying()) other.pause(); } catch (Throwable ignored) {}
        // 转圈留到真正出帧（Playing 事件）再撤。play() 一回来就撤掉的话，
        // 用户看到的是一块黑屏，而不是「正在加载」。
        controls.setSpinnerVisible(true);
        setControlsVisible(false);
        updateEpisodeUi();
    }

    private void attachVout(int pos) {
        attachVout(pos, false);
    }

    /**
     * 把某页的 vout 接到它那页的 TextureView 上（页面没就绪就等 surface 回调再接）。
     *
     * force=true 时无论当前挂没挂都先拆再挂。VLC 在已 attach 的状态下换 view 不会
     * 真正切到新 surface 上 —— 复用出来的 PageView 换个 position 之后画面就写进
     * 了旧的那个（已回收的）surface，屏上只剩黑。
     */
    private void attachVout(int pos, boolean force) {
        final MediaPlayer mp = playerFor(pos);
        if (mp == null) return;
        PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(pos);
        if (pv == null || !pv.surfaceReady) return;
        try {
            IVLCVout vout = mp.getVLCVout();
            // 幂等：同一块 TextureView 上已经挂着，就别再拆一次。
            boolean sameView = attachedTo.get(mp) == pv.texture;
            if (sameView && vout.areViewsAttached()) {
                setWindowSizeFor(mp, pv.getWidth(), pv.getHeight());
                return;
            }
            if (force) {
                try { vout.detachViews(); } catch (Throwable ignored) {}
                attachedTo.remove(mp);
            }
            vout.setVideoView(pv.texture);
            if (!vout.areViewsAttached()) vout.attachViews();
            attachedTo.put(mp, pv.texture);
            setWindowSizeFor(mp, pv.getWidth(), pv.getHeight());
        } catch (Throwable e) {
            // 挂不上 vout 的表现是「有声无画」，黑屏又无日志最难查，留一行。
            android.util.Log.d("AIIvideo", "[player] 挂 vout 失败 pos=" + pos + "：" + e);
        }
    }

    /** 画面就绪了（或被兜底定时器叫醒）：把音量抬回正常。 */
    private void unmute() {
        ui.removeCallbacks(unmuteRunnable);
        if (!awaitingFirstFrame) return;
        awaitingFirstFrame = false;
        try {
            if (activeFeedPlayer != null) activeFeedPlayer.setVolume(100);
        } catch (Throwable ignored) {}
    }

    /** 除了 keepPos 那一页自己的 player，别的都暂停。 */
    private void silenceOthers(int keepPos) {
        MediaPlayer keep = slotFor(keepPos);
        MediaPlayer first = (playerA != null && playerA != keep) ? playerA : null;
        MediaPlayer second = (playerB != null && playerB != keep) ? playerB : null;
        try { if (first != null && first.isPlaying()) first.pause(); } catch (Throwable ignored) {}
        try { if (second != null && second.isPlaying()) second.pause(); } catch (Throwable ignored) {}
    }

    private void activate(int pos) {
        if (pos < 0 || pos >= pageCount()) return;
        // startPlayback 会调一次，RecyclerView 首次布局的 scroll-idle 还会调一次。
        // 不去重的话第二次会对正在播的 player 再 setMedia 一遍 —— VLC 当场把
        // 输入流取消掉（日志是 Cancellation + Failed to create demuxer），黑屏。
        if (pos == curPos && playerFor(pos) != null && playerFor(pos) == activeFeedPlayer) return;
        ui.removeCallbacks(unmuteRunnable);
        awaitingFirstFrame = false;
        pendingResume = 0;
        curPos = pos;
        updateEpisodeUi();
        if (feedListMode) {
            for (RailMark mark : RailMark.values()) {
                controls.setRailMark(mark, false, false);
                requestMark(mark, false);
            }
        }
        // 同步刷新右侧圆形封面头像（随刷到哪条变）。
        refreshRailCover();
        // 落盘不在这儿做：此刻 activeFeedPlayer 还指着上一集的 player，会写出
        // 「新集号 + 旧集位置」的记录。挪到 playPage 认领完新 player 之后（两条
        // 播放路径里各一次）。
        ui.removeCallbacks(prewarmRunnable);
        prewarmPending = -1;
        // 滑走就闭嘴：上一集的声音不能跟着新的一页继续响。地址还没到之前
        // 屏幕上什么都没有，声音却还是上一集 —— 用户只会当成卡死。
        silenceOthers(pos);
        // 滑回一集失败过的页面时要重新给机会：上一次可能只是那会儿网络抖了。
        session.clearFailed(pos);
        // 滑到末条附近还有下一页就向前端要（去重 + listToken 校验在 requestMoreFeed 里）。
        maybeRequestMoreFeed(pos);
        String url = session.reusableUrl(pos);
        if (url != null) {
            playPage(pos, url);
            // 到这儿 activeFeedPlayer 已经指向新集了，落盘才是自洽的记录。
            persistFeedProgress();
            preloadAround(pos);
            prewarmNeighbor(pos);
            return;
        }
        resolvePage(pos);
    }

    private void resolvePage(int pos) {
        // 失败过的页不拉黑名单：AGE 那条 wasm 线路要十几秒，网络抖一下就失败，
        // 拉黑的话用户划走再回来也永远拿不到。重试交给 resolving 去重就行。
        PageView pv = feedAdapter.pageAt(pos);
        if (pv != null) { pv.spin.setVisibility(View.VISIBLE); pv.error.setVisibility(View.GONE); }
        final int target = pos;
        if (!session.beginResolve(pos)) return;   // 已经有人在取了
        final int gen = session.generation();
        final String videoId = pageVideoId(target);
        final int episode = pageEpisode(target);
        new Thread(new Runnable() {
            @Override public void run() {
                final EpisodeResolution resolved = resolveViaJs(videoId, episode);
                ui.post(new Runnable() {
                    @Override public void run() {
                        // 换 payload/页面已销毁后，这一场解析的回包必须丢弃：
                        // reset 已经清过 resolving，不能再误清/污染新会话。
                        if (destroyed || gen != session.generation()) return;
                        session.endResolve(target);
                        if (resolved == null || resolved.url.isEmpty() || !session.accept(target, resolved.url, resolved.alts, resolved.at)) {
                            session.markFailed(target);
                            if (target != curPos) return;
                            forgetEpisode(target);
                            // FEED_LIST：取不到地址（含非 http(s)）的条目一律跳过，别卡死。
                            if (feedListMode) {
                                skipDeadFeedItem(target);
                                return;
                            }
                            PageView pv = feedAdapter.pageAt(target);
                            if (pv != null) {
                                pv.spin.setVisibility(View.GONE);
                                pv.error.setVisibility(View.VISIBLE);
                                pv.error.setText(resolutionError(pageEpisode(target), resolved));
                            }
                            return;
                        }
                        if (target == curPos) {
                            playPage(target, session.urlOf(target));
                            // 同上：等 activeFeedPlayer 指向新集再落盘。
                            persistFeedProgress();
                            preloadAround(target);
                        }
                        prewarmNeighbor(curPos);
                    }
                });
            }
        }).start();
    }

    /**
     * FEED_LIST：某条取不到地址就跳过它，自动落到下一条。
     *
     * <p>取不到（空/非 http(s)）说明这条源这边播不了（图文、合集、被判死的线路），
     * 抖音式体验里不该卡在这一条上白转圈。跳过策略：优先往下滑到下一条；已是最后
     * 一条则往上退一条；两侧都没了（全列表都死了）就停在这一页显示一句提示。
     */
    private void skipDeadFeedItem(int pos) {
        PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(pos);
        if (pv != null) { pv.spin.setVisibility(View.GONE); pv.error.setVisibility(View.GONE); }
        int next = pos + 1;
        if (next < pageCount()) {
            if (pager != null) pager.smoothScrollToPosition(next);
            return;
        }
        int prev = pos - 1;
        if (prev >= 0) {
            if (pager != null) pager.smoothScrollToPosition(prev);
            return;
        }
        if (pv != null) {
            pv.error.setVisibility(View.VISIBLE);
            pv.error.setText("这一条播不了，滑到别的视频试试");
        }
    }

    /**
     * 把用户最可能滑到的那一页先起播、静音、停在第一帧上。
     *
     * 两个 player 按奇偶绑定，所以「另一个槽位」天然空着，不用第三个 player。
     * 代价是不能同时预两个邻居 —— 它们在同一个槽位上，谁后跑谁把谁挤掉。
     * 那就按滑动方向猜：手指往上推就预下一集，往下拉就预上一集，跟用户走。
     *
     * 只有 Vout 事件真的来了才算预热完成（见 onWarmReady）。没完成就滑过去，
     * playPage 会照旧走完整重开 —— 不能拿一条没出过画的黑流当暖的。
     */
    private void prewarmNeighbor(int pos) {
        if (!feedMode) return;
        prewarmPending = pos;
        ui.removeCallbacks(prewarmRunnable);
        // 等 900ms 再动手：刚切过来的那一页正在建硬解实例，这时候再去抢一份，
        // 有的机器只给两份硬件解码器，会把当前这一页挤掉（表现是刚出的画面又黑了）。
        ui.postDelayed(prewarmRunnable, 900);
    }

    private void prewarmNeighborNow(int pos) {
        if (destroyed || !feedMode || pos != curPos) return;
        final int target = pos + warmDirection;
        if (target < 0 || target >= pageCount()) return;
        // 已经暖着/正在暖的同一页不重复折腾。
        if (target == warmingPos) return;
        String url = session.reusableUrl(target);
        // 地址还没取回来（preload 还在排队）。等它回来会再叫一次这个方法。
        if (url == null || url.length() == 0) return;
        if (target == warmPos && url.equals(warmUrl)) return;
        MediaPlayer mp = slotFor(target);
        if (mp == null || mp == activeFeedPlayer) return;
        // 这个槽位本来就停在目标页上（刚从那儿滑过来、被 pause 了）—— 它比新起
        // 一条更暖：解复用、缓冲、连最后一帧都还在。别再 restart 一遍，那样反而
        // 把进度和缓冲全扔掉，来回滑一下就要重开两次。
        if (pageOf(mp) == target && url.equals(session.playingUrlOf(mp))) {
            warmingPos = -1;
            warmPos = target;
            warmUrl = url;
            return;
        }
        PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(target);
        // 没有可用的 TextureView 就挂不上 vout，起播只会得到一个浮空窗口。
        if (pv == null || !pv.surfaceReady) return;

        // 这个槽位可能还认领着同奇偶的旧页（隔了两页以上），停掉换人。
        try { mp.stop(); } catch (Throwable ignored) {}
        try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
        attachedTo.remove(mp);
        session.clearPlayingUrl(mp);
        warmPos = -1;
        warmUrl = "";
        if (mp == playerA) pageA = target; else pageB = target;

        Media media = new Media(libVLC, Uri.parse(relayUrl(mp, url)));
        media.setHWDecoderEnabled(hwDecode, false);
        String referer = payload.optString("referer", "");
        String agent = payload.optString("ua", "");
        if (referer.length() > 0) media.addOption(":http-referrer=" + referer);
        if (agent.length() > 0) media.addOption(":http-user-agent=" + agent);
        VlcEventGate.Binding binding = setMedia(mp, media, target);
        session.setPlayingUrl(mp, url);
        attachVout(target, true);
        mp.setVolume(0);
        warmingPos = target;
        try {
            mp.play();
        } catch (Throwable e) {
            onWarmError(mp);
            return;
        }
        // 长时间等不到 Vout（线路慢、或者这条流就是没有视频轨）就把「正在预热」
        // 的标记撤掉，别把这一页永久占住 —— 将来再滑到这儿还能重新试。
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!destroyed && warmingPos == target && mp != activeFeedPlayer
                        && events.matches(binding, mp, pageOf(mp), session.generation())) {
                    onWarmError(mp);
                }
            }
        }, 6000);
        android.util.Log.d("HG.Vlc", "预热" + pageLabel(target) + "（方向 " + warmDirection + "）");
    }

    /**
     * 预热出第一帧了：停在这一帧上，把声音继续压着。
     *
     * 停住而不是让它放，是为了不跟正在看的这一集抢解码和带宽；seek 到这一集
     * 自己的续播点会让 VLC 在暂停态下把那一帧解出来 —— 正好就是滑过去要的第一帧。
     */
    private void onWarmReady(int pos) {
        if (pos != warmingPos) return;
        warmingPos = -1;
        MediaPlayer mp = slotFor(pos);
        if (mp == null || pageOf(mp) != pos) return;
        try {
            long resume = resumeOf(pos);
            mp.setTime(resume > 2000 ? resume : 0);
            mp.pause();
            mp.setVolume(0);
        } catch (Throwable ignored) {}
        warmPos = pos;
        String url = session.playingUrlOf(mp);
        warmUrl = url == null ? "" : url;
        PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(pos);
        if (pv != null) pv.spin.setVisibility(View.GONE);
        android.util.Log.d("HG.Vlc", "预热就绪：" + pageLabel(pos));
    }

    /**
     * 预热中的 player 在滑到这一页之前就报错了。
     *
     * <p>此时它还不是 activeFeedPlayer，不能直接走 {@link #tryNextAlt()} —— 那会提前
     * 消耗换线游标（用户还没看到这一页，备选就少了一条），而且失败时的 UI 也不对。
     * 但也不能什么都不做：留着 {@code playingUrl}/{@code warmPos} 会让之后 activate
     * 的 playPage 走「暖着/地址没变」分支直接重放一个已报错的 media，卡在黑屏或转圈。
     * 所以只清掉这份预热账本与地址对应，让用户滑过来时重新 setMedia；若那时再报错，
     * 才由 active 路径按固定顺序消耗下一条备选。
     */
    private void onWarmError(MediaPlayer mp) {
        int pos = pageOf(mp);
        if (pos < 0) return;
        events.forget(mp);
        if (warmingPos == pos) warmingPos = -1;
        if (warmPos == pos) {
            warmPos = -1;
            warmUrl = "";
        }
        session.clearPlayingUrl(mp);
        try { mp.stop(); } catch (Throwable ignored) {}
        android.util.Log.d("HG.Vlc", "预热失败（保留换线游标）：" + pageLabel(pos));
    }

    /** 相邻两集的地址先要回来（只握手，不起播），滑动出去时基本是即时的。 */
    private void preloadAround(int pos) {
        preload(pos + 1);
        preload(pos - 1);
    }

    private void preload(final int pos) {
        if (pos < 0 || pos >= pageCount() || session.reusableUrl(pos) != null || session.isResolving(pos)
                || session.hasFailed(pos)) return;
        session.beginResolve(pos);
        final int gen = session.generation();
        final String videoId = pageVideoId(pos);
        final int episode = pageEpisode(pos);
        new Thread(new Runnable() {
            @Override public void run() {
                final EpisodeResolution resolved = resolveViaJs(videoId, episode);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (destroyed || gen != session.generation()) return;
                        session.endResolve(pos);
                        if (resolved != null && !resolved.url.isEmpty() && session.accept(pos, resolved.url, resolved.alts, resolved.at)) {
                            // 用户可能在预取排队期间就滑到了这一页 —— 那时 activate
                            // 看到 resolving 里已有它就直接返回了，没人负责起播，
                            // 结果就是画面停在上一集、声音也还是上一集。这里补上。
                            if (pos == curPos) {
                                playPage(pos, session.urlOf(pos));
                                preloadAround(pos);
                            }
                            // 预取回来的地址可能正好是用户要滑向的那一页，趁热接上。
                            prewarmNeighbor(curPos);
                        } else if (pos == curPos) {
                            PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(pos);
                            if (pv != null) {
                                pv.spin.setVisibility(View.GONE);
                                if (feedListMode) {
                                    skipDeadFeedItem(pos);
                                } else {
                                    pv.error.setVisibility(View.VISIBLE);
                                    pv.error.setText(resolutionError(pageEpisode(pos), resolved));
                                }
                            }
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * 找页面要播放地址。解密、wasm、多线路全在页面那头，这里只发一个问题。
     *
     * 主线程通过 MainActivity 调用 window.__hgNativeEpisode(id, ep)，后台线程等待结果。
     *
     * @param videoId 这一页的视频 id。SERIES 恒为 payload.id；FEED_LIST 取 feedList[pos].id。
     *                缓存 key 是 {@code id:ep}（前端 __hgNativeEps 表同口径），跨 id 天然不串。
     */
    private EpisodeResolution resolveViaJs(String videoId, int ep) {
        // 页面那个口子是同步的：有缓存当场给，没有就回去发起解析、返回空串。
        // 所以这里轮询——当前集一般第一击就中（网页播放器刚播过它），
        // 预取的邻集要等页面解析完，AGE 那条 wasm 线路最慢十几秒。
        // 等待页面回调的时间也计入解析总时限。
        //
        // 页面钩子本身负责缓存/TTL，这里不再维护第二份 id:ep 表或 Promise 垫片，
        // 每次直接问它：拿到对象就 JSON.stringify 成字符串交给 Java 解析器；
        // 旧版直接返回 URL 字符串的也原样透传。
        final String idLit = JSONObject.quote(videoId == null ? "" : videoId);
        final String script =
                "(function(){"
                + "try{"
                + "var v = window.__hgNativeEpisode && window.__hgNativeEpisode(" + idLit + "," + ep + ");"
                + "if (!v) return '';"
                + "return typeof v === 'string' ? v : JSON.stringify(v);"
                + "}catch(e){return '';}"
                + "})()";
        long until = android.os.SystemClock.elapsedRealtime() + CatalogBudget.PLAYBACK_MS;
        long left;
        while (!destroyed && (left = until - android.os.SystemClock.elapsedRealtime()) > 0) {
            EpisodeResolution parsed = parseEpisodeResolution(askPageOnce(script, Math.min(left, 5000)));
            if (parsed != null) return parsed;
            left = until - android.os.SystemClock.elapsedRealtime();
            if (left <= 0) break;
            try { Thread.sleep(Math.min(500, left)); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return destroyed ? null : PARSE_TIMEOUT;
    }

    private static final EpisodeResolution PARSE_TIMEOUT = new EpisodeResolution("", null, 0);
    private static final EpisodeResolution PARSE_PROXY = new EpisodeResolution("", null, 0);

    static String resolutionError(int number, EpisodeResolution result) {
        if (result == PARSE_PROXY) return "系统代理连接失败，请检查代理设置后重试。";
        return "第 " + number + " 集" + (result == PARSE_TIMEOUT ? CatalogBudget.PLAYBACK_TIMEOUT : "取不到播放地址")
                + "，滑到别的集再回来试试";
    }

    /** 一集解析结果：主地址 + 备选线路（可能为空表）。包内可见供单测直接构造/断言。 */
    static final class EpisodeResolution {
        final String url;
        final String[] alts;
        final long at;

        EpisodeResolution(String url, String[] alts, long at) {
            this.at = at;
            this.url = url == null ? "" : url;
            this.alts = alts == null ? NO_ALTS : alts;
        }
    }

    /**
     * 解析 {@link #resolveViaJs} 从页面拿回来的字符串。
     *
     * <p>新契约是 {@code {"url":"...","alts":["..."]}} 的 JSON 文本；旧契约是裸 URL
     * 字符串，照样收下（备选为空表）。字段只认严格字符串类型，主地址和备选都必须
     * 是 http(s)。空串/坏 JSON/缺 url 一律返回 null，交给轮询继续等。
     */
    static EpisodeResolution parseEpisodeResolution(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.length() == 0) return null;
        if (text.charAt(0) == '"') {
            // 防御：若调用方没先解开 JSON 字符串字面量，这里补解一层。
            try {
                Object value = new org.json.JSONTokener(text).nextValue();
                if (!(value instanceof String)) return null;
                text = ((String) value).trim();
                if (text.length() == 0) return null;
            } catch (org.json.JSONException e) {
                return null;
            }
        }
        if (text.charAt(0) == '{') {
            try {
                JSONObject obj = new JSONObject(text);
                if ("timeout".equals(obj.optString("error"))) return PARSE_TIMEOUT;
                if ("proxy".equals(obj.optString("error"))) return PARSE_PROXY;
                Object urlValue = obj.opt("url");
                if (!(urlValue instanceof String)) return null;
                String url = (String) urlValue;
                if (!isHttpUrl(url)) return null;
                ArrayList<String> alts = new ArrayList<String>();
                Object altsValue = obj.opt("alts");
                if (altsValue instanceof org.json.JSONArray) {
                    org.json.JSONArray arr = (org.json.JSONArray) altsValue;
                    for (int i = 0; i < arr.length(); i++) {
                        Object lineValue = arr.opt(i);
                        if (!(lineValue instanceof String)) continue;
                        String line = (String) lineValue;
                        // 备选在保存前就剔掉主地址与非法项；数组此后固定不变，
                        // 换线游标不会因筛选而错位。
                        if (!isHttpUrl(line) || line.equals(url)) continue;
                        alts.add(line);
                    }
                }
                return new EpisodeResolution(url, alts.toArray(new String[0]), obj.optLong("at", System.currentTimeMillis()));
            } catch (org.json.JSONException e) {
                return null;
            }
        }
        // 旧契约：裸 http(s) URL 字符串。
        if (!isHttpUrl(text)) return null;
        return new EpisodeResolution(text, NO_ALTS, System.currentTimeMillis());
    }

    /** 只接受 http(s) 绝对地址；纯函数，包内可见供单测。 */
    static boolean isHttpUrl(String url) {
        if (url == null || url.indexOf('\\') >= 0) return false;
        int start = url.regionMatches(true, 0, "https://", 0, 8) ? 8
                : url.regionMatches(true, 0, "http://", 0, 7) ? 7 : -1;
        if (start < 0 || start >= url.length() || "/\\?#".indexOf(url.charAt(start)) >= 0) return false;
        for (int i = start; i < url.length(); i++) {
            if (Character.isWhitespace(url.charAt(i)) || Character.isISOControl(url.charAt(i))) return false;
        }
        return okhttp3.HttpUrl.parse(url) != null;
    }

    /** 在页面里跑一段同步脚本，拿回字符串（没有/失败都是空串）。 */
    private String askPageOnce(final String script) {
        return askPageOnce(script, 5000);
    }

    private String askPageOnce(final String script, long waitMs) {
        try {
            MainActivity host = MainActivity.host;
            if (host == null) return "";
            // 等待方可能已超时。迟到的回调也必须立即释放主线程。
            java.util.concurrent.CompletableFuture<String> reply = new java.util.concurrent.CompletableFuture<>();
            ui.post(() -> {
                try {
                    host.evaluatePlayerScript(script, reply::complete);
                } catch (RuntimeException e) {
                    reply.completeExceptionally(e);
                }
            });
            String raw = reply.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (raw == null || raw.length() < 2) return "";
            Object value = new org.json.JSONTokener(raw.trim()).nextValue();
            return value instanceof String ? (String) value : "";
        } catch (Throwable e) {
            android.util.Log.w("HG.Vlc", "读取页面数据失败", e);
            return "";
        }
    }

    /**
     * 滑到末条附近且还有下一页时，向前端要更多（H-2）。
     *
     * <p>触发时机：{@link #activate} 与 EndReached 末条两条路都调。去重靠
     * {@link #feedMorePending} + {@link #listToken} 校验。真正的拉页在前端：
     * 原生先调用 {@code window.__hgNativeFeedMore(listToken, fromIndex)} 通知前端，
     * 前端拉完把结果写进 {@code window.__hgNativeFeedQueue[listToken]}（前端用
     * {@code __hgNativeFeedAppend} 完成写入），原生这边轮询把队列读走。
     *
     * <p>不该动就绝不动作：{@code hasMore=false} / 已在请求 / 离末条还远，都直接返回。
     */
    private void maybeRequestMoreFeed(int pos) {
        if (!feedListMode) return;
        if (!hasMore || feedMorePending) return;
        // 距离末条还剩 2 条以内才提前要，避免滑到底才现拉（会空转）。
        if (pos < pageCount() - 2) return;
        feedMorePending = true;
        final String token = listToken;
        final int fromIndex = pageCount();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // ① 叫前端去拉（幂等：前端自己有 loading 互斥）。
                    askPageOnce("(function(){try{var f=window.__hgNativeFeedMore;"
                            + "if(typeof f==='function')f(" + JSONObject.quote(token) + "," + fromIndex + ");"
                            + "}catch(e){}return 'ok';})()");
                    // ② 轮询读前端写进来的队列（最多 ~12s，和 resolveViaJs 一个量级）。
                    for (int attempt = 0; attempt < 30; attempt++) {
                        final String payloadJson = askPageOnce(
                                "(function(){try{var q=window.__hgNativeFeedQueue||{};"
                                + "var t=" + JSONObject.quote(token) + ";"
                                + "if(q[t]){var v=q[t];delete q[t];return (typeof v==='string')?v:JSON.stringify(v);}"
                                + "}catch(e){}return '';})()");
                        if (payloadJson != null && payloadJson.length() > 0) {
                            final String got = payloadJson;
                            ui.post(new Runnable() {
                                @Override public void run() { onFeedMoreResult(token, got); }
                            });
                            return;
                        }
                        try { Thread.sleep(400); } catch (InterruptedException e) { return; }
                    }
                } finally {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (token.equals(listToken)) feedMorePending = false;
                        }
                    });
                }
            }
        }).start();
    }

    /**
     * 续页回包。{@code listToken} 仍等于当前才采纳（防串台：换列表/换形态的旧回包丢弃）。
     *
     * @param payloadJson 前端给的结果 {@code {"items":[{id,title,cover,source}...],"hasMore":bool}}
     */
    private void onFeedMoreResult(String token, String payloadJson) {
        if (!feedListMode) return;
        if (!token.equals(listToken)) {
            android.util.Log.d("AIIvideo", "[player] feed-more 回包 listToken 已变，丢弃");
            return;
        }
        int added = appendFeedItems(feedList, payloadJson);
        if (added > 0) {
            feedAdapter.notifyItemRangeInserted(feedList.size() - added, added);
            android.util.Log.d("AIIvideo", "[player] feed-more 追加 " + added + " 条");
        }
        // hasMore 由回包决定：没有更多就停，避免无限请求空页。
        try {
            org.json.JSONObject obj = new org.json.JSONObject(payloadJson);
            hasMore = obj.optBoolean("hasMore", false);
        } catch (Throwable ignored) { hasMore = false; }
    }

    /**
     * 解析续页 JSON 并追加到 feedList，返回追加条数。
     *
     * <p>纯逻辑（不碰 UI/网络），单测可直接喂 JSON。字段口径同 payload.feedList。
     */
    static int appendFeedItems(final java.util.List<FeedItem> target, String payloadJson) {
        if (target == null || payloadJson == null || payloadJson.length() == 0) return 0;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(payloadJson);
            org.json.JSONArray items = obj.optJSONArray("items");
            if (items == null) return 0;
            int before = target.size();
            for (int i = 0; i < items.length(); i++) {
                org.json.JSONObject one = items.optJSONObject(i);
                if (one == null) continue;
                String id = one.optString("id", "").trim();
                if (id.length() == 0) continue;
                target.add(new FeedItem(id, one.optString("title", ""),
                        one.optString("cover", ""), one.optString("source", "")));
            }
            return target.size() - before;
        } catch (Throwable e) {
            return 0;
        }
    }

    /**
     * 调用 window.hgFeedOpenDetail(id) 打开视频详情。
     *
     * <p>前端钩子只在 WebView 里切页面，**不会**让原生 Activity 退出 —— 必须这里自己
     * 收尾：等前端同步回执（askPageOnce 闩锁拿到 'ok'）后，先落进度、停播、再 finish()，
     * 把前台还给 MainActivity 露出 WebView 详情页。
     *
     * <p>顺序很关键：先 {@link #persistFeedProgress()}（否则进度丢）→ 停 player
     * （暂停+静音；真正 release 交给 onDestroy，避免这里先把 activeFeedPlayer 置空后
     * onDestroy 再落盘把位置覆盖成 0）→ finish()。
     *
     * <p>不调 onBackPressed：那是「退回原位续刷」的语义，这里要的是 finish 显示 WebView
     * 详情。返回续刷靠前端兜底（hgFeedOpenDetail 已记 feedReturnContext，返回时前端
     * returnFromDetail 重拉）——WebView 存活于 MainActivity，finish 不清理那些前端状态。
     */
    private void openFeedDetail() {
        final String id = pageVideoId(curPos);
        if (id == null || id.length() == 0) return;
        new Thread(new Runnable() {
            @Override public void run() {
                // askPageOnce 同步等 onReceiveValue 回执，拿到 'ok' 再收尾，防 finish 太快回执还没送达。
                askPageOnce("(function(){try{var f=window.hgFeedOpenDetail;"
                        + "if(typeof f==='function')f(" + JSONObject.quote(id) + ");"
                        + "}catch(e){}return 'ok';})()");
                ui.post(new Runnable() {
                    @Override public void run() {
                        leaveToWebDetail();
                    }
                });
            }
        }).start();
    }

    /** 让出前台给 WebView 详情页：落进度 → 停播（不 release，release 归 onDestroy）→ finish。 */
    private void leaveToWebDetail() {
        if (!canLeaveToWebDetail(isFinishing(), isDestroyed())) return;
        // 1) 先落进度（activeFeedPlayer 此刻仍活着，getTime 是真位置）。
        persistFeedProgress();
        // 2) 停播：暂停+静音，别让声音跟着 finish 后的一小段继续响。
        //    不置空 activeFeedPlayer / 不 releaseFeedPlayers —— 否则 onDestroy 再落盘会把位置写成 0。
        try {
            if (activeFeedPlayer != null) {
                try { activeFeedPlayer.setVolume(0); } catch (Throwable ignored) {}
                try { if (activeFeedPlayer.isPlaying()) activeFeedPlayer.pause(); } catch (Throwable ignored) {}
            }
            if (player != null) {
                try { if (player.isPlaying()) player.pause(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        // 3) 退出本 Activity，露出 MainActivity 里的 WebView 详情页。onDestroy 再兜底
        //    persistFeedProgress()（位置不变）+ releaseFeedPlayers() 收资源。
        finish();
    }

    /**
     * 是否还该执行「让出前台」的收尾：正在结束 / 已销毁就不做（防重复 finish、防
     * Activity 已死时再 touch player）。纯函数，单测钉。
     */
    static boolean canLeaveToWebDetail(boolean finishing, boolean destroyed) {
        return !finishing && !destroyed;
    }

    enum RailMark {
        LIKE("Like"), BOOKMARK("Bookmark");

        final String name;
        RailMark(String name) { this.name = name; }

        String script(String id, boolean toggle) {
            String action = toggle ? "Toggle" + name : name + "State";
            return "(function(id){var on=window.__hgFeed" + action + "(id);"
                    + "return [!!on,!!window.__hgFeed" + name + "Ready(id)];})(" + JSONObject.quote(id) + ")";
        }
    }

    // 主线程按操作分别淘汰旧请求，点赞不会中断收藏的回读。换片再刷回来也要丢弃旧回调。
    private final java.util.EnumMap<RailMark, Object> railRequests = new java.util.EnumMap<>(RailMark.class);

    private void requestMark(RailMark mark, boolean toggle) {
        Object token = new Object();
        railRequests.put(mark, token);
        requestMark(mark, toggle, token, pageVideoId(curPos), 0);
    }

    private boolean currentMark(RailMark mark, Object token, String id) {
        return railRequests.get(mark) == token && feedListMode && controls != null && !isDestroyed()
                && id != null && !id.isEmpty() && id.equals(pageVideoId(curPos));
    }

    private void requestMark(RailMark mark, boolean toggle, Object token, String id, int attempt) {
        MainActivity host = MainActivity.host;
        if (host == null || !currentMark(mark, token, id)) return;
        host.evaluatePlayerScript(mark.script(id, toggle), raw -> {
            if (!currentMark(mark, token, id) || raw == null || "null".equals(raw)) return;
            try {
                org.json.JSONArray result = new org.json.JSONArray(raw);
                controls.setRailMark(mark, result.getBoolean(0), toggle);
                if (markNeedsReread(result.getBoolean(1), attempt)) {
                    // 仅复读，绝不重复触发写入。等待覆盖默认的 45 秒桥超时。
                    ui.postDelayed(() -> requestMark(mark, false, token, id, attempt + 1),
                            Math.min(2000, 100 << Math.min(attempt, 5)));
                }
            } catch (org.json.JSONException e) {
                android.util.Log.w("HG.Vlc", mark + " 回调格式错误", e);
            }
        });
    }

    // ── 右侧圆形封面头像：取解密后的封面 data URL，解码显示 ─────────
    //
    // 封面是 AES 加密的，原生拿不到明文；经前端 __hgFeedCoverData(id) 同步返回
    // 'data:image/jpeg;base64,...'（未就绪/失败返回 ''），这里 Base64 解码成 Bitmap
    // 显示在圆形头像里。缓存已解 Bitmap，切回同条不重复解密。失败一律纯色圆兜底。

    /** activate 某条时刷新右侧圆形封面头像。 */
    private void refreshRailCover() {
        if (!feedListMode || controls == null) return;
        final String id = pageVideoId(curPos);
        if (id == null || id.length() == 0) {
            controls.setRailCover(null);
            return;
        }
        // 缓存命中：直接显示（切回同条不重复解密）。
        android.graphics.Bitmap cached = coverCache.get(id);
        if (cached != null && !cached.isRecycled()) {
            controls.setRailCover(cached);
            return;
        }
        // 这条没有封面 URL 也试着问一次（前端解码链路自带兜底）；先显纯色圆。
        controls.setRailCover(null);
        if (coverLoading.contains(id)) return;   // 已在取，去重
        coverLoading.add(id);
        final int pos = curPos;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    android.graphics.Bitmap bmp = decodeCoverData(readCoverData(id));
                    // 未就绪（'' 解不出）：若前端说没 ready，300ms 再复读一次兜底。
                    if (bmp == null) {
                        String ready = askPageOnce("(function(){try{var f=window.__hgFeedCoverReady;"
                                + "return (typeof f==='function')?String(!!f(" + JSONObject.quote(id) + ")):'true';"
                                + "}catch(e){return 'true';}})()");
                        if (!parseBool(ready, true) && pos == curPos) {
                            try { Thread.sleep(300); } catch (InterruptedException e) { return; }
                            bmp = decodeCoverData(readCoverData(id));
                        }
                    }
                    final android.graphics.Bitmap result = bmp;
                    if (result != null) coverCache.put(id, result);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            // 回填前校验仍是同一页（防串台），且在取集合里摘除。
                            if (controls != null && pos == curPos && id.equals(pageVideoId(curPos))) {
                                controls.setRailCover(result);
                            }
                        }
                    });
                } finally {
                    ui.post(new Runnable() {
                        @Override public void run() { coverLoading.remove(id); }
                    });
                }
            }
        }).start();
    }

    /** 读取 window.__hgFeedCoverData(id)，失败时返回空字符串。 */
    private String readCoverData(String id) {
        return askPageOnce("(function(){try{var f=window.__hgFeedCoverData;"
                + "return (typeof f==='function')?(String(f(" + JSONObject.quote(id) + ")||'')):'';"
                + "}catch(e){return '';}})()");
    }

    /**
     * 把前端给的 data URL / 裸 base64 解成 Bitmap。空串/解不出返回 null（调用方兜纯色圆）。
     * 包内可见：单测可直接喂脏数据验证不崩、以及 base64 载荷截取。
     */
    static android.graphics.Bitmap decodeCoverData(String data) {
        try {
            String b64 = base64PayloadOf(data);
            if (b64 == null || b64.length() == 0) return null;
            byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            if (bytes == null || bytes.length == 0) return null;
            return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 从 'data:image/jpeg;base64,XXXX' 里截出 base64 载荷；也兼容裸 base64（无逗号前缀）。
     * 纯函数，单测钉。空/无载荷返回 null。
     */
    static String base64PayloadOf(String data) {
        if (data == null) return null;
        String s = data.trim();
        if (s.length() == 0) return null;
        int comma = s.indexOf(',');
        if (s.regionMatches(true, 0, "data:", 0, 5)) {
            // data URL：取第一个逗号之后的载荷；没有逗号视为无效。
            if (comma < 0) return null;
            return s.substring(comma + 1);
        }
        return s;   // 裸 base64
    }

    /**
     * 解析前端返回的布尔字符串：'true'/'false'（原始 true/false 也行），其余取 fallback。
     * 纯函数，单测直接钉。
     */
    static boolean parseBool(String raw, boolean fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if ("true".equalsIgnoreCase(s)) return true;
        if ("false".equalsIgnoreCase(s)) return false;
        return fallback;
    }

    static boolean markNeedsReread(boolean ready, int attempt) {
        return !ready && attempt < 27;
    }

    private long resumeOf(int pos) {
        return session.resume(pos, pos == payload.optInt("index", 0) ? startedAt : 0);
    }

    private long feedTimeOf(int pos) {
        MediaPlayer mp = playerFor(pos);
        return mp == null ? 0 : Math.max(0, mp.getTime());
    }

    private long feedDurationOf(int pos) {
        MediaPlayer mp = playerFor(pos);
        return mp == null ? 0 : mp.getLength();
    }

    private void updateEpisodeUi() {
        if (feedListMode) {
            // 刷视频：一页一条独立视频，不写「第N集」，也不写剧内集数比。
            controls.setTitle(pageTitle(curPos).length() > 0 ? pageTitle(curPos) : "播放中");
            controls.setMeta((hwDecode ? "硬解优先" : "软解") + " · " + abi()
                    + " · " + (curPos + 1) + "/" + pageCount() + " 条");
        } else {
            controls.setTitle(payload.optString("title", "播放中") + " · 第 " + pageEpisode(curPos) + " 集");
            controls.setMeta((hwDecode ? "硬解优先" : "软解") + " · " + abi()
                    + " · " + (curPos + 1) + "/" + pageCount());
        }
    }

    /**
     * feed 进度落盘的「已看完」判据。
     *
     * <p>不能只看 {@code ended}：feed 末集 {@code EndReached} 会「落盘后立刻把
     * {@code ended} 置回 false」以便自动滑下一集，于是退出/退后台时再落一次盘
     * 就会把刚写好的「已看完」覆盖成 false —— 观看历史永远记成没看完。
     * {@code sawEnd} 会在本次会话里一直留着这个事实（换集时才在 onNewIntent 清），
     * 所以取「或」。口径与 {@link #persist(boolean)} 一致。
     *
     * <p>包内可见、纯函数：input→output 完全由参数决定，单测直接钉住。
     */
    static boolean feedFinished(boolean ended, boolean sawEnd) {
        return ended || sawEnd;
    }

    /**
     * 进度落盘的「来源形态」字符串。
     *
     * <p>{@link #persist(boolean)}（单集）与 {@link #persistFeedProgress()}（feed）
     * 共用同一个 prefs key {@code "last"}，前端 {@code checkNativeReturn} 靠这个
     * 字段区分「这一场是单集还是整部剧的某集」，避免拿 feed 的 episode 去续单集。
     *
     * <p>包内可见、纯函数：两侧落盘都调它，单测直接钉住取值。
     */
    static String progressMode(boolean feedMode) {
        return progressMode(feedMode, false);
    }

    /**
     * 进度落盘「来源形态」三态：{@code single} / {@code feed}（同剧多集）/ {@code feedList}（刷视频）。
     *
     * <p>{@link #persist(boolean)}（单集）与 {@link #persistFeedProgress()}（pager）共用
     * prefs key {@code "last"}，前端靠它区分来源：单集别拿 feed 的 episode 续播、
     * 刷视频（feedList）只续位置不记历史。
     */
    static String progressMode(boolean feedMode, boolean feedListMode) {
        if (!feedMode) return "single";
        return feedListMode ? "feedList" : "feed";
    }

    /** 把当前这一集的现场写进 prefs。切集和退出都会调。 */
    private void persistFeedProgress() {
        try {
            MediaPlayer mp = activeFeedPlayer;
            if (mp == null || pageOf(mp) != curPos) return;
            long position = Math.max(0, mp.getTime());
            if (position == 0 || pendingResume > 0) position = resumeOf(curPos);
            long duration = mp == null ? 0 : mp.getLength();
            JSONObject record = new JSONObject();
            String cached = session.urlOf(curPos);
            record.put("url", cached != null ? cached : payload.optString("url", ""));
            record.put("id", pageVideoId(curPos));
            record.put("episode", pageEpisode(curPos));
            record.put("title", pageTitle(curPos));
            record.put("cover", pageCover(curPos));
            record.put("source", pageSource(curPos));
            record.put("position", position);
            record.put("duration", duration);
            // finished 必须算上 sawEnd：feed 末集 EndReached 里「落盘后立刻把
            // ended 置回 false 以便自动滑下一集」，只读 ended 的话，退出/退后台
            // 再落一次盘就把「已看完」覆盖成 false —— 观看历史永远记成没看完。
            record.put("finished", feedFinished(ended, sawEnd));
            // 来源形态：本方法在 pager 形态（SERIES/FEED_LIST）被调用；feedList 刷走
            // 不应记历史，前端靠这个 mode 分派（feedList 分支只续位置、不 report）。
            record.put("mode", progressMode(feedMode, feedListMode));
            record.put("error", errorText);
            record.put("at", System.currentTimeMillis());
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LAST, record.toString()).apply();
        } catch (Throwable e) {
            // 同 persist：落盘失败必须留痕，不能静默丢进度。
            android.util.Log.d("AIIvideo", "[player] feed 进度落盘失败：" + e);
        }
    }

    private void releaseFeedPlayers() {
        ui.removeCallbacks(prewarmRunnable);
        prewarmPending = -1;
        ui.removeCallbacks(unmuteRunnable);
        awaitingFirstFrame = false;
        // 逐个释放，每个动作单独兜异常的旧写法有坑：playerA.stop() 或
        // detachViews() 只要抛一次，整个 try 就跳出去，playerB 再也不会被释放 ——
        // 表现就是「退出播放器了声音还在放」。
        releaseOne(playerA);
        releaseOne(playerB);
        // 兜底再清一次：releaseOne 已逐条 remove，这里 clear 保证不留任何旧
        // player 的钉子 —— 不然 onNewIntent 换集后 attachVout 的幂等判断
        // 拿旧条目认错 view，新画面挂不到正确的 TextureView 上。
        attachedTo.clear();
        playerA = null;
        playerB = null;
        pageA = pageB = -1;
        activeFeedPlayer = null;
        session.setWasPlaying(false);
        session.forgetPlayers();
    }

    /** 彻底关掉一个 player：先静音再停，stop 之后 VLC 还会吐几百毫秒的尾巴。 */
    private void releaseOne(MediaPlayer mp) {
        if (mp == null) return;
        events.forget(mp);
        try { mp.setVolume(0); } catch (Throwable ignored) {}
        try { mp.setEventListener(null); } catch (Throwable ignored) {}
        try { mp.stop(); } catch (Throwable ignored) {}
        try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
        // attachedTo 里这条也得跟着清：player 释放后 map 还钉着它，下次同槽位
        // 复用时 attachVout 的幂等判断（attachedTo.get(mp) == pv.texture）会对着
        // 已释放的对象认错 view。
        attachedTo.remove(mp);
        try { mp.release(); } catch (Throwable ignored) {}
    }

    private void handleFeedEvent(MediaPlayer mp, MediaPlayer.Event event) {
        final int type = event.type;
        if (type == MediaPlayer.Event.LengthChanged) {
            durationMs = mp.getLength();
            // demuxer 就绪了，把 playPage 欠下的续播点补上；这时 setTime 才不会丢。
            if (pendingResume > 0 && (durationMs <= 0 || pendingResume < durationMs)) {
                try { mp.setTime(pendingResume); } catch (Throwable ignored) {}
            }
            pendingResume = 0;
        } else if (type == MediaPlayer.Event.TimeChanged) {
            long time = mp.getTime();
            if (pendingResume == 0) session.progress(curPos, time);
            if (durationMs <= 0) durationMs = mp.getLength();
            controls.setClock(fmt(time) + " / " + (durationMs > 0 ? fmt(durationMs) : "--:--"));
            if (durationMs > 0 && !controls.seekBar.isPressed()) {
                controls.seekBar.setProgress((int) Math.min(1000, time * 1000 / durationMs));
            }
            describeFeedTrack(mp);
        } else if (type == MediaPlayer.Event.Playing) {
            PageView pv = feedAdapter != null ? feedAdapter.pageAt(curPos) : null;
            if (pv != null) pv.spin.setVisibility(View.GONE);
            // 出帧了才撤转圈。playPage 里不再提前撤，否则等 vout 的那几百毫秒
            // 是一块黑屏 —— 声音已经到了，画面还没到，看着像卡死。
            controls.setSpinnerVisible(false);
            controls.setPlayIcon(VlcControlsView.IconButton.PAUSE);
            // Playing 可能紧跟解码错误，换线次数只在装载新线路表时重置。
            describeFeedTrack(mp);
            ui.postDelayed(hideControls, HIDE_CONTROLS_MS);
        } else if (type == MediaPlayer.Event.Paused) {
            controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
            setControlsVisible(true);
        } else if (type == MediaPlayer.Event.EndReached) {
            ended = true;
            sawEnd = true;
            persistFeedProgress();
            session.finished(curPos);
            ended = false;
            // 抖音流的规矩：播完自动滑到下一条（SERIES 下一集 / FEED_LIST 下一条视频）。
            if (curPos + 1 < pageCount()) {
                pager.smoothScrollToPosition(curPos + 1);
            } else {
                // 末条：FEED_LIST 若还有下一页就先要更多；否则停在末条。
                if (feedListMode) maybeRequestMoreFeed(curPos);
                controls.setPlayIcon(VlcControlsView.IconButton.PLAY);
                setControlsVisible(true);
            }
        } else if (type == MediaPlayer.Event.Vout && event.getVoutCount() > 0) {
            // 视频输出就绪：这才是「画面能出来了」的时刻，把声音放开。
            unmute();
        } else if (type == MediaPlayer.Event.EncounteredError) {
            controls.setSpinnerVisible(false);
            tryNextAlt();
        }
    }

    /** 只在接收新 payload 时读取一次，过期后不可再次使用。 */
    private static String[] payloadAlts(JSONObject payload) {
        org.json.JSONArray raw = payload.optJSONArray("alts");
        if (raw == null || raw.length() == 0) return NO_ALTS;
        ArrayList<String> out = new ArrayList<String>();
        for (int i = 0; i < raw.length(); i++) {
            String line = raw.optString(i, "");
            if (isHttpUrl(line)) out.add(line);
        }
        return out.isEmpty() ? NO_ALTS : out.toArray(new String[0]);
    }

    private void forgetEpisode(int pos) {
        MainActivity host = MainActivity.host;
        if (host != null) host.evaluatePlayerScript("window.__hgForgetEpisode && window.__hgForgetEpisode("
                + JSONObject.quote(pageVideoId(pos)) + "," + pageEpisode(pos) + ")", ignored -> {});
    }

    /** 一轮地址用完只重新解析一次，重复地址不再重播。 */
    private void tryNextAlt() {
        MediaPlayer mp = playerFor(curPos);
        if (mp == null || mp != activeFeedPlayer || session.isResolving(curPos) || !session.hasUrl(curPos)) return;
        if (pendingResume == 0) session.progress(curPos, mp.getTime());
        events.forget(mp);
        session.clearPlayingUrl(mp);
        forgetEpisode(curPos);
        String next = session.failOver(curPos);
        if (next == null) {
            if (session.requestRefresh(curPos)) {
                resolvePage(curPos);
                return;
            }
            session.markFailed(curPos);
            if (feedListMode) {
                skipDeadFeedItem(curPos);
                reportPlayFailure("feedlist-error", "EncounteredError",
                        "视频 " + pageVideoId(curPos) + playbackFailureText());
                return;
            }
            PageView pv = feedAdapter == null ? null : feedAdapter.pageAt(curPos);
            if (pv != null) {
                pv.spin.setVisibility(View.GONE);
                pv.error.setVisibility(View.VISIBLE);
                pv.error.setText("第 " + pageEpisode(curPos) + " 集" + playbackFailureText());
            }
            // feed 模式不走 showError（每一页有自己的错误文案），所以单独报一条。
            reportPlayFailure("alts-exhausted", "EncounteredError",
                    "第 " + pageEpisode(curPos) + " 集" + playbackFailureText());
            return;
        }
        android.util.Log.i("HG.Vlc", "换线：" + pageLabel(curPos) + " → 备选 " + session.altCursor(curPos));
        playPage(curPos, next);
    }

    private void describeFeedTrack(MediaPlayer mp) {
        try {
            IMedia.VideoTrack track = mp.getCurrentVideoTrack();
            if (track == null) return;
            String codec = track.codec == null ? "" : track.codec.toUpperCase(Locale.US);
            controls.setMeta(track.width + "×" + track.height
                    + (codec.length() > 0 ? " " + codec : "")
                    + " · " + (hwDecode ? "硬解优先" : "软解")
                    + (feedListMode ? "" : " · 第 " + pageEpisode(curPos) + " 集"));
        } catch (Throwable ignored) {}
    }

    private int centeredPosition() {
        if (pagerLayout == null) return -1;
        int first = pagerLayout.findFirstVisibleItemPosition();
        int last = pagerLayout.findLastVisibleItemPosition();
        if (first < 0 || last < 0) return -1;
        int best = -1;
        long bestArea = -1;
        android.graphics.Rect rect = new android.graphics.Rect();
        for (int i = first; i <= last; i++) {
            View view = pagerLayout.findViewByPosition(i);
            if (view == null) continue;
            view.getHitRect(rect);
            long area = (long) Math.max(0, rect.height()) * Math.max(0, rect.width());
            if (area > bestArea) { bestArea = area; best = i; }
        }
        return best;
    }

    /** 一页 = 一块全屏 TextureView + 取地址时的转圈 + 出错时的一行字。 */
    private class PageView extends FrameLayout implements TextureView.SurfaceTextureListener {
        final TextureView texture;
        final ProgressBar spin;
        final TextView error;
        int pos = -1;
        boolean surfaceReady;

        PageView(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture = new TextureView(context);
            texture.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            texture.setSurfaceTextureListener(this);
            addView(texture);

            spin = new ProgressBar(context);
            LayoutParams spinParams = new LayoutParams(dp(36), dp(36), Gravity.CENTER);
            spin.setLayoutParams(spinParams);
            spin.setVisibility(View.GONE);
            addView(spin);

            error = new TextView(context);
            error.setTextColor(0xFFE9E9EC);
            error.setTextSize(13f);
            error.setGravity(Gravity.CENTER);
            error.setPadding(dp(24), dp(24), dp(24), dp(24));
            error.setVisibility(View.GONE);
            addView(error, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER));
        }

        @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
            surfaceReady = true;
            if (destroyed || pos != curPos || feedAdapter == null || feedAdapter.pageAt(pos) != this) return;
            if (activeFeedPlayer == null && playerA != null) activate(pos);
            else attachVout(pos, true);
        }

        @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
            // 旋转时只 updateVideoSurfaces 不够 —— SurfaceTexture 的缓冲还停在
            // 旧尺寸，画面就按旧几何塞在新屏的左上角。强制拆掉重挂一次，
            // 延迟一拍等布局落定。
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (pos != curPos) return;
                    MediaPlayer mp = playerFor(pos);
                    if (mp == null) return;
                    try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
                    attachVout(pos);
                }
            }, 160);
        }

        @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
            surfaceReady = false;
            MediaPlayer mp = playerFor(pos);
            if (mp != null) {
                try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
                attachedTo.remove(mp);
            }
            return true;
        }

        @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {}
    }

    private class FeedAdapter extends RecyclerView.Adapter<FeedViewHolder> {
        final Map<Integer, PageView> live = new HashMap<Integer, PageView>();

        @Override public FeedViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new FeedViewHolder(new PageView(parent.getContext()));
        }

        @Override public void onBindViewHolder(FeedViewHolder holder, int position) {
            PageView pv = holder.page;
            pv.pos = position;
            pv.spin.setVisibility(View.GONE);
            pv.error.setVisibility(View.GONE);
            pv.texture.setSurfaceTextureListener(pv);
            // 复用的 View 上 SurfaceTexture 已经存在，setSurfaceTextureListener
            // 不会再回调 onSurfaceTextureAvailable。不在这儿补一手的话
            // surfaceReady 永远是 false，attachVout 次次跳过 —— 黑屏。
            pv.surfaceReady = pv.texture.isAvailable();
            live.put(position, pv);
            if (pv.surfaceReady && position == curPos && playerFor(position) != null) {
                attachVout(position, true);
            }
        }

        @Override public void onViewRecycled(FeedViewHolder holder) {
            int pos = holder.page.pos;
            live.remove(pos);
            MediaPlayer mp = playerFor(pos);
            if (mp != null) {
                try { mp.getVLCVout().detachViews(); } catch (Throwable ignored) {}
            }
            holder.page.surfaceReady = false;
        }

        @Override public int getItemCount() { return pageCount(); }

        PageView pageAt(int pos) {
            PageView pv = live.get(pos);
            if (pv != null && pv.pos == pos) return pv;
            // findViewByPosition 兜底：live 表可能被回收时序打乱
            View view = pagerLayout == null ? null : pagerLayout.findViewByPosition(pos);
            return view instanceof PageView ? (PageView) view : null;
        }
    }

    private static class FeedViewHolder extends RecyclerView.ViewHolder {
        final PageView page;
        FeedViewHolder(PageView page) {
            super(page);
            this.page = page;
        }
    }

}
