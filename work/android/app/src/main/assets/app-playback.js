'use strict';

// 播放器那几条要原生帮忙的指令（亮度 / 清晰度）。和 sourceCommand 同一个套路：
// 控制面独立 action，前缀由 Java 侧补，这里只传裸指令。
async function playerCommand(command) {
  const reply = await bridgeCall('player', { id: command });
  const result = typeof reply === 'string' ? JSON.parse(reply) : reply;
  if (result && result.ok === false) throw new Error(result.error || '播放指令失败');
  return result || {};
}

// ── 播放器设置 ────────────────────────────────────────────────────────
// 两条播放路径：WebView 里的 <video>（默认）和原生 libVLC（1.0.18 起）。
//
// 为什么需要第二条：<video> 用哪个解码器由系统 WebView 决定，页面上没有任何
// 旋钮。于是同一部片在 A 机上能放、B 机上 MediaError 4（SRC_NOT_SUPPORTED）——
// 差别只有那台设备有没有这个硬解、WebView 版本里带没带这个解码器，而软件解码
// 这条路在 WebView 里根本不存在。走内置播放器之后解码链在 App 里，和设备硬解、
// WebView 版本都脱钩。
const PLAYER_PREF_KEY = 'hgpref:player';
// 2026-10-17 起只用内置播放器（libVLC）。core 和 autoFallback 两个开关
// 留着是为了兼容老设备上存过的偏好键，逻辑上已经不起作用 —— 播放一律走原生。
const PLAYER_DEFAULTS = { core: 'native', decode: 'auto', cache: 1500, autoFallback: false };

function playerPrefs() {
  let saved = {};
  try { saved = JSON.parse(localStorage.getItem(PLAYER_PREF_KEY) || '{}') || {}; } catch (error) {}
  const prefs = { ...PLAYER_DEFAULTS, ...saved };
  prefs.core = 'native';
  if (prefs.decode !== 'sw') prefs.decode = 'auto';
  prefs.cache = [800, 1500, 3000].includes(Number(prefs.cache)) ? Number(prefs.cache) : 1500;
  prefs.autoFallback = false;
  return prefs;
}

function savePlayerPrefs(patch) {
  const next = { ...playerPrefs(), ...patch };
  try { localStorage.setItem(PLAYER_PREF_KEY, JSON.stringify(next)); } catch (error) {}
  return next;
}

// ── 刷视频模式：全局开关（纯前端表现层偏好，存 localStorage）──────────────
// 开关关闭时浏览与点击维持现状（点开 = 进详情 / 单集·整剧连播）；开启时点列表卡片
// 走抖音式全屏竖滑（拉起原生 FEED_LIST）。设置页 UI 由 T3 挂在 setup/壳 里，通过
// 这两个函数读写；列表点击分支（本文件）也读 feedModeEnabled()。
const FEED_MODE_KEY = 'hgpref:feedMode';
function feedModeEnabled() {
  try { return localStorage.getItem(FEED_MODE_KEY) === '1'; } catch (error) { return false; }
}
function setFeedModeEnabled(on) {
  try { localStorage.setItem(FEED_MODE_KEY, on ? '1' : '0'); } catch (error) {}
  // 立即让当前浏览页/设置页按新值重画（T3 若监听此事件就能即时回退）。
  if (typeof window.hgFeedModeChanged === 'function') {
    try { window.hgFeedModeChanged(Boolean(on)); } catch (ignored) {}
  }
}

/**
 * 从「当前浏览页」进入刷视频：用 app-feed.js 的 buildFeedContext 组上下文，
 * 再交给 feed-player 拉起原生。startIndex 是被点卡片在 feedList 里的位置
 * （按映射后的 id 定位；映射过滤后可能前移/去重，不能直接用 DOM 序号）。
 *
 * @param kind  'home' | 'category' | 'listing' | 'search'
 * @param cardId 被点卡片的 id（用来在映射后的 feedList 里定位起点）
 */
function openFeedFrom(kind, cardId) {
  if (!window.HGFeed || typeof window.HGFeed.buildFeedContext !== 'function') {
    toast('刷视频模式暂不可用', true);
    return;
  }
  const context = window.HGFeed.buildFeedContext(kind, state);
  if (!context.items.length) { toast('这一类里没有可刷的视频', true); return; }
  let index = 0;
  if (cardId != null) {
    const at = context.items.findIndex(entry => String(entry.id) === String(cardId));
    if (at >= 0) index = at;
  }
  state.feedReturnContext = null;   // 全新进入，清掉上一次的返回上下文
  feedPlayer.openFeedList(context, index);
}

