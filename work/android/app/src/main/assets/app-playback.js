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

window.__hgNativeEpisode = (id, ep) => window.HGOffline?.local(id, ep) || window.HGFeedEpisodes.pollEpisode(api, id, ep, error => {
  trackPlayResolveError('resolve', error?.name || 'error', error?.message || String(error));
});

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
//   原生校验 listToken，页面按会话区分使用相同 listToken 的两次续刷。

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
  const resources = state.feedResources;
  // listToken 对不上 = 已经不是这次会话了（换过列表/退出过），丢弃。
  if (!context || !resources || resources.loading || String(context.listToken) !== String(listToken)) return;
  if (!context.hasMore || context.nextPage == null) {
    // 没有更多了：明确告诉原生 hasMore=false，让它停止再触发。
    if (typeof window.__hgNativeFeedAppend === 'function') {
      window.__hgNativeFeedAppend(String(listToken), '[]', false);
    }
    return;
  }
  resources.loading = true;
  fetchFeedNextPage(context).then(({ raw, nextPage }) => {
    if (state.feedResources !== resources) return;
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
    resources.loading = false;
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

// 原生同步读取头像。加载中用 null 占位，失败记空串，旧会话的回包只接触旧表。
function warmFeedCover(id) {
  const covers = state.feedResources?.covers;
  const key = String(id);
  if (!covers || covers.has(key)) return;
  const url = state.feedContext.items.find(item => String(item.id) === key)?.cover;
  if (!url) { covers.set(key, ''); return; }
  covers.set(key, null);
  const request = typeof cover !== 'undefined' && cover?.get ? cover.get(url) : api('cover', { url });
  request.then(data => covers.set(key, /^data:image\//i.test(data) ? String(data) : ''))
    .catch(() => covers.set(key, ''));
}

window.__hgFeedCoverData = id => {
  warmFeedCover(id);
  return state.feedResources?.covers.get(String(id)) || '';
};
window.__hgFeedCoverReady = id => state.feedResources?.covers.get(String(id)) != null;

// 预热：起点及后若干条的封面（与 __hgFeedWarmLikes 同一起点节奏）。
window.__hgFeedWarmCovers = function (items, startIndex) {
  const list = asArray(items);
  const start = Math.max(0, Number(startIndex) || 0);
  const end = Math.min(list.length, start + 6);
  for (let i = start; i < end; i += 1) {
    if (list[i] && list[i].id != null) warmFeedCover(list[i].id);
  }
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
