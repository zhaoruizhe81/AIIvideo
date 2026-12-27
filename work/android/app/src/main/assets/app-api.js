'use strict';

// 内容类动作：路径必须来自源的 web.paths。
//
// 这条边界以前是模糊的 —— 拿不到路径就回退到 Java 那七条「抓 HTML」的命令
// （home / category / search / tags / tag-list / episode / recommend），
// 而它们从转成 REST 那天起就只会抛 UnsupportedOperationException。
// 命令在 2026-10-18 删掉了，所以这里把「没有路径」当成一个明确的配置错误说出来，
// 而不是让用户看到一句 unknown action。
const CONTENT_ACTIONS = new Set(['home', 'category', 'search', 'tags', 'tag-list', 'episode', 'recommend', 'newest']);

// ── spider 源：内容请求不走 /api ────────────────────────────────
//
// 源的配置里只要有 web.spider，内容就由运行时提供，前端不再拼任何 URL ——
// 这是 web.paths 退役的那一步。判断放在 api() 最前面：一条源的形态是二选一
// （路径 or spider），不该两种都走一遍再挑一个。
// 内容动作 → spider 能力名。**这张表只回答「这个动作该调哪个函数」**，
// 不回答「这个源有没有」—— 后者由源自己说了算（见 spiderMetaOf）。
//
// 以前这里是「映射表 + 黑名单」两张表：黑名单里列着的动作，前端直接抛
// 「这个 spider 源暂不支持」。老源 补了 tags / tagList 之后前端照样拦着，
// 用户看到的是「源不支持」，其实源已经实现了。问题不在那张表列了什么，
// 在于**前端不该替所有源做这个判决**。现在改成问源。
const SPIDER_CAP = {
  home: 'home', category: 'category', search: 'search', detail: 'detail',
  tags: 'tags', 'tag-list': 'tagList', recommend: 'recommend', newest: 'newest'
};

/**
 * 源的能力集，按 id 缓存。
 *
 * ── 从哪来 ─────────────────────────────────────────────────────────
 * `spider` 桥的 `__meta` 伪能力：注入源码之后读一遍 __spiderSite，枚举里面的函数名。
 * 它不是源里写的字面量声明，是运行时事实 —— 源加一个函数，壳立刻知道；忘了同步
 * 一份 caps 数组也不会出现「实现了但前端说没有」。
 *
 * ── 为什么缓存 ───────────────────────────────────────────────────
 * 每次探测要开一个 WebView（几百毫秒）。api() 是热路径，不缓存等于每次翻页多花
 * 半秒。缓存粒度是 id：同一个源装一次问一次，重装源时清（见 HG_SPIDER_META_RESET）。
 */
const spiderMetaCache = new Map();
let spiderMetaPending = null;

async function spiderMetaOf(id, deadline, priority = 'normal') {
  const key = String(id || '');
  if (!key) return { caps: [], meta: null };
  if (spiderMetaCache.has(key)) return spiderMetaCache.get(key);
  if (spiderMetaPending && spiderMetaPending.key === key) {
    // 详情可以直接调用，不能为了可选的能力预判排在其他页面后面。
    if (priority === 'interactive' || priority === 'background') return { caps: [], meta: null };
    return spiderMetaPending.promise;
  }
  const pending = { key };
  spiderMetaPending = pending;
  const promise = (async () => {
    try {
      // 能力探测由多页共用，最长 8 秒。播放还要从自己的总时限中扣掉本次等待。
      const timeoutMs = Math.min(8000, remainingBudget(deadline || performance.now() + 8000));
      const payload = await bridgeCall('spider', { op: 'call', id: key, cap: '__meta', args: {}, timeoutMs, priority }, timeoutMs);
      const info = {
        caps: asArray(payload && payload.caps).map(one => String(one)),
        meta: (payload && payload.meta) || null
      };
      if (spiderMetaPending === pending) spiderMetaCache.set(key, info);
      console.log('[spider-meta] ' + key + ' caps=' + info.caps.join(','));
      return info;
    } catch (error) {
      // 探测失败当空能力集：不拦任何调用，让源自己报「没有实现 xxx」。
      // 拦错方向的代价比漏判大 —— 用户会以为源坏了。
      console.log('[spider-meta] ' + key + ' 探测失败：' + (error.message || error));
      return { caps: [], meta: null };
    } finally {
      if (spiderMetaPending === pending) spiderMetaPending = null;
    }
  })();
  pending.promise = promise;
  return promise;
}