/**
 * 由「详情返回快照」（app-route.js takeFeedReturnContext 的产物）重建 feed 上下文并
 * 重新拉起竖滑，滑到原位。快照是 slim 版：items 是 [{id,cover,title,source}]，
 * 外加 listToken/kind/hasMore/nextPage/query/slug/label/pageKind/categoryId/feedIndex。
 * 这些正好够 openFeedList 组 payload 与后续续页；listToken 沿用原会话，避免续页乱。
 *
 * @return true 表示已重拉续刷；false 表示没有可用的快照。
 */
function resumeFeedFromSaved(saved) {
  if (!saved || !Array.isArray(saved.items) || !saved.items.length) return false;
  const context = {
    kind: String(saved.kind || ''),
    items: saved.items.map(entry => ({
      id: String(entry.id || ''),
      cover: String(entry.cover || ''),
      title: String(entry.title || ''),
      source: String(entry.source || '')
    })),
    listToken: String(saved.listToken || ''),
    hasMore: Boolean(saved.hasMore),
    nextPage: saved.nextPage == null ? null : Number(saved.nextPage)
  };
  // 续页请求要带的来源参数原样带上（category 用 id，listing 用 pageKind/slug/label，search 用 query）。
  if (saved.query) context.query = saved.query;
  if (saved.slug) context.slug = saved.slug;
  if (saved.label) context.label = saved.label;
  if (saved.pageKind) context.pageKind = saved.pageKind;
  if (saved.categoryId != null) context.id = saved.categoryId;
  const index = Math.max(0, Math.min(Number(saved.feedIndex) || 0, context.items.length - 1));
  feedPlayer.openFeedList(context, index);
  return true;
}


// 内置播放器到底能不能用（APK 只带了 arm64-v8a）。问一次缓存一页。
// 这个探测会真的去加载 so —— 45MB 的映射，别反复调。
function nativePlayerInfo() {
  if (state.nativeInfo) return Promise.resolve(state.nativeInfo);
  return playerCommand('capability')
    .then(info => { state.nativeInfo = info || { native: false, abi: '' }; return state.nativeInfo; })
    .catch(() => { state.nativeInfo = { native: false, abi: '' }; return state.nativeInfo; });
}

// 内置播放器（VlcPlayerActivity）按需向页面要播放地址的口子。
// 同步返回 { url, alts }。地址仍在获取时返回空串。
//
// 两条硬约束：
//   1) 必须是**同步**函数。原生用的是 evaluateJavascript，它不等 Promise ——
//      返回 Promise 的话那边收到的是字符串 "{}"，等于永远拿不到地址。
//   2) 结果要落在 window.__hgNativeEps 这个表里（外加 localStorage 缓存）。
//      原生每 0.8 秒问一次，靠这张表把「正在解」和「解出来了」区分开。
window.__hgNativeEps = window.__hgNativeEps || {};
window.__hgNativeEpsBusy = window.__hgNativeEpsBusy || {};
// 解析失败的负缓存（key → 失败时刻）。原生每 0.8 秒轮询一次 __hgNativeEpisode，
// 失败不记的话一个坏源会在播放页开着期间被全量重解析（桥 + spider + 网络）到天荒地老。
window.__hgNativeEpsFailed = window.__hgNativeEpsFailed || {};

/** epurl 落盘缓存的有效期：签名地址按 8 分钟算，过期就重新解析。 */
const EPURL_TTL_MS = 8 * 60 * 1000;
/** 解析失败后的冷却期：期内 __hgNativeEpisode 不再触发新的解析。 */
const RESOLVE_FAIL_TTL_MS = 45000;

function hgNativeEpKey(id, ep) { return window.HGFeedPlayer.episodeKey(id, ep); }

// 播放地址解析失败按阶段、类型和消息去重，每次会话最多写 10 条本地日志。
const PLAY_RESOLVE_SEEN = new Set();
function trackPlayResolveError(stage, code, message) {
  try {
    const text = String(message == null ? '' : message);
    const key = stage + '|' + code + '|' + text.slice(0, 80);
    if (PLAY_RESOLVE_SEEN.has(key) || PLAY_RESOLVE_SEEN.size >= 10) return;
    PLAY_RESOLVE_SEEN.add(key);
    track('play', 'play_error', {
      stage: stage,
      code: code || 'error',
      msg: text.slice(0, 200),
      mode: 'single'
    });
  } catch (ignored) {}
}

