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
  const target = cardId == null ? null : String(cardId).trim();
  if (target === '') { toast('这部作品缺少编号', true); return; }
  const context = window.HGFeed.buildFeedContext(kind, state);
  window.HGFeedPrefs?.prepare(context, target);
  const index = target == null ? 0 : context.items.findIndex(entry => entry.id === target);
  clearFeedReturnContext();
  if (index < 0) { goDetail(target); return; }
  if (!context.items.length) { toast('这一类里没有可刷的视频', true); return; }
  context.origin = captureScreen();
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
  const index = saved.feedIndex;
  if (!Number.isInteger(index) || saved.items[index]?.id !== saved.id) return false;
  const context = {
    kind: String(saved.kind || ''),
    origin: saved.origin,
    position: saved.position,
    paused: saved.paused,
    hidden: saved.hidden,
    replayAfter: saved.replayAfter,
    items: saved.items.map(entry => ({
      id: String(entry.id || ''),
      cover: String(entry.cover || ''),
      title: String(entry.title || ''),
      episodeCount: Number(entry.episodeCount) || 0,
      feedPage: entry.feedPage,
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
// H-2 续页。一次打开独享 generation，详情返回仍可沿用 listToken。
async function fetchFeedNextPage(context, page = context.nextPage) {
  let fresh;
  if (context.kind === 'category') {
    fresh = await api('category', { id: context.id, page });
  } else if (context.kind === 'listing') {
    fresh = await api(context.pageKind, { page, slug: context.slug, label: context.label });
  } else if (context.kind === 'search') {
    fresh = await api('search', { query: context.query, page });
  } else return { raw: [], nextPage: null };
  if (!Array.isArray(fresh?.items)) throw new Error('续页缺少列表');
  const next = Number(fresh.nextPage);
  return { raw: fresh.items, nextPage: Number.isInteger(next) && next > page && next <= 2147483647 ? next : null };
}

function currentFeedRequest(request) {
  return request && state.route === 'feed' && state.feedResources?.more === request && state.feedContext === request.context
    && state.feedResources.generation === request.generation && request.context.listToken === request.listToken
    && request.source === window.HG_SOURCE_KEY && request.scope === window.HG_CACHE_SCOPE;
}

function sameFeedRequest(request, listToken, fromIndex, generation, requestId, page) {
  return currentFeedRequest(request) && request.listToken === listToken && request.fromIndex === fromIndex
    && request.generation === generation && request.requestId === requestId && request.page === page;
}

async function prepareFeedPage(request) {
  const { context } = request;
  // 只在副本上去重和跳页。未确认就离开时，详情快照仍能从原页续刷。
  const draft = { ...context, items: context.items.slice() };
  try {
    for (let attempt = 0; draft.hasMore && attempt < 3; attempt++) {
      const { raw, nextPage } = await fetchFeedNextPage(draft);
      if (!currentFeedRequest(request)) return;
      const added = window.HGFeed.appendFeedItems(draft, raw, nextPage);
      if (added.length) {
        window.__hgNativeFeedAppend(request.listToken, added, draft.hasMore, request, draft.nextPage);
        return;
      }
    }
    window.__hgNativeFeedAppend(request.listToken, [], false, request, null);
  } catch (error) {
    if (currentFeedRequest(request)) window.__hgNativeFeedAppend(request.listToken, [], true, request, request.page, true);
  }
}

// 同一请求兼作轮询。空串仅表示在途，null 表示请求身份已失效。
window.__hgNativeFeedMore = (listToken, fromIndex, generation, requestId, page) => {
  const context = state.feedContext, resources = state.feedResources;
  if (!context || !resources || context.listToken !== listToken || state.route !== 'feed') return null;
  const previous = resources.more;
  // 旧两参入口也走同一次准备，不能覆盖尚未确认的应答。
  const legacy = generation === undefined && requestId === undefined && page === undefined;
  if (legacy) {
    generation = resources.generation;
    const retry = previous?.confirmed || previous?.reply?.status === 'failed';
    requestId = previous ? previous.requestId + (retry ? 1 : 0) : 1;
    page = context.nextPage;
  }
  if (sameFeedRequest(previous, listToken, fromIndex, generation, requestId, page)) return previous.reply || '';
  if ((previous && !currentFeedRequest(previous)) || (context.items[0]?.source && context.items[0].source !== window.HG_SOURCE_KEY)
      || generation !== resources.generation || fromIndex !== context.items.length || page !== context.nextPage
      || requestId !== (previous ? previous.requestId + 1 : 1) || !Number.isInteger(page) || page < 1
      || (previous && !previous.confirmed && previous.reply?.status !== 'failed')) return null;
  const request = resources.more = { context, listToken, fromIndex, generation, requestId, page, legacy,
    source: window.HG_SOURCE_KEY, scope: window.HG_CACHE_SCOPE };
  resources.loading = true;
  if (window.__hgNativeFeedQueue) delete window.__hgNativeFeedQueue[listToken];
  prepareFeedPage(request);
  return request.reply || '';
};

window.__hgNativeFeedAppend = function (listToken, items, hasMore, request, nextPage, failed = false) {
  if (!request && state.feedResources?.more?.legacy) request = state.feedResources.more;
  if (!currentFeedRequest(request) || request.listToken !== listToken || request.reply) return;
  if (typeof items === 'string') {
    try { items = JSON.parse(items); } catch (error) { items = null; }
    if (!Array.isArray(items) || (hasMore && !(nextPage > request.page))) {
      items = [];
      failed = true;
    }
  }
  const { generation, requestId, fromIndex, page } = request;
  const status = failed ? 'failed' : items.length ? 'added' : 'end';
  request.reply = { listToken, generation, requestId, fromIndex, page, status, items, hasMore, nextPage };
  state.feedResources.loading = false;
  window.__hgNativeFeedQueue = window.__hgNativeFeedQueue || Object.create(null);
  window.__hgNativeFeedQueue[listToken] = request.reply;
};

// 保留最后一次应答到下一请求，确认或其返回值丢失时均可原样重发。
window.__hgNativeFeedAck = (listToken, fromIndex, generation, requestId, page) => {
  const request = state.feedResources?.more;
  if (!sameFeedRequest(request, listToken, fromIndex, generation, requestId, page)) return false;
  const { context, reply } = request;
  if (!reply || reply.status === 'failed') return false;
  if (!request.confirmed) {
    if (context.items.length !== fromIndex || context.nextPage !== page) return false;
    context.items = context.items.concat(reply.items);
    delete context.replayAfter;
    context.nextPage = reply.nextPage;
    context.hasMore = reply.hasMore;
    request.confirmed = true;
    delete window.__hgNativeFeedQueue[listToken];
  }
  return true;
};

// 使用请求自身作占位。被淘汰、被重新请求或退出会话后的回包均不再插入。
function warmFeedCover(id) {
  const covers = state.feedResources?.covers;
  const key = String(id);
  if (!covers) return;
  if (covers.has(key)) {
    const value = covers.get(key);
    covers.delete(key);
    covers.set(key, value);
    return;
  }
  const capacity = window.HGFeedPrefs?.dataSaver() ? 3 : 12;
  while (covers.size >= capacity) covers.delete(covers.keys().next().value);
  const url = state.feedContext.items.find(item => String(item.id) === key)?.cover;
  if (!url) { covers.set(key, ''); return; }
  const request = typeof cover !== 'undefined' && cover?.get ? cover.get(url) : api('cover', { url });
  covers.set(key, request);
  const finish = data => {
    if (state.feedResources?.covers !== covers || covers.get(key) !== request) return;
    covers.set(key, /^data:image\//i.test(data) && data.length <= 1024 * 1024 ? String(data) : '');
  };
  request.then(finish, () => finish(''));
}

window.__hgFeedCoverData = id => {
  warmFeedCover(id);
  const result = state.feedResources?.covers.get(String(id));
  return typeof result === 'string' ? result : '';
};
window.__hgFeedCoverReady = id => typeof state.feedResources?.covers.get(String(id)) === 'string';

// 预热：起点及后若干条的封面（与 __hgFeedWarmLikes 同一起点节奏）。
window.__hgFeedWarmCovers = function (items, startIndex) {
  const list = asArray(items);
  const start = Math.max(0, Number(startIndex) || 0);
  const end = Math.min(list.length, start + (window.HGFeedPrefs?.dataSaver() ? 1 : 2));
  for (let i = start; i < end; i += 1) {
    if (list[i] && list[i].id != null) warmFeedCover(list[i].id);
  }
};

window.__hgFeedHidden = (generation, ids) => {
  if (!state.feedContext || state.feedResources?.generation !== generation || !Array.isArray(ids)) return false;
  state.feedContext.hidden = ids.map(String);
  return true;
};

window.hgFeedOpenDetail = (id, episode = 1, position = 0, paused = false, generation) => {
  const context = state.feedContext;
  if (generation !== undefined && generation !== state.feedResources?.generation) return false;
  if (!context || state.route !== 'feed' || episode !== 1) return false;
  const at = context.items.findIndex(entry => entry.id === String(id));
  if (at < 0) return false;
  state.feedIndex = at;
  rememberFeedReturnContext(id, episode, position, paused);
  feedPlayer.cleanup();
  if (context.origin) restoreScreen(context.origin);
  goDetail(id);
  return true;
};