// 装源/删源之后要重新问一次 —— 源码换了，能力集可能跟着变。
window.HG_SPIDER_META_RESET = function () {
  catalogHealth = null;
  spiderMetaCache.clear();
  spiderMetaPending = null;
};

/**
 * 这个源用哪个 spider。
 *
 * ── web.spider 现在两种写法都认（2026-10-19 改）─────────────────────
 *
 *   ① "https://…/yhdm.js"  → 源码地址。取最后一段去掉 .js 当 id。
 *   ② "yhdm"               → 纯 id（旧写法，已发布的配置还在用）
 *
 * 为什么改成地址优先：TVBox 的 sites[] 里每一条都带自己的 spider 字段指向源码，
 * 配置**自己声明**源码在哪。之前我们靠「配置和源码放同一个目录」去猜，猜得到
 * 是运气 —— 而且一个配置想引用别处的源码就没办法了。
 *
 * 注意取出来的是 **id 不是 url**：SpiderStore.call 要的是已安装源的 id
 * （源码装进 files/spiders/<id>.js），源码的下载发生在装源那一步，不在这里。
 * 这里只做「地址 → id」这一小步，和 java.spiderMetaId 里的正则保持同一套规则。
 */
function spiderIdOf() {
  const site = window.HG_SITE || {};
  const raw = String(site.spider || '').trim();
  if (!raw) return '';
  if (!/^https?:\/\//i.test(raw)) return raw;
  // 去掉查询串和结尾斜杠，取最后一段去掉 .js
  const path = raw.replace(/[?#].*$/, '').replace(/\/+$/, '');
  const last = path.substring(path.lastIndexOf('/') + 1);
  return last.replace(/\.js$/i, '');
}

/** 内部动作名 → spider 能力名。episode 是「要第 n 集的地址」，对应 play。 */
function spiderCapFor(action) {
  if (action === 'episode') return 'play';
  return SPIDER_CAP[action] || '';
}

/**
 * 第 n 集在 spider 里的 ref。
 *
 * 转换层把 episodes[].ref 原样留了下来（那是站点自己的标识：yhdm 的 `ep1`、
 * cms 的 `1`、单集源的整个 id），这里就该用它 —— 不再自己拼 `id:epN`。
 * 四条规则：
 *   · ref 和 id 相同（单集源，ref 就是它自己）→ 只给 id。拼成
 *     `id:id` 会让它把整个串当 id 去请求，直接 404。
 *   · ref **已经以 `id:` 开头**（星空影视这种源，episodes[].ref 直接给
 *     `275189709:13`）→ 原样用。再拼一次就成了 `id:id:13`，spider 按最后一个
 *     冒号切，id 变成 `id:id`，站点对不存在的 id 一律回第一集 —— 真机症状是
 *     「点第 13 集播第 1 集」，而且每一集都这样。
 *   · ref 不同 → `id:ref`。所有源的 play 都用 splitRef 拆冒号，这是通行写法。
 *   · 拿不到详情（深链直接进播放器、或详情还没回来）→ `id:ep{n}`，
 *     拆出来 id 是对的，集号退化成 1~n 里能识别的那个。
 */
function spiderEpisodeRef(rawId, no) {
  const id = String(rawId || '');
  const detail = state.detail;
  const sameVideo = detail && String(detail.id || '') === id;
  const eps = sameVideo ? asArray(detail.episodes) : [];
  const hit = eps.find(one => Number(one.number || one.episodeNumber) === no) || eps[no - 1];
  const ref = hit && hit.ref ? String(hit.ref) : '';
  if (!ref) return id + ':ep' + no;
  if (ref === id) return ref;
  if (id && ref.indexOf(id + ':') === 0) return ref;   // 已经是完整 ref，别重复拼
  return id + ':' + ref;
}

/**
 * 内部动作名 → 模型里的结构化参数。spider 只认 ref/keyword/slug/page/ep/line。
 *
 * ── 为什么还要透传配置项 ──────────────────────────────────────────────
 * 有的源需要**自己的**配置才知道往哪打：苹果CMS 没有固定域名（一个类覆盖几千个站），
 * 接口地址只能由源配置给（`web.api`）。而 spider 拿不到配置 —— 它只有一个 args。
 *
 * 所以约定 `web.spiderArgs`：一个键名数组，列出的键从合并后的 web 块原样抄进 args。
 *
 *   "web": { "spider": "cms", "api": "https://…/api.php/provide/vod",
 *            "spiderArgs": ["api"] }
 *
 * 为什么是「源声明要哪些」而不是「把整个 web 块塞进去」：
 *   · web 块里有 ui / categories / fields / paths，动辄几十 KB，每次都跨桥传一遍
 *     是白花掉的序列化成本，而且 spider 里也没有一个键叫 ui；
 *   · 显式声明等于一份可读的依赖清单 —— 看配置就知道这个源依赖哪几个字段。
 *
 * 这一条是 2026-10-19 拆完适配器才暴露的：`cms.js` 从 `args.api` 读接口地址，
 * 而这里从来没传过，于是「配置里写 web.api」是死的，但表面上看不出问题 ——
 * 源会用兜底域名跑，用户以为自己的配置生效了。
 */
function spiderArgsFor(action, args) {
  const page = Number(args.page) || 1;
  const base = (() => {
    if (action === 'home') return {};
    if (action === 'category') return { slug: args.id || args.slug || '', page };
    if (action === 'tag-list') return { slug: args.slug || args.id || '', label: args.label || '', page };
    // tags 是一次性清单，没有分页也没有入参。给空对象，别让标签页看起来像
    // 缺参数的分类页（spider 那边会把 undefined 当空串，行为一样，但日志脏）。
    if (action === 'tags') return {};
    if (action === 'search') return { keyword: args.query || '', page };
    if (action === 'detail') return { ref: String(args.id || '') };
    if (action === 'episode') {
      const no = Number(args.episode) || 1;
      return { ref: spiderEpisodeRef(args.id, no), ep: no, line: String(args.line || '') };
    }
    return args;
  })();
  const declared = (window.HG_SITE && window.HG_SITE.spiderArgs) || [];
  if (!Array.isArray(declared) || declared.length === 0) return base;
  const out = Object.assign({}, base);
  declared.forEach((key) => {
    // 只抄声明过的、且真有值的键。空值不抄 —— 让 spider 的缺省生效，
    // 比传一个空串过去让它自己判空更不容易出错。
    if (typeof key !== 'string' || !key) return;
    const value = window.HG_SITE[key];
    if (value === undefined || value === null || value === '') return;
    out[key] = value;
  });
  return out;
}

/**
 * 一次 spider 能力调用。**兜底也走这里**，不只在 api() 的能力预判里。
 *
 * ── 为什么要两条路都兜（2026-10-25）────────────────────────────────
 *
 * `contentFallback` 原来只挂在 api() 里那句预判上：
 *
 *     if (info.caps.length && info.caps.indexOf(cap) < 0) { 兜底 }
 *
 * 只有当**探测成功、且明确没有这个能力**时才兜。可探测本身会失败（宿主页
 * 建不起来、`__meta` 超时），失败时 caps 是空数组，`caps.length` 为 0，
 * 整句跳过 —— 直接调，然后源抛「spider 没有实现 tagList」，用户看到一句
 * 带内部函数名的技术报错。
 *
 * 线上就是这么来的：19 条 `没有实现 tagList`、3 条 `没有实现 tags`，全在
 * 2.0.20 上，全来自两台没探到能力集的设备。源本身没坏 —— tag-list 在绝大多数
 * 站上就等于 category（见 siteTagFallback 那段注释），兜底完全能接住。
 *
 * 现在：预判能兜就预判兜，预判兜不了（探测失败/没探过）就在**调用失败时**
 * 再兜一次。两条路都试过才算真没有。
 */
async function spiderApi(action, args, deadline, priority) {
  const id = spiderIdOf();
  if (!id) throw new Error('这个源没有声明 web.spider');
  const cap = spiderCapFor(action);
  if (!cap) throw new Error('前端不认识这个内容动作：「' + action + '」（SPIDER_CAP 里没有映射）');
  const model = window.HGModel;
  if (!model) throw new Error('模型层没加载：model.js 不在页面里');
  const spiderArgs = spiderArgsFor(action, args);
  // 一行进/出日志。阶段 2 第一次真机播放时，播放器拿到地址却没有任何网络动作 ——
  // 有 home/detail 的日志、没有 play 的，说不清是「没走这条」还是「走了但命中缓存」。
  // 这条日志就是为了让那种情况一眼可辨：进这一行 = 走了 spider。
  console.log('[spider-api] ' + action + ' → cap=' + cap);
  let payload;
  try {
    const timeoutMs = deadline ? remainingBudget(deadline) : cap === 'play' ? 15000 : 8000;
    payload = await bridgeCall('spider', {
      op: 'call', id, cap, args: spiderArgs, timeoutMs, priority
    }, timeoutMs);
  } catch (error) {
    // 能力没实现 → 先试兜底；兜不了再把原始错误翻译成人话抛出去。
    if (cap !== 'play' && isMissingCapability(error)) {
      const info = await spiderMetaOf(id, deadline, priority);
      const fallback = contentFallback(action, info.caps, args, deadline, priority);
      if (fallback) {
        console.log('[spider-api] ' + action + ' 源没实现 ' + cap + '，走本机兜底');
        return fallback;
      }
      // 不往 caps 里塞假条目做缓存：探测失败那种情况本来就没探到能力集，
      // 往里写事实会让别的读 caps 的地方跟着错。多跑一次失败调用很便宜。
    }
    throw spiderErrorOf(action, error);
  }
  const out = model.fromBridge(payload, cap);
  if (action === 'episode') return episodeShapeOf(out, payload?.__proxyStatus);
  return out;
}

/** 这条错误是不是「源没写这个函数」。宿主页的原文是 `spider 没有实现 xxx`。 */
function isMissingCapability(error) {
  const raw = String((error && error.message) || error || '');
  return /没有实现\s*[A-Za-z0-9_-]+/.test(raw);
}

// spider 内部报的一类错需要翻译一下再交给用户。
//
// 「spider 没有实现 tags」是**源没写这个能力**，不是这个源的形态不兼容 ——
// 前者该说的是「换/升级这个源」，后者说的是「这个源根本干不了这件事」。
// 宿主页只报方法名，这里补上动作的中文名。认不出来就原样抛，不改写别人的错误。
const SPIDER_ACTION_TITLE = {
  home: '首页', category: '分类', search: '搜索', detail: '详情', episode: '播放',
  play: '播放', tags: '全部类型', 'tag-list': '类型列表',
  recommend: '精选推荐', newest: '最新'
};

function spiderErrorOf(action, error) {
  const raw = String((error && error.message) || error || '');
  const hit = /没有实现\s*([A-Za-z0-9_-]+)/.exec(raw);
  if (!hit) return error instanceof Error ? error : new Error(raw);
  const title = SPIDER_ACTION_TITLE[action] || action;
  return new Error('这个源没有实现「' + title + '」（spider 里没有 ' + hit[1] + ' 函数）');
}

/**
 * play 的三种结局，翻成内置播放器能用的样子。
 *
 * 播放器只认「一个地址」，所以「地址为空」这件事必须在这儿翻译成人话，
 * 否则两种情况会糊成同一条报错：
 *
 *   ready    → 直链。agedm-wasm: 标记照旧留在 lines 里（老路径还认它）。
 *   declined → 源说了播不了（agedm 的 age_ 密文）。url 空是它刻意的，但 alts 里的
 *              `agedm-wasm:` 标记须保留，供 feed-episodes.js 按需加载解析器。
 *   empty    → 源什么都没给。这时候才抛，而且文案和 declined 分开写。
 */
function episodeShapeOf(out, proxyStatus) {
  const lines = asArray(out.lines);
  const state = String(out.state || '');
  const proxyError = proxyStatus ? `Unexpected response code for CONNECT: ${proxyStatus}` : '';
  if (state === 'empty') {
    if (proxyError) throw new Error(proxyError);
    throw new Error('这个源没有给出这一集的播放地址（既没有直链，也没说明原因）');
  }
  const marker = lines.map(one => String(one.url || ''))
    .find(url => url.indexOf('agedm-wasm:') === 0) || '';
  // declined 时 url 是空串，把密文标记当成「交给 wasm 解析器的线索」，不是地址。
  const source = String(out.url || '') || marker;
  return {
    source,
    url: source,
    lines,
    state,
    proxyError,
    reason: String(out.reason || ''),
    note: String(out.note || '')
  };
}

/**
 * 源没实现某个内容能力时的退路。
 *
 * ── 为什么需要 ─────────────────────────────────────────────────────
 *
 * 「全部类型」和「类型列表」这两个动作，在绝大多数站上**不是新东西**：一个站的
 * 分类本来就写在它的配置里（`web.categories` + `ui.categoryIds/categoryLabels`），
 * 点一个分类就是 `category`。只有 老源 那种「导航栏就是标签栏、还要按站点原文
 * 取名」的站才值得单独实现 tags。
 *
 * 没有这层退路时的表现是最糟的那种：源完全正常，用户在首页点一个类型，页面直接
 * 「加载失败 — 这个源没有实现「类型列表」（spider 里没有 tagList 函数）」。
 * 一句技术报错，还把内部函数名漏给了用户。
 *
 * ── 两条退路 ─────────────────────────────────────────────────────
 *
 *   tag-list → category：slug 就是 cateId，模型的 paged() 形状完全一致。
 *   tags     → 用配置里的分类现拼：`ui.categoryIds` 配 `categoryLabels` 取名字，
 *              没有就退回 `web.categories`（cateId → 显示名）。
 *
 * 源自己实现了就优先用源的（老源 的标签是站点原文，配置里那份是旧名字）。
 */
function siteTagFallback() {
  const ui = siteUi();
  const ids = ui.categoryIds || {};
  const labels = ui.categoryLabels || {};
  const titles = ui.categoryTitles || {};
  const out = [];
  const seen = new Set();
  const push = (slug, name) => {
    const key = String(slug == null ? '' : slug).trim();
    if (!key || seen.has(key)) return;
    seen.add(key);
    out.push({ name: String(name || key), slug: key, group: 'category' });
  };

  Object.keys(ids).forEach((tab) => {
    const list = asArray(ids[tab]);
    const names = asArray(labels[tab]);
    list.forEach((slug, i) => {
      // 一个 tab 对一个分类时，tab 的标题就是最好的名字（yhdm 的「日本」→「日本动漫」）；
      // 一个 tab 对多个时只能用 categoryLabels 的同位名字。
      const fallbackName = names[i] || (list.length === 1 ? titles[tab] : '') || '';
      push(slug, fallbackName);
    });
  });

  if (!out.length) {
    const cats = (window.HG_SITE && window.HG_SITE.categories) || {};
    Object.keys(cats).forEach((slug) => {
      const label = cats[slug];
      push(slug, label && label !== slug ? label : slug);
    });
  }
  return { items: out };
}

function contentFallback(action, caps, args, deadline, priority) {
  if (action === 'tag-list' && caps.indexOf('category') >= 0) {
    // 标签就是分类。slug 原样交给 category，模型的 paged() 形状一模一样。
    return spiderApi('category', { id: (args && (args.slug || args.id)) || '', page: (args && args.page) || 1 }, deadline, priority);
  }
  if (action === 'tags') {
    const items = siteTagFallback().items;
    if (items.length) return Promise.resolve({ items });
  }
  return null;
}

// 目录自行分配预算。episode 由逐集解析入口传入剩余时间，其他非内容动作沿用桥超时。
const localDataActions = new Set(['library', 'library-delete', 'library-legacy', 'library-claim', 'episode-progress', 'bookmark', 'bookmark-state', 'like', 'like-state',
  'get-progress', 'get-latest-progress', 'clear-history', 'clear-likes', 'clear-bookmarks',
  'search-history', 'migrate-search', 'save-search', 'clear-search', 'export-data', 'import-data',
  'source-file-open', 'source-file-install', 'source-file-cancel', 'source-file-export',
  'source-file-scan', 'source-file-show']);

const NETWORK_ERROR_RE = /unexpected end of stream|empty reply|failed to connect|unable to resolve host|unknownhost|connectexception|sockettimeout|timed? out|timeout|network is unreachable|connection (?:reset|refused|closed)|broken pipe|econnreset|网络|站点连接失败|连接失败|无法连接|超时|HTTP\s*(?:429|50[234])\b/i;
// CONNECT 的返回码属于系统代理，不能把它当作影片下架或源站响应。
window.hgProxyHint = message => {
  if (/failed to authenticate with proxy|(?:CONNECT:|HTTP)\s*407\b/i.test(message)) return '系统代理需要身份验证，请检查代理设置。';
  const code = /unexpected response code for CONNECT:\s*(\d{3})\b/i.exec(message)?.[1];
  if (code === '501') return '当前代理不支持 HTTPS 连接，请检查系统代理的地址和端口。';
  return code ? `代理返回 ${code}，请检查系统代理设置后重试。` : '';
};
let catalogHealth = null;

function remainingBudget(deadline) {
  const ms = Math.floor(deadline - performance.now());
  if (ms < 1) throw new Error('目录请求超时');
  return ms;
}

function catalogState() {
  // 同一源更换地址后，旧地址的在途请求和冷却状态都要隔离。
  const source = window.HG_SOURCE_KEY, scope = window.HG_CACHE_SCOPE;
  if (!catalogHealth || catalogHealth.source !== source || catalogHealth.scope !== scope) {
    catalogHealth = { source, scope, failures: 0, until: 0, probe: false, last: 0, generation: 0, pending: new Map() };
  }
  return catalogHealth;
}

function netCoolingDown() {
  const health = catalogState();
  return health.probe || health.until > performance.now();
}

function allowCatalogProbe() {
  const health = catalogState();
  if (!health.probe) health.until = 0;
}
window.addEventListener?.('online', allowCatalogProbe);

// 同源同参数共用一次请求。连续失败后只放行一次探测，旧请求的迟到结果不改变探测状态。
function requestCatalog(action, args, run, priority) {
  const health = catalogState();
  const background = priority === 'background';
  const key = (background ? 'bg:' : '') + action + JSON.stringify(args);
  if (health.pending.has(key)) return health.pending.get(key);
  // 预热和静默刷新既不能消耗恢复探测，也不能让真正的点击继承短预算。
  if (netCoolingDown() || (background && health.failures && performance.now() - health.last < 30000)) {
    return Promise.reject(new Error('网络连接不稳定，已暂停请求'));
  }
  const probe = !background && health.failures >= 2;
  health.probe = probe;
  const generation = health.generation;
  const budget = background ? 2500 : priority === 'interactive' && spiderIdOf() ? 10500 : 8000;
  const task = run(performance.now() + budget).then(value => {
    if (!background && generation === health.generation) health.failures = 0;
    return value;
  }, error => {
    if (!background && generation === health.generation) {
      if (NETWORK_ERROR_RE.test(error?.message || error) || window.hgProxyHint(error?.message || error)) {
        const now = performance.now();
        health.failures = !probe && now - health.last > 30000 ? 1 : health.failures + 1;
        health.last = now;
        if (health.failures >= 2) {
          health.generation++;
          health.until = now + Math.min(60000, 15000 * 2 ** (health.failures - 2));
        }
      } else if (probe) health.failures = 0;
    }
    throw error;
  });
  const release = () => {
    health.pending.delete(key);
    if (probe) health.probe = false;
  };
  task.then(release, release);
  health.pending.set(key, task);
  return task;
}

function api(action, args = {}, timeoutMs, priority = action === 'detail' ? 'interactive' : 'normal') {
  const run = async deadline => {
    // 即使站点声明了同名接口，片单和搜索记录也只交给原生本地存储。
    if (localDataActions.has(action)) return bridgeCall(action, args, timeoutMs);
    // 源声明了 spider 就整条内容通路都走它，不再碰 /api 路径。
    // 这里的分支是**穷举**的：能接的进 spiderApi，接不住的内容动作直接抛，
    // 片单和主题等非内容动作走 Java 桥。
    // 所以「spider 源 + 内容动作」永远走不到下面 apiPathFor 那一行。
    if (spiderIdOf()) {
      const cap = spiderCapFor(action);
      if (cap) {
        // 先问源支持什么。**探测失败（空 caps）时不拦**，直接交给 spider 自己报错 ——
        // 拦错的代价是「源明明是好的，前端说它不支持」，那种 bug 比一句技术报错更难查。
        // 详情没有能力兜底，直接调用，省去冷启动时额外的一次 WebView 排队。
        const info = cap === 'detail' ? spiderMetaCache.get(spiderIdOf()) || { caps: [] }
          : await spiderMetaOf(spiderIdOf(), deadline, priority);
        if (info.caps.length && info.caps.indexOf(cap) < 0) {
          const fallback = contentFallback(action, info.caps, args, deadline, priority);
          if (fallback) return fallback;
          const title = SPIDER_ACTION_TITLE[action] || action;
          throw new Error('这个源没有实现「' + title + '」（spider 里没有 ' + cap + ' 函数）');
        }
        return spiderApi(action, args, deadline, priority);
      }
      if (CONTENT_ACTIONS.has(action)) {
        throw new Error('这个源没有可用的 ' + action + ' 接口路径：检查 web.paths.' + action + '，或这次请求的参数是否齐全');
      }
      return bridgeCall(action, args, timeoutMs);
    }
    // REST 接口统一走 Java api-json 桥，避免 WebView 自动附带 Origin 请求头。
    if (shape.apiPathFor(action, args)) {
      try { return await callApi(action, args, deadline, priority); }
      catch (error) {
        console.log('[api] ' + action + ' 接口请求失败');
        if (typeof noticeApiFailure === 'function') noticeApiFailure(action + ': ' + (error.message || error));
        // 绝不回退到旧 HTML 抓取：它仍可能访问被污染的 huangguoai.com，
        // 会把 2 秒级接口故障拖成 40 秒等待。让对应页面立即进入错误态。
        throw error;
      }
    }
    if (CONTENT_ACTIONS.has(action)) {
      // apiPathFor 返回 null 有两种原因：源没声明这条路径，或者参数不全
      // （分类 slug 查不到 cate_id、搜索没关键词…）。两种都得让人看懂该改哪儿。
      throw new Error('这个源没有可用的 ' + action + ' 接口路径：检查 web.paths.' + action + '，或这次请求的参数是否齐全');
    }
    if (deadline) {
      const budget = remainingBudget(deadline);
      return bridgeCall(action, { ...args, timeoutMs: budget, priority }, budget);
    }
    return bridgeCall(action, args, timeoutMs);
  };
  // 同集轮询在 resolveEpisode 合并。播放不参与目录冷却、失败计数和恢复探测。
  if (action === 'episode') {
    priority = 'playback';
    const deadline = performance.now() + (timeoutMs > 0 ? Math.min(timeoutMs, 15000) : 15000);
    const play = async () => {
      try {
        remainingBudget(deadline);
        const value = await run(deadline);
        remainingBudget(deadline);
        return value;
      } catch (error) {
        if (performance.now() >= deadline || /timeout|timed out|超时/i.test(error?.message || '')) {
          throw new Error('播放地址解析超时');
        }
        throw error;
      }
    };
    return contentReady ? contentReady.then(play) : play();
  }
  const start = () => Object.prototype.hasOwnProperty.call(SPIDER_CAP, action) ? requestCatalog(action, args, run, priority) : run();
  return contentReady ? contentReady.then(start) : start();
}