function hgNativeResolve(id, ep) {
  const key = hgNativeEpKey(id, ep);
  if (window.__hgNativeEpsBusy[key]) return;   // 已经在解了，别重复打接口
  if (Date.now() - (Number(window.__hgNativeEpsFailed[key]) || 0) < RESOLVE_FAIL_TTL_MS) return;   // 刚失败过，冷却期内不再打接口
  window.__hgNativeEpsBusy[key] = true;
  api('episode', { id, episode: ep }).then(info => {
    let url = info.source || info.url || '';
    const resolveWasm = url.indexOf('agedm-wasm:') === 0 && window.HG_AGEDM_PLAY
      ? (Array.isArray(info.lines) && info.lines.length
          ? window.HG_AGEDM_PLAY.resolveAny(info.lines, () => {})
          : window.HG_AGEDM_PLAY.resolve(url.slice('agedm-wasm:'.length), () => {}))
      : Promise.resolve(url);
    return Promise.resolve(resolveWasm).then(resolved => {
      if (!/^https?:\/\//i.test(resolved)) {
        // 解析出来是空串或者不是 http(s)：以前这里静默 return，用户看到的是
        // 一个永远转圈的播放页，后台一条痕迹都没有。记一笔负缓存，别让 0.8 秒
        // 的轮询把这条失败路径变成全量重解析的循环。
        window.__hgNativeEpsFailed[key] = Date.now();
        trackPlayResolveError('resolve', 'empty-url',
          '解析结果不是 http(s) 地址：' + String(resolved == null ? '' : resolved).slice(0, 60));
        return;
      }
      const result = { url: resolved, alts: window.HGFeedPlayer.episodeAlternates(resolved, info.lines) };
      const now = Date.now();
      window.__hgNativeEps[key] = { ...result, at: now };
      delete window.__hgNativeEpsFailed[key];   // 成功了就解除冷却
      try {
        const all = JSON.parse(localStorage.getItem('hgpref:epurl') || '{}');
        all[key] = window.__hgNativeEps[key];
        // 这份表只增不删会无限膨胀（读取处虽有 TTL 但从不清理），写一次顺手清一遍。
        Object.keys(all).forEach(stale => {
          if (now - ((all[stale] && all[stale].at) || 0) >= EPURL_TTL_MS) delete all[stale];
        });
        localStorage.setItem('hgpref:epurl', JSON.stringify(all));
      } catch (error) {}
    });
  }).catch(error => {
    window.__hgNativeEpsFailed[key] = Date.now();
    trackPlayResolveError('resolve', (error && error.name) || 'error',
      (error && error.message) || String(error));
  }).then(() => { delete window.__hgNativeEpsBusy[key]; });
}

window.__hgNativeEpisode = (id, ep) => {
  const key = hgNativeEpKey(id, ep);
  let hit = window.__hgNativeEps[key];
  if (hit && Date.now() - (hit.at || 0) < EPURL_TTL_MS) return { url: hit.url, alts: hit.alts };
  delete window.__hgNativeEps[key];
  try {
    hit = JSON.parse(localStorage.getItem('hgpref:epurl') || '{}')[key];
    // 旧缓存可能只有主地址，重新查询一次才能恢复备用线路。
    if (hit && hit.url && Array.isArray(hit.alts) && Date.now() - (hit.at || 0) < EPURL_TTL_MS) {
      const alts = window.HGFeedPlayer.episodeAlternates(hit.url, hit.alts.map(url => ({ url })));
      window.__hgNativeEps[key] = { url: hit.url, alts, at: hit.at };
      return { url: hit.url, alts };
    }
  } catch (error) {}
  hgNativeResolve(id, ep);
  return '';
};

// 播放器模块（feed-player.js）从这里取设置和两条桥指令。挂 window 而不是加参数，
// 是因为那块代码已经有一份 deps 列表，再加三个字段要动整个 create() 的签名。
window.HG_PLAYER = {
  prefs: playerPrefs,
  save: savePlayerPrefs,
  command: playerCommand,
  info: nativePlayerInfo,
  last: () => playerCommand('last').catch(() => null)
};

// ── 刷视频模式：原生 → 前端 的钩子（契约 H-2 / H-4）──────────────────────
// 原生反射调用这几个 window 函数（evaluateJavascript，同 hgResume 模式）。
// 前端负责「拉页 → 交回原生」「进详情」；真正的 append/newItemRangeInserted 由原生做。
//
// H-2 续页：原生滑近尾且 hasMore 时调 __hgNativeFeedMore(listToken, fromIndex)。
//   前端按 listToken 找到当前 feedContext，拉下一页 → appendFeedItems 追加（去重）
//   → 调 __hgNativeFeedAppend(listToken, itemsJson, hasMore) 把增量交回原生。
//   原生校验 listToken 仍一致才 append（防串台）。同一 listToken 的续页请求做去重，
//   避免原生反复触发时并发拉同一页。
const feedMoreInflight = new Set();

// 拉下一页原始 items[]（按来源调对应 api）。返回 { raw, nextPage }。
async function fetchFeedNextPage(context) {
  if (!context || context.nextPage == null) return { raw: [], nextPage: null };
  const page = context.nextPage;
  if (context.kind === 'category') {
    const fresh = await api('category', { id: context.id, page });
    return { raw: asArray(fresh && fresh.items), nextPage: fresh ? fresh.nextPage : null };
  }
  if (context.kind === 'listing') {
    const fresh = await api(context.pageKind, { page, slug: context.slug, label: context.label });
    return { raw: asArray(fresh && fresh.items), nextPage: fresh ? fresh.nextPage : null };
  }
  if (context.kind === 'search') {
    const fresh = await api('search', { query: context.query, page });
    return { raw: asArray(fresh && fresh.items), nextPage: fresh ? fresh.nextPage : null };
  }
  return { raw: [], nextPage: null };
}

window.__hgNativeFeedMore = (listToken, fromIndex) => {
  const context = state.feedContext;
  // listToken 对不上 = 已经不是这次会话了（换过列表/退出过），丢弃。
  if (!context || String(context.listToken) !== String(listToken)) return;
  if (!context.hasMore || context.nextPage == null) {
    // 没有更多了：明确告诉原生 hasMore=false，让它停止再触发。
    if (typeof window.__hgNativeFeedAppend === 'function') {
      window.__hgNativeFeedAppend(String(listToken), '[]', false);
    }
    return;
  }
  const guard = String(listToken) + ':' + context.nextPage;
  if (feedMoreInflight.has(guard)) return;   // 同一页已在拉，别并发重复
  feedMoreInflight.add(guard);
  fetchFeedNextPage(context).then(({ raw, nextPage }) => {
    // 回包期间会话可能已被替换 —— 再核一次 listToken。
    if (!state.feedContext || String(state.feedContext.listToken) !== String(listToken)) return;
    const added = window.HGFeed.appendFeedItems(context, raw, nextPage);
    const itemsJson = JSON.stringify(added);
    if (typeof window.__hgNativeFeedAppend === 'function') {
      window.__hgNativeFeedAppend(String(listToken), itemsJson, Boolean(context.hasMore));
    } else {
      console.log('[feed] 原生未提供 __hgNativeFeedAppend，续页增量未送达：' + added.length + ' 条');
    }
  }).catch(error => {
    console.log('[feed] 续页失败：' + (error && error.message ? error.message : error));
  }).then(() => {
    feedMoreInflight.delete(guard);
  });
};

// H-2 交回口：前端把续页增量写进 window.__hgNativeFeedQueue[listToken]，原生
// （VlcPlayerActivity.maybeRequestMoreFeed）轮询读这个队列（读后 delete 并自解析），
// 拿到 {items:[...], hasMore:bool} 才 append。**必须由前端实现并写队列** —— 原生
// 不注入本函数，只读队列；写成空占位会让原生永远轮询读不到 → 滑到底不续页。
// items 是【新增条目数组】，hasMore 是布尔；写对象（不是字符串），原生自己 JSON.stringify。
window.__hgNativeFeedAppend = function (listToken, itemsJson, hasMore) {
  try {
    var items = JSON.parse(itemsJson || '[]');
    window.__hgNativeFeedQueue = window.__hgNativeFeedQueue || {};
    window.__hgNativeFeedQueue[String(listToken)] = { items: items, hasMore: !!hasMore };
  } catch (e) {
    window.__hgNativeFeedQueue = window.__hgNativeFeedQueue || {};
    window.__hgNativeFeedQueue[String(listToken)] = { items: [], hasMore: false };
  }
};

// ── 迭代2-C：原生圆形封面头像的解密数据钩子（与 rev-m2m3 约定，同步返回字符串）──
// 原生 askPageOnce 同步取值，所以 __hgFeedCoverData(id) **必须同步返回字符串**：
//   已就绪 → 'data:image/...;base64,...'；未就绪/无封面/解密失败 → ''（原生兜纯色圆）。
// 解密是异步（cover.get(url) → api('cover') → Java 解密），故用缓存：
//   window.__hgFeedCoverCache[id] = 'data:...' | ''（只存有效 data: 串）
//   window.__hgFeedCoverReadySet[id] = true（该 id 已解过一次，命中即用）
// 拉起竖滑时后台预热起点+后几条，尽量让原生首次 activate 即命中。
window.__hgFeedCoverCache = window.__hgFeedCoverCache || {};    // id → dataStr
window.__hgFeedCoverReadySet = window.__hgFeedCoverReadySet || {}; // id → 是否已解过

// 从 feedContext 取某 id 的封面 url（找不到返回 ''）。
function feedCoverUrlOf(id) {
  const list = state.feedContext && Array.isArray(state.feedContext.items) ? state.feedContext.items : [];
  const item = list.find(entry => String(entry.id) === String(id));
  return item ? String(item.cover || '') : '';
}

// 后台解一条封面写缓存。返回 Promise（调用方可不 await）。
function warmFeedCover(id) {
  const key = String(id);
  if (window.__hgFeedCoverReadySet[key]) return Promise.resolve(window.__hgFeedCoverCache[key] || '');
  const url = feedCoverUrlOf(key);
  if (!url) { window.__hgFeedCoverReadySet[key] = true; window.__hgFeedCoverCache[key] = ''; return Promise.resolve(''); }
  // 复用 cover.js 的解密实例：内部 api('cover',{url}) → Java 解密 → data:；带去重与重试。
  const p = (typeof cover !== 'undefined' && cover && typeof cover.get === 'function')
    ? cover.get(url)
    : api('cover', { url });
  return p.then(data => {
    const text = String(data || '');
    // 只认 data: 开头的（Java 解密成功产物）；兜底原址 http(s) 原生解不了，当未就绪存 ''。
    const ok = /^data:image\//i.test(text) ? text : '';
    window.__hgFeedCoverCache[key] = ok;
    window.__hgFeedCoverReadySet[key] = true;
    return ok;
  }).catch(() => {
    window.__hgFeedCoverCache[key] = '';
    window.__hgFeedCoverReadySet[key] = true;   // 失败也算解过一次，别每次 activate 都重解
    return '';
  });
}

// 预热：起点及后若干条的封面（与 __hgFeedWarmLikes 同一起点节奏）。
window.__hgFeedWarmCovers = function (items, startIndex) {
  const list = asArray(items);
  const start = Math.max(0, Number(startIndex) || 0);
  const end = Math.min(list.length, start + 6);
  for (let i = start; i < end; i += 1) {
    if (list[i] && list[i].id != null) warmFeedCover(list[i].id);
  }
};

// 原生进入某条时同步取封面 data；未就绪返回 '' 并后台补解（下次复读命中）。
window.__hgFeedCoverData = function (id) {
  const key = String(id);
  if (window.__hgFeedCoverReadySet[key]) return String(window.__hgFeedCoverCache[key] || '');
  warmFeedCover(key);                                  // 补解，不阻塞本次同步返回
  return String(window.__hgFeedCoverCache[key] || ''); // 未就绪 → ''
};

// 该 id 封面缓存是否已就绪：'true'/'false' 字符串（原生据此决定是否 300ms 复读）。
window.__hgFeedCoverReady = function (id) {
  return Boolean(window.__hgFeedCoverReadySet[String(id)]);
};

// H-4 进详情：原生调 hgFeedOpenDetail(id)。前端进详情，并记下来源上下文以便返回续刷。
window.hgFeedOpenDetail = (id) => {
  const context = state.feedContext;
  // 把起点 index 对齐到被点开的那条（原生可能滑到了别的条才点头像），
  // rememberFeedReturnContext 读的是 state.feedIndex，返回续刷就回到这一条。
  if (context && Array.isArray(context.items)) {
    const at = context.items.findIndex(entry => String(entry.id) === String(id));
    if (at >= 0) state.feedIndex = at;
  }
  // 落盘记「从竖滑进的详情」：app-route.js 的 rememberFeedReturnContext 会写
  // state.feedReturnContext（完整快照）到 localStorage，抗 Activity/进程回收。
  // 返回时 hgBack 的 detail 分支调 takeFeedReturnContext() 取回并续刷。
  if (typeof rememberFeedReturnContext === 'function') rememberFeedReturnContext(id);
  // 进详情会离开竖滑（原生保活或退出），先把 feed 态收干净再进详情。
  feedPlayer.cleanup();
  goDetail(id);
};
