'use strict';
/*
 * 「这个文件从头到尾解析通过了」的标记。
 *
 * app.html 末尾那块兜底面板只看它：整份解析失败时下面一句都不会执行，标记缺席，
 * 面板就出来说人话，而不是留一片空白。2.0.23 线上两台设备就是这样 —— `?.` 和
 * `||=` 让 14 个脚本同时倒在解析阶段，除了 app_open 一个业务事件都没有。
 *
 * 为什么放在**最前面**而不是启动链末尾：解析失败是整份的，标记放哪儿都评不上；
 * 而放最前面能顺带把「解析通过但启动早期就抛了」和「解析失败」分开。
 */
window.__hgParsed = 1;
const callbacks = new Map();
let requestNumber = 0;
const contentSource = 'hongguo';
let contentReady;
const bridgeInstance = Date.now() + '-' + Math.random().toString(36).slice(2);
window.NativeCallbacks = {
  resolve(id, value) { callbacks.get(id)?.resolve(value); callbacks.delete(id); },
  reject(id, message) { callbacks.get(id)?.reject(new Error(message)); callbacks.delete(id); }
};
// 普通桥请求默认等待 45 秒，显式传 0 表示不限时。
const BRIDGE_TIMEOUT_MS = 45000;
function track(kind, name, props) {
  console.warn(`[${kind}] ${name}`, JSON.stringify(props || {}));
}

// timeoutMs：本次调用的等待上限（毫秒）。传 0 = 不限时（下载更新要跑几分钟）；
// 缺省或非法值回落 BRIDGE_TIMEOUT_MS。
function bridgeCall(action, args = {}, timeoutMs) {
  return new Promise((resolve, reject) => {
    const id = bridgeInstance + ':' + (++requestNumber);
    const budget = timeoutMs === 0 ? 0 : (Number(timeoutMs) > 0 ? Number(timeoutMs) : BRIDGE_TIMEOUT_MS);
    const timer = budget > 0 ? setTimeout(() => {
      if (!callbacks.has(id)) return;
      callbacks.delete(id);
      reject(new Error('请求超时（' + action + '）'));
    }, budget) : null;
    const finish = fn => value => { if (timer) clearTimeout(timer); fn(value); };
    callbacks.set(id, { resolve: finish(resolve), reject: finish(reject) });
    // 片单删除必须原样传递选择时的源身份，原生事务用它防止跨源误删。
    const passThrough = action === 'library-delete' || action.startsWith('source-file-');
    try { AndroidHost.request(id, action, JSON.stringify(passThrough ? args : { ...args, source: contentSource })); }
    catch (error) { if (timer) clearTimeout(timer); callbacks.delete(id); reject(error); }
  });
}
// 播放层（hxm/http.js）要用同一条桥。它是本模块作用域里的东西，得显式挂出去。
window.HG_BRIDGE = bridgeCall;
// 源相关的桥指令统一入口。
//
// 2026-10-18 之前这里走的是 detail 桥 + "__source:" 前缀 —— 一条 action 同时
// 承载「取详情页」和「六个子系统的控制面」，加一个功能要在本文件包一层、
// 再去 UserSource 的 startsWith 链上插一段，两个文件都得动。
//
// 现在控制面各占一条 action（source / player / progress / http），
// detail 只留详情。Java 那边的 dispatch 是 Map<String, Command>，
// 加一条动作就是一行 registerCommands，不用碰别的表。
async function sourceCommand(command) {
  const reply = await bridgeCall('source', { id: command });
  const result = typeof reply === 'string' ? JSON.parse(reply) : reply;
  if (result && result.ok === false) throw new Error(result.error || '操作失败');
  return result || {};
}

// 换源之后必须让 Java 侧重建 Activity。SiteProfile 是在 onCreate 的链条里构造的
// （beginSession → new SiteProfile），而它每构造一次都重读 files/user-source.json ——
// 所以「重建 Activity」就等于「新配置生效」。只 location.reload() 不够：页面重载了
// 但 Activity 还在，配置还是旧的。
//
// 这里刻意不 await：Java 那边先 post 到主线程、200ms 后才 recreate，等它的话页面
// 会在被销毁前挂起，promise 永远不 resolve，界面就卡在「正在切换…」上。所以发出去
// 就不管了，只留一个兜底 —— 2.5 秒后这个页面还在，说明重建没发生，把状态改成人话。
function restartAfterSource(onStuck, message = '正在打开片库') {
  clearFeedReturnContext();
  window.HGFeedPlayer.resetEpisodeUrls();
  sessionStorage.clear();
  const progress = window.HGSetup.showWait(message);
  sourceCommand('restart').catch(() => {});
  window.setTimeout(() => {
    progress.finish();
    if (typeof onStuck === 'function') onStuck();
  }, 2500);
}

const scroll = document.getElementById('scroll');
const content = document.getElementById('content');
const cover = window.HGCover.create({ api, content, scroll, track });
// 站点接口的形状（adapters.js）：动作名 → REST 路径、响应 JSON → 内部结构。
// 纯逻辑，不碰 DOM 也不发请求，所以只需要一个封面地址归一函数。
const shape = window.HGShape.create({ resolveCoverUrl: cover.resolveUrl });
const compact = document.getElementById('compact-category');
const toastHost = document.getElementById('toast-host');
const searchInput = document.getElementById('search-input');
const headerSettings = document.getElementById('header-settings');
const confirmOverlay = document.getElementById('confirm-overlay');
const unlockOverlay = document.getElementById('unlock-overlay');
// 界面常量全部来自 site-default.json 的 web.ui 块。
//
// 这里**不在模块加载时捕获**，而是每次实时读 window.HG_SITE —— 顺序上的原因：
// site-web.js 是打包时从内置模板生成的，而用户可以在运行时换源，换完之后
// paths/categories/fields 可能都不一样。启动时 setup.js 会调 __source:web
// 把当前生效的 web 块写回 window.HG_SITE，实时读才看得到新值。
// 捕获成 const 的话，那次写入就白写了。
function siteUi() {
  return (window.HG_SITE && window.HG_SITE.ui) || {};
}

// ── 底部导航的中间几格 ──────────────────────────────────────────────
//
// 内置那套是黄果的「剧场 / AI」。换一个源这两个名字就没意义了 —— 苹果 CMS 的分法是
// 「电影/连续剧/综艺/动漫」，源里根本没有「AI」这种东西。两个入口指向同一份数据、
// 名字还跟内容对不上，就是这么来的。
//
// 所以这排按钮也归配置：web.ui.tabs = [{key, label, icon}]。
//   key   —— data-nav 的值，同时是 categoryIds / categoryLabels / categoryTitles
//            / categoryLeads 的键。定下来就别改，换名字等于丢分类。
//   label —— 按钮上的字
//   icon  —— dockIcons 里的名字，认不出来退回 grid
//
// 数量由配置决定，1 到 4 个都行（首页和「我的」不占这个额度）。dock 的列数是按
// 实际长度写进 style 的 —— CSS 里那个 repeat(4,1fr) 是给默认那套写死的，直接复用
// 会让 3 个按钮挤在左半边。
const dockIcons = {
  home: '<path d="m3 10 9-7 9 7v10a1 1 0 0 1-1 1h-5v-7H9v7H4a1 1 0 0 1-1-1z"/>',
  film: '<rect x="3" y="5" width="18" height="15" rx="2"/><path d="M3 10h18M8 5l3 5m3-5 3 5"/>',
  sparkle: '<path d="m12 2 1.8 6.2L20 10l-6.2 1.8L12 18l-1.8-6.2L4 10l6.2-1.8zM19 17l.6 1.4L21 19l-1.4.6L19 21l-.6-1.4L17 19l1.4-.6z"/>',
  user: '<circle cx="12" cy="8" r="3.5"/><path d="M4.5 21c.5-4.3 3-6.5 7.5-6.5s7 2.2 7.5 6.5"/>',
  grid: '<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
  fire: '<path d="M12 3c1.2 3.2 4 4.4 4 7.4a4 4 0 0 1-8 .2c0-3.4 3-4.2 4-7.6z"/><path d="M8.6 13.8A5.6 5.6 0 0 0 12 21a5.6 5.6 0 0 0 4.6-7.8"/>',
  tv: '<rect x="3" y="6" width="18" height="12" rx="2"/><path d="m9 3 3 3 3-3"/>',
  star: '<path d="m12 3 2.6 5.9 6.4.6-4.8 4.3 1.4 6.3L12 16.9 6.4 20l1.4-6.3L3 9.5l6.4-.6z"/>'
};

const DEFAULT_TABS = [
  { key: 'adult', label: '剧场', icon: 'film' },
  { key: 'ai', label: 'AI', icon: 'sparkle' }
];

const dockIcon = name => {
  const body = dockIcons[name] || dockIcons.grid;
  return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
};

function siteTabs() {
  const configured = siteUi().tabs;
  if (!Array.isArray(configured) || !configured.length) return DEFAULT_TABS;
  const seen = new Set();
  const tabs = [];
  for (const tab of configured) {
    if (!tab || typeof tab.key !== 'string' || !tab.key) continue;
    if (seen.has(tab.key)) continue;          // 同一个 key 两次 = 两个入口同一份数据，就是现在的毛病
    seen.add(tab.key);
    tabs.push({
      key: tab.key,
      label: typeof tab.label === 'string' && tab.label ? tab.label : tab.key,
      icon: typeof tab.icon === 'string' && dockIcons[tab.icon] ? tab.icon : 'grid'
    });
    if (tabs.length === 5) break;             // 加首页和「我的」是 7 格，360dp 的机器上
                                              // 每格 ~52dp —— 再多 label 就要被压成两个字
  }
  return tabs.length ? tabs : DEFAULT_TABS;
}

const dockButton = (key, label, iconName) =>
  `<button type="button" data-nav="${esc(key)}"><span class="nav-icon">${dockIcon(iconName)}</span><span>${esc(label)}</span></button>`;

// 先读取本机源状态，再显示该源支持的栏目。
function renderDock() {
  const dock = document.getElementById('dock');
  if (!dock) return;
  const tabs = window.HGSetup?.unconfigured ? [] : siteTabs();
  dock.style.gridTemplateColumns = `repeat(${tabs.length + 2}, 1fr)`;
  dock.innerHTML = dockButton('home', '首页', 'home')
    + tabs.map(tab => dockButton(tab.key, tab.label, tab.icon)).join('')
    + dockButton('library', '我的', 'user');
  const active = state.tab || 'home';
  dock.querySelectorAll('[data-nav]').forEach(button => button.classList.toggle('active', button.dataset.nav === active));
}

// 分区标签随源配置，缺省使用当前标签名。
function categoryTabs() {
  const configured = (siteUi().categoryLabels || {})[state.tab];
  if (configured && configured.length) return configured;
  // 没有配置就用 tab 名当一个「分区」。空数组会让「XX作品」变成「作品」，
  // 看起来像少了个字。
  const tab = (siteUi().tabs || []).find(one => one.key === state.tab);
  return [String((tab && tab.label) || state.tab || '全部')];
}

// 分类页标题，同样可被配置覆盖（web.ui.categoryTitles）。
function categoryTitle() {
  const configured = (siteUi().categoryTitles || {})[state.tab];
  // 只认字符串。配错了（比如塞了数组）就退回 tab 名 —— 不然插进 innerHTML 会变成
  // 「电影片,连续剧,综艺片,…」几十个名字串成一行的巨大标题。
  if (typeof configured === 'string' && configured) return configured;
  const tab = (siteUi().tabs || []).find(one => one.key === state.tab);
  return String((tab && tab.label) || state.tab || '分类');
}

function categoryLead() {
  const configured = (siteUi().categoryLeads || {})[state.tab];
  return typeof configured === 'string' ? configured : '';
}
const state = {
  route: 'home', tab: 'home', sub: { adult: 0, ai: 0 }, home: null,
  category: null, categoryItems: [], detail: null, detailLoading: false, sourceItem: null,
  search: null, searchPending: false, searchError: '', query: '', filter: 'all', banner: 0, categoryBanner: 0,
  listing: null, tags: null, tagsReturn: null, listingReturn: null, settingsReturn: null,
  libraryTab: 'history', libraryQuery: '', library: null, libraryError: '',
  sourceGroup: '', sourceQueue: [], previous: null, compactHeld: false,
  // 正在改备注的那个源的地址（内容源页面用）。空串 = 没有在编辑。
  sourceNote: '',
  // 源市场 {loading, items, error}
  market: null, marketReturn: null,
  // 内置播放器能力 {native, abi}；null = 还没问过
  nativeInfo: null,
  // ── 刷视频模式（抖音式竖滑）────────────────────────────────────────
  // 当前这次竖滑会话的 feed 上下文（app-feed.js buildFeedContext 的产物：items/
  // listToken/hasMore/nextPage）。续页回调 __hgNativeFeedMore 按 listToken 找它，
  // 拉回的增量经 __hgNativeFeedAppend 交给原生，不写回 state.category/search/listing。
  feedContext: null,
  // 从竖滑「点进详情」时记下来源（{ context, index }），详情返回时前端据此续刷
  // （原生自保活是主路径，这里是前端重建的兜底）。命名固定，T3 壳/route 复用。
  feedReturnContext: null,
  // 是否处于 feedList（跨视频）形态。cleanup() 会清掉。
  feedListMode: false
};
// 子分类下标。state.sub 只预置了内置那套的两个 key，而换源之后 state.tab 是配置
// 里给的任意 key（苹果CMS 那边是 "1"/"2"/"3"…），取不到就得回 0 —— 不然
// categoryId() 会算出 undefined，请求落到 Java 桥撞上已抛异常的桩。
const subIndex = tab => state.sub[tab] || 0;
// 这里直接走桥、不经过 contentReady —— 否则 contentReady 会等 api()，而 api() 又在等 contentReady，死锁。
function bridgeDirect(action, args = {}) {
  return new Promise((resolve, reject) => {
    const id = bridgeInstance + ':' + (++requestNumber);
    // 回包丢失时让启动链走兜底值，避免阻塞后续请求。
    const timer = setTimeout(() => {
      if (!callbacks.has(id)) return;
      callbacks.delete(id);
      reject(new Error('请求超时（' + action + '）'));
    }, BRIDGE_TIMEOUT_MS);
    const finish = fn => value => { clearTimeout(timer); fn(value); };
    callbacks.set(id, { resolve: finish(resolve), reject: finish(reject) });
    try { AndroidHost.request(id, action, JSON.stringify({ ...args, source: 'hongguo' })); }
    catch (error) { clearTimeout(timer); callbacks.delete(id); reject(error); }
  });
}
contentReady = (async () => {
  let status;
  try { status = await bridgeDirect('content-status'); }
  catch (error) { status = { source: 'hongguo', unlocked: true }; }

  document.title = 'AIIvideo';
  return status;
})();

let routeToken = 0;
let toastTimer;
let listingObserver;
let categoryObserver;
const screenSnapshots = {};
let predictivePreview;
let predictiveTimer;
let predictiveSourceNode;
let predictiveFrame;
let pendingPredictiveProgress = 0;
let detailCard;
let bannerChanging = false;
let bannerTimer;
let lastDockTap = { tab: '', at: 0 };
let appVersion = '';

const esc = value => String(value ?? '').replace(/[&<>"']/g, character => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[character]);
const asArray = value => Array.isArray(value) ? value : [];
const icon = name => {
  const paths = {
    play: '<path d="m8 5 11 7-11 7z"/>',
    arrow: '<path d="m9 5 7 7-7 7"/>',
    back: '<path d="m15 5-7 7 7 7"/>',
    heart: '<path d="M12 21 3.7 12.6C-1.6 6.7 6.5 0 12 6.1 17.5 0 25.6 6.7 20.3 12.6Z"/>',
    star: '<path d="m12 2 3 6.3 7 .9-5 4.9 1.2 7-6.2-3.3-6.2 3.3 1.2-7-5-4.9 7-.9z"/>',
    history: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
    // 设置页每一行左边那个「这是哪一类」的符号。全部 1.9 描边、圆角端点，
    // 和 dock 那排同一种手感 —— 混用粗细会让分组看起来像两个人画的。
    source: '<path d="M10.5 13.5a4 4 0 0 0 5.7 0l2.6-2.6a4 4 0 0 0-5.7-5.7l-1 1"/><path d="M13.5 10.5a4 4 0 0 0-5.7 0l-2.6 2.6a4 4 0 0 0 5.7 5.7l1-1"/>',
    player: '<circle cx="12" cy="12" r="8.6"/><path d="m10.2 8.6 5.4 3.4-5.4 3.4z" fill="currentColor" stroke="none"/>',
    theme: '<circle cx="12" cy="12" r="8.4"/><path d="M12 3.6v16.8" /><path d="M12 3.6a8.4 8.4 0 0 1 0 16.8z" fill="currentColor" stroke="none" opacity=".9"/>',
    market: '<path d="M4.4 9.6h15.2l-1 9.2a1.8 1.8 0 0 1-1.8 1.6H7.2a1.8 1.8 0 0 1-1.8-1.6z"/><path d="M8.6 9.6V7.4a3.4 3.4 0 0 1 6.8 0v2.2"/>',
    storage: '<path d="M5 7.4h14M6.4 7.4 7.6 19a1.8 1.8 0 0 0 1.8 1.6h5.2A1.8 1.8 0 0 0 16.4 19l1.2-11.6"/><path d="M9.6 11v6M14.4 11v6"/>',
    update: '<path d="M12 3.8v10.4"/><path d="m8 10.6 4 4 4-4"/><path d="M4.6 17.4v1.6a1.6 1.6 0 0 0 1.6 1.6h11.6a1.6 1.6 0 0 0 1.6-1.6v-1.6"/>',
    check: '<path d="m5.4 12.6 4.2 4.2 9-9.4"/>',
    chevron: '<path d="m9 5 7 7-7 7"/>',
    library: '<rect x="3.6" y="5" width="16.8" height="14" rx="2.4"/><path d="M8.6 5v14"/>',
    reset: '<path d="M4.8 12a7.2 7.2 0 1 0 2.2-5.2"/><path d="M4.6 4.6v4h4"/>'
  };
  return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths[name] || ''}</svg>`;
};

// 震动走 AndroidHost.haptic 而不是桥指令：桥是异步回包，等一个来回再震，
// 手指早抬起来了。原生侧有 24ms 去重，一帧里叠两个事件也只震一次。
function haptic(kind = 'light') {
  try { window.AndroidHost?.haptic?.(kind); } catch (error) {}
}

const HAPTIC_HOSTS = [
  // 设置页 v2
  'button.settings-row', '.settings-mini', '.settings-cta', '.settings-quiet',
  '.settings-danger-button', '.settings-seg-item', '.settings-row button',
  // 设置页的二级页（内容源 / 播放器）
  '.player-options button', '.source-pick', '.source-note', '.source-drop',
  '.source-refetch',
  '.settings-storage button', '.listing-back',
  // 全站
  '#dock button', '.segmented button', '.more', '.filter-row button',
  '.theme-choice-item'
].join(',');

document.addEventListener('pointerdown', event => {
  const target = event.target.closest?.(HAPTIC_HOSTS);
  if (!target || target.disabled) return;
  haptic(target.closest('#dock') ? 'medium' : 'light');
}, { capture: true, passive: true });

function toast(message, info = false) {
  // 每条提示都落到 logcat（MainActivity 的 onConsoleMessage 会转发），
  // 真机上"一闪而过的红条"只能靠这个抓 —— 事后看 DOM 分不清是这次弹的还是上次留的。
  console.log('[toast] ' + message);
  // 提示条一闪就没了，眼睛可能正看着别处。补一记触感，让结果不依赖「有没有看到」。
  haptic(info ? 'error' : 'success');
  clearTimeout(toastTimer);
  toastHost.innerHTML = `<div class="toast ${info ? 'info' : ''}"><i></i><span>${esc(message)}</span></div>`;
  toastHost.classList.add('visible');
  toastTimer = setTimeout(() => toastHost.classList.remove('visible'), 3000);
}

let finishConfirmation;
let confirmationOrigin;
function closeConfirmation(accepted) {
  if (confirmOverlay.hidden) return;
  confirmOverlay.hidden = true;
  confirmOverlay.classList.remove('source-preview');
  const resolve = finishConfirmation;
  finishConfirmation = null;
  const origin = confirmationOrigin;
  confirmationOrigin = null;
  updateBackEnabled();
  if (origin?.isConnected) origin.focus({ preventScroll: true });
  resolve?.(accepted);
}
function askConfirmation(title, message, action = '清空', destructive = action === '清空', sourcePreview = false) {
  if (!confirmOverlay.hidden) return Promise.resolve(false);
  confirmationOrigin = document.activeElement;
  confirmOverlay.classList.toggle('destructive', destructive);
  confirmOverlay.classList.toggle('source-preview', sourcePreview);
  document.getElementById('confirm-title').textContent = title;
  document.getElementById('confirm-message').textContent = message;
  document.getElementById('confirm-accept').textContent = action;
  confirmOverlay.hidden = false;
  document.getElementById('confirm-message').scrollTop = 0;
  updateBackEnabled();
  document.getElementById('confirm-cancel').focus();
  return new Promise(resolve => { finishConfirmation = resolve; });
}
document.getElementById('confirm-cancel').addEventListener('click', () => closeConfirmation(false));
document.getElementById('confirm-accept').addEventListener('click', () => closeConfirmation(true));
confirmOverlay.addEventListener('click', event => { if (event.target === confirmOverlay) closeConfirmation(false); });
document.addEventListener('keydown', event => {
  if (confirmOverlay.hidden && unlockOverlay.hidden) return;
  if (event.key === 'Escape' || event.key === 'Tab') event.stopPropagation();
  const dialog = confirmOverlay.hidden ? unlockOverlay : confirmOverlay;
  if (event.key === 'Escape') {
    event.preventDefault();
    if (dialog === confirmOverlay) closeConfirmation(false); else closeUnlock();
    return;
  }
  if (event.key !== 'Tab') return;
  const controls = Array.from(dialog.querySelectorAll('button:enabled,input:enabled')).filter(el => el.getClientRects().length);
  const index = controls.indexOf(document.activeElement);
  event.preventDefault();
  const next = index < 0 ? 0 : (index + (event.shiftKey ? -1 : 1) + controls.length) % controls.length;
  controls[next]?.focus();
}, true);
document.addEventListener('focusin', event => {
  if (!confirmOverlay.hidden && !confirmOverlay.contains(event.target)) document.getElementById('confirm-cancel').focus();
}, true);

window.hgWindowInsets = height => {
  document.getElementById('app').style.setProperty('--status-bar-height', `${Math.max(0, Number(height) || 0)}px`);
};
api('window-insets').then(window.hgWindowInsets).catch(() => {});
api('screen-corners').then(corners => {
  const app = document.getElementById('app');
  for (const name of ['topLeft', 'topRight', 'bottomRight', 'bottomLeft']) {
    const radius = Number(corners?.[name]);
    if (radius > 0) app.style.setProperty(`--screen-corner-${name}`, `${radius}px`);
  }
}).catch(() => {});

headerSettings.addEventListener('click', goSettings);
// ── 主题 ──────────────────────────────────────────────────────────────
// 偏好存 localStorage，三档：system / light / dark。app.html 的头部脚本在
// CSS 之前已经按同一份偏好定过一次 data-theme（防冷启动闪白），这里负责
// 运行时切换、跟随系统深色，以及把明暗告诉原生（状态栏/导航栏图标）。
const THEME_KEY = 'hgpref:theme';
const THEME_MODES = ['system', 'light', 'dark'];
const themeMedia = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
const reducedMotionQuery = window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : null;

function themeMode() {
  try {
    const saved = localStorage.getItem(THEME_KEY);
    if (THEME_MODES.includes(saved)) return saved;
  } catch (error) {}
  return 'system';
}
function systemDark() { return Boolean(themeMedia && themeMedia.matches); }
function applyTheme(mode = themeMode(), darkOverride) {
  const dark = mode === 'dark' || (mode === 'system' && (darkOverride === undefined ? systemDark() : Boolean(darkOverride)));
  const root = document.documentElement;
  root.dataset.theme = dark ? 'dark' : 'light';
  root.dataset.themePref = mode;
  root.style.colorScheme = dark ? 'dark' : 'light';
  const meta = document.getElementById('theme-color');
  if (meta) meta.setAttribute('content', dark ? '#101114' : '#f7f8fa');
  window.HG_THEME_DARK = dark;
}
function syncNativeTheme(mode = themeMode()) {
  // 状态栏/导航栏不归 WebView 管。原生侧拿同一个 mode 决定图标明暗；
  // 这条桥失败也只是图标颜色不跟手，页面主题不受影响。
  bridgeCall('theme', { mode }).catch(() => {});
}
function setThemeMode(mode) {
  if (!THEME_MODES.includes(mode)) return;
  try { localStorage.setItem(THEME_KEY, mode); } catch (error) {}
  const commit = () => { applyTheme(mode); syncNativeTheme(mode); };
  // View Transition 可用时做一次整屏交叉淡化，比让每个元素各自变色干净。
  if (document.startViewTransition && !(reducedMotionQuery && reducedMotionQuery.matches)) {
    try { document.startViewTransition(commit); } catch (error) { commit(); }
  } else commit();
  if (state.route === 'settings') {
    renderSettingsKeepScroll();
    // 焦点留在刚选中的那一格上，键盘/读屏用户连点三个不用重新找位置。
    requestAnimationFrame(() => content.querySelector(`[data-theme-mode="${mode}"]`)?.focus({ preventScroll: true }));
  }
  // 主题切换的反馈就是屏幕本身（整屏交叉淡化），不再补 toast ——
  // 弹一条「外观已切换为深色」去解释一件已经看见的事，纯属噪音。
  haptic('light');
}
// 系统深色变化时原生会调这个。用户明确选了浅/深就尊重用户的选择。
window.hgTheme = dark => {
  if (themeMode() === 'system') applyTheme('system', Boolean(dark));
  else applyTheme();
};
if (themeMedia) {
  const onSystemTheme = event => { if (themeMode() === 'system') applyTheme('system', event.matches); };
  if (themeMedia.addEventListener) themeMedia.addEventListener('change', onSystemTheme);
  else if (themeMedia.addListener) themeMedia.addListener(onSystemTheme);
}
applyTheme();
syncNativeTheme();
api('theme').then(window.hgTheme).catch(() => {});

scroll.addEventListener('scroll', updateCompact, { passive: true });
// 和 UserSource.identity() 的前缀对齐。改了那边这里也要改。
const IDENTITY_PREFIX = 'hgsrc:';

const SEARCH_HISTORY_KEY = 'hgpref:search-history';
const searchForm = document.getElementById('search-form');
const searchHistoryPanel = document.getElementById('search-history');
const searchHistoryTags = document.getElementById('search-history-tags');
const searchHistoryClear = document.getElementById('search-history-clear');
// 「我的」那一栏的搜索框搜的是本机片单，不该往搜索历史里塞。
const LIBRARY_ROUTES = ['library', 'settings'];

const ERROR_ICONS = {
  network: '<svg class="error-icon" viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="24" cy="24" r="21"/><path d="m12 24 6-5 6 5 6-5 6 5"/></svg>',
  gone: '<svg class="error-icon" viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="24" cy="24" r="21"/><circle cx="18" cy="21" r="1.2" fill="currentColor" stroke="none"/><circle cx="30" cy="21" r="1.2" fill="currentColor" stroke="none"/><path d="M17 31c2-2.4 4.4-3.6 7-3.6s5 1.2 7 3.6"/></svg>',
  slow: '<svg class="error-icon" viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="24" cy="24" r="21"/><path d="M24 13v11l7 5"/></svg>',
  alert: '<svg class="error-icon" viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="24" cy="24" r="21"/><path d="M24 14v13"/><circle cx="24" cy="33" r="1.2" fill="currentColor" stroke="none"/></svg>'
};

function isRootColumn() { return ['home', 'category', 'library'].includes(state.route); }

window.hgPredictiveBackStart = fromRight => {
  clearPredictivePreview();
  window.HGMotion?.stop();
  if (reducedMotionQuery?.matches || document.getElementById('source-wait').open || !document.getElementById('setup-overlay').hidden || !confirmOverlay.hidden || !unlockOverlay.hidden ||
      window.localDataPageOpen?.() || window.libraryManaging?.() || !searchHistoryPanel.hidden) return false;
  if (state.route === 'detail' && detailCard && confirmOverlay.hidden && unlockOverlay.hidden) {
    detailCard.fromRight = fromRight;
    return detailCard.begin();
  }
  const destination = backDestination();
  const fromDetail = state.route === 'detail' && state.previous?.route === destination && state.previous.pageNode;
  const snapshot = fromDetail ? state.previous : screenSnapshots[destination];
  if (!snapshot?.pageNode || snapshot.pageNode.isConnected || (!fromDetail && snapshot.source !== window.HG_SOURCE_KEY)) return false;
  const preview = document.createElement('div');
  preview.className = 'back-preview';
  preview.setAttribute('aria-hidden', 'true');
  if (state.route === 'detail' || state.route === 'settings') {
    const header = document.querySelector('#app > .app-top').cloneNode(true);
    const settings = header.querySelector('.header-settings');
    settings.hidden = destination !== 'library';
    if (destination === 'library') {
      const input = header.querySelector('.search-input');
      input.placeholder = '搜索历史、喜欢和收藏';
      input.value = state.libraryQuery;
    }
    header.querySelectorAll('[id]').forEach(node => node.removeAttribute('id'));
    preview.appendChild(header);
  }
  const holder = document.createElement('div');
  holder.style.transform = `translateY(${-snapshot.scrollTop}px)`;
  predictiveSourceNode = snapshot.pageNode;
  holder.appendChild(predictiveSourceNode);
  preview.appendChild(holder);
  document.getElementById('app').appendChild(preview);
  preview.querySelectorAll('.film-row,.filter-row,.home-tag-scroll').forEach((row, index) => {
    row.scrollLeft = snapshot.horizontalScroll?.[index] || 0;
  });
  document.getElementById('app').classList.add('predictive-active');
  scroll.style.transition = 'none';
  predictivePreview = preview;
  predictivePreview.fromRight = fromRight;
  return true;
};

window.hgPredictiveBackProgress = progress => {
  if (state.route === 'detail' && detailCard?.phase === 'dragging') {
    detailCard.predictive(Math.max(0, Math.min(1, progress)), detailCard.fromRight);
    return;
  }
  if (!predictivePreview) return;
  pendingPredictiveProgress = Math.max(0, Math.min(1, progress));
  if (predictiveFrame) return;
  predictiveFrame = requestAnimationFrame(() => {
    predictiveFrame = null;
    if (!predictivePreview) return;
    const direction = predictivePreview.fromRight ? -1 : 1;
    scroll.style.transform = `translate3d(${direction * pendingPredictiveProgress * 100}%,0,0)`;
  });
};

window.hgPredictiveBackCancel = () => {
  if (state.route === 'detail' && detailCard?.phase === 'dragging') { detailCard.cancel(); return; }
  if (!predictivePreview) return;
  if (predictiveFrame) cancelAnimationFrame(predictiveFrame);
  predictiveFrame = null;
  scroll.style.transition = 'transform 180ms ease-out';
  scroll.style.transform = 'translate3d(0,0,0)';
  predictiveTimer = setTimeout(clearPredictivePreview, 180);
};

window.hgPredictiveBackCommit = () => {
  if (state.route === 'detail' && detailCard?.phase === 'dragging' && confirmOverlay.hidden && unlockOverlay.hidden) {
    detailCard.close(); return true;
  }
  if (!predictivePreview) return window.hgBack();
  if (predictiveFrame) cancelAnimationFrame(predictiveFrame);
  predictiveFrame = null;
  const direction = predictivePreview.fromRight ? -1 : 1;
  scroll.style.transition = 'transform 150ms ease-out';
  scroll.style.transform = `translate3d(${direction * 100}%,0,0)`;
  predictiveTimer = setTimeout(() => {
    const oldPage = content.firstElementChild;
    if (!window.hgBack()) { clearPredictivePreview(); return; }
    if (content.firstElementChild !== oldPage) { clearPredictivePreview(); return; }
    // 只收自己这一手势的尾：predictivePreview 被新手势换掉后就不再动全局，
    // 否则一次滞留的收尾会把它正在拖的预览一把清掉。
    const previewAtCommit = predictivePreview;
    const settleBack = () => {
      changed.disconnect();
      if (predictivePreview === previewAtCommit) clearPredictivePreview();
    };
    const changed = new MutationObserver(() => {
      if (content.firstElementChild === oldPage) return;
      settleBack();
    });
    changed.observe(content, { childList: true });
    // 兜底断开必须挂局部定时器：predictiveTimer 是共享的，下一次手势的
    // clearPredictivePreview 会把它清掉，这个 observer 就永远没人断开了。
    setTimeout(settleBack, 1500);
  }, 150);
  return true;
};

/**
 * 分类页的静默预热。
 *
 * <p>本地实测（2026-10-19 真机）：同一个分类第二次点进来是 **14~25ms**，第一次是
 * **1679ms**。差的全部是 spider 那一趟网络。也就是说「快」和「慢」的唯一区别是
 * 缓存里有没有这份数据。
 *
 * <p>停留 2.5 秒后只预取相邻两个分类的第一页，避免长分类列表持续占用网络。
 *
 * <p>三条约束：
 * <ul>
 *   <li>只拉当前 tab 的，且跳过还新鲜的缓存；</li>
 *   <li>每拉一个停 400ms，把 spider 那条串行通道让出来 —— 用户这时候点别的，
 *       最多等一次往返，而不是排在一串预取后面；</li>
 *   <li>路线一换（切 tab、离开分类页）立刻停，已经发出去的请求会被世代机制作废。</li>
 * </ul>
 */
let warmupTimer = 0;
let warming = false;

// 详情请求的统一入口：同 id 在飞请求直接复用，成功后**无条件**落缓存 ——
// 原来写缓存在「用户还停在详情页」的判断里，等不及退出来，这次抓取就白跑了，
// 再进去还是从零等。预取（pointerdown）和 goDetail 都走这里。
const detailInflight = new Map();

window.hgBack = () => {
  if (window.HGSetup.minimizeWait()) return true;
  if (!confirmOverlay.hidden) { closeConfirmation(false); return true; }
  const setupOverlayForBack = document.getElementById('setup-overlay');
  if (setupOverlayForBack && !setupOverlayForBack.hidden) { window.HGSetup.close(); return true; }
  if (!unlockOverlay.hidden) { closeUnlock(); return true; }
  if (!searchHistoryPanel.hidden) { hideSearchHistory(); searchInput.blur(); return true; }
  if (state.route === 'settings' && window.closeLocalDataPage?.()) return true;
  if (state.route === 'library' && window.exitLibraryManagement?.()) return true;
  // 播放层是独立的全屏图层，盖在 #content 之上，必须在这里显式收掉，
  // 否则路由已经切走了、播放器还在上面盖着，看着像"返回没反应"。
  if (state.route === 'feed' || document.querySelector('.feed')) return feedClose();
  if (isRootColumn()) return false;
  if (state.route === 'campaign') { restoreScreen(state.campaignReturn); return true; }
  if (state.route === 'source-settings') { restoreScreen(state.sourceReturn); return true; }
  if (state.route === 'player-settings') { restoreScreen(state.playerReturn); return true; }
  if (state.route === 'cover-diagnostics') { restoreScreen(state.coverDiagReturn); return true; }
  if (state.route === 'market') { restoreScreen(state.marketReturn); return true; }
  if (state.route === 'settings') { restoreScreen(state.settingsReturn); return true; }
  if (state.route === 'detail') {
    // 从刷视频竖滑点「进详情」进来的：返回时不是回普通上一页，而是**重拉竖滑续刷到原位**。
    // takeFeedReturnContext 会读落盘快照（抗进程回收），取到就重拉；取不到/null 按普通返回走。
    let savedFeed = null;
    if (typeof takeFeedReturnContext === 'function') savedFeed = takeFeedReturnContext();
    if (savedFeed) {
      // 先把即将被 detailCard.close()/returnFromDetail() 覆盖的详情态收干净，
      // 再由 resumeFeedFromSaved 重拉——openFeedList 内部会设 state.route='feed'。
      if (detailCard) { try { detailCard.dispose(); } catch (ignored) {} detailCard = null; }
      if (resumeFeedFromSaved(savedFeed)) return true;
    }
    if (detailCard) detailCard.close(); else returnFromDetail(); return true;
  }
  if (state.route === 'listing' && state.listing?.kind === 'tag-list') { restoreScreen(state.listingReturn); return true; }
  if (state.route === 'tags') { restoreScreen(state.tagsReturn); return true; }
  if (state.route === 'listing') { goHome(); return true; }
  if (state.route === 'search') { searchInput.value = ''; goHome(); return true; }
  if (state.route !== 'home') { goHome(); return true; }
  return false;
};
window.hgResume = () => {
  cover.retry(true);
  // 从内置播放器（VlcPlayerActivity）回来：把那一场的位置收下、写回进度。
  // 放在这儿而不是只听 visibilitychange：WebView 被 Activity 盖住时
  // document.hidden 经常一直是 false，那条事件根本不发。
  // 这里抛出去会让整个 hgResume 中断，route 就永久停在 'feed' ——
  // 之后每次按返回都只会被 feedClose 拨回详情页，用户看到的就是「返回没反应」。
  let pending;
  try { pending = feedPlayer.resume?.(); } catch (error) { console.log('[resume] 收进度失败：' + (error.message || error)); }
  // 播放全程在原生里，页面这边没有 feed 页可回 —— 退出播放器后落回详情页。
  // 先把 route 归位、清掉「正在打开播放器…」boot 残页，再进 goDetail：
  // goDetail 会把当前屏幕抓成 state.previous，若不先归位，残页会顶掉真正的
  // 返回目标，返回时还原出一屏 boot 残页，和选集来回死循环。
  if (state.route === 'feed' && !document.querySelector('.feed')) {
    feedPlayer.cleanup();
    const back = state.feedReturnId || state.detail?.id;
    if (back && restorePlayerDetail(back, pending)) return;
    state.route = 'detail';
    if (back) goDetail(back); else goHome();
    return;
  }
  if (state.route === 'library' && !window.libraryManaging?.()) goLibrary(state.libraryTab);
  if (state.route === 'home') refreshHomeHistory();
  if (state.route === 'detail' && state.detail) {
    readDetailMarks(state.detail.id);
  }
};

// ---- 竖屏沉浸流：一屏一集，上下滑切换，自动续播 ----
// 播放器逻辑已拆到 feed-player.js；app.js 只保留路由入口，避免主文件继续膨胀。
const feedPlayer = window.HGFeedPlayer.create({
  state, content, api, asArray, esc, icon, toast, readCache,
  bridgeCall,
  // 亮度走原生（CSS 蒙黑只能变暗），清晰度要取 m3u8 文本（页面 fetch 不了）——
  // 两件都要过桥，包一层在这里给播放器用。
  playerCommand,
  renderDetail, goHome, goSourceSettings: () => goSourceSettings(), updateBackEnabled
});

document.getElementById('search-form').addEventListener('submit', event => {
  event.preventDefault();
  const query = searchInput.value.trim();
  searchInput.blur();
  if (LIBRARY_ROUTES.includes(state.route)) {
    state.libraryQuery = query;
    if (state.route === 'library') renderLibrary();
    else goLibrary(state.libraryTab);
    scroll.scrollTop = 0;
    return;
  }
  if (/^[#＃]/.test(query)) goTagQuery(query);
  else if (query) goSearch(query);
});
searchInput.addEventListener('input', () => {
  if (state.route !== 'library') { syncSearchHistory(); return; }
  state.libraryQuery = searchInput.value;
  renderLibrary();
  scroll.scrollTop = 0;
});

// ---- 搜索历史的交互 ------------------------------------------------------
// 焦点进来就弹（框里没字、有历史、不是「我的」那几屏）。
searchInput.addEventListener('focus', showSearchHistory);
// 转屏、系统字体变化之后搜索框的 rect 会变，面板还开着就跟着重新贴一次。
window.addEventListener('resize', () => { if (!searchHistoryPanel.hidden) alignSearchHistory(); });
// 点历史项会先让输入框失焦、键盘收起，此时 click 还能正常派发；所以收起面板
// 认「手指按在哪儿」，不认 blur —— 照 blur 收的话，按下那一刻面板就没了，
// 手指抬起来落在空处，点了没反应。
document.addEventListener('pointerdown', event => {
  if (searchHistoryPanel.contains(event.target) || searchForm.contains(event.target)) return;
  hideSearchHistory();
}, true);
searchHistoryClear.addEventListener('click', () => clearLocalData('search'));
searchHistoryTags.addEventListener('click', event => {
  const button = event.target.closest('button[data-history-word]');
  if (!button) return;
  const word = button.dataset.historyWord || '';
  if (!word) return;
  hideSearchHistory();
  searchInput.value = word;
  searchInput.blur();
  if (/^[#＃]/.test(word)) goTagQuery(word);
  else goSearch(word);
});

document.addEventListener('submit', async event => {
  if (event.target.id === 'source-form') {
    event.preventDefault();
    if (window.HGSetup.resumeWait()) return;
    const input = document.getElementById('source-value');
    const aliasInput = document.getElementById('source-alias');
    const error = document.getElementById('source-error');
    const button = event.target.querySelector('button[type="submit"]');
    if (!input || !button) return;
    const url = input.value.trim();
    const alias = String(aliasInput?.value || '').trim();
    // 一个入口两条路，按后缀分流（规则和理由都在 source-market.js 的 sourceKindOf）。
    // .js 装的是 spider 源码，它不切换源 —— 所以这一步不出重启，只回一句「还差配置」。
    const kind = sourceKindOf(url);
    if (!/^https:\/\//i.test(url)) {
      if (error) { error.textContent = '地址必须以 https:// 开头'; error.hidden = false; }
      return;
    }
    if (kind === 'spider') {
      button.disabled = true;
      button.textContent = '正在安装脚本…';
      const progress = window.HGSetup.showWait('正在安装源脚本');
      let hint = '';
      try {
        const meta = await installSpiderSource(url);
        const name = meta?.name || meta?.id || '源';
        hint = `已安装「${name}」脚本。添加对应的 .json 配置即可使用。`;
        input.value = '';
        toast('已安装脚本 ' + name);
      } catch (problem) {
        hint = '安装失败：' + (problem.message || problem);
      } finally { progress.finish(); }
      if (state.route === 'source-settings') renderSourceSettings();
      // 重画之后必须重新取节点：上面那个 `error` 已经随着旧 DOM 一起被换掉了。
      const fresh = document.getElementById('source-error');
      if (fresh) { fresh.textContent = hint; fresh.hidden = false; }
      const freshButton = document.querySelector('#source-form button[type="submit"]');
      if (freshButton) { freshButton.disabled = false; freshButton.textContent = '确认添加'; }
      return;
    }
    button.disabled = true;
    button.textContent = '正在拉取…';
    if (error) error.hidden = true;
    const progress = window.HGSetup.showWait('正在添加内容源');
    try {
      // 新填进来的地址必然没有本地缓存，这一次一定要等网络（也就这一次）。
      await sourceCommand('use?url=' + encodeURIComponent(url));
      // 备注单独一条指令写：用户可以随时改，且地址本身不认识它。
      // 写失败不该拦住切换 —— 备注只是给人看的。
      if (alias) await sourceCommand('note?url=' + encodeURIComponent(url) + '&value=' + encodeURIComponent(alias)).catch(() => {});
      restartAfterSource(() => {
        if (error) { error.textContent = '已切换，但没能自动重开，请退出后重新打开'; error.hidden = false; }
        button.disabled = false;
        button.textContent = '确认添加';
      });
    } catch (problem) {
      if (error) { error.textContent = problem.message; error.hidden = false; }
      button.disabled = false;
      button.textContent = '确认添加';
    } finally { progress.finish(); }
    return;
  }
  if (event.target.id === 'market-form') {
    event.preventDefault();
    const input = document.getElementById('market-value');
    const error = document.getElementById('market-error');
    const button = event.target.querySelector('button[type="submit"]');
    const url = String(input?.value || '').trim();
    if (!/^https:\/\//.test(url)) {
      if (error) { error.textContent = '地址必须以 https:// 开头'; error.hidden = false; }
      return;
    }
    button.disabled = true; button.textContent = '正在获取…';
    setMarketSource(url);
    state.market = { loading: true };
    renderMarket();
    loadMarket(true).then(cache => {
      state.market = { loading: false, items: cache.items };
      if (state.route === 'market') renderMarket();
    }).catch(failure => {
      state.market = { loading: false, error: failure.message || '获取失败' };
      if (state.route === 'market') renderMarket();
    });
    return;
  }
  const noteForm = event.target.closest('[data-source-note-form]');
  if (noteForm) {
    event.preventDefault();
    await saveSourceNote(noteForm.dataset.sourceNoteForm, noteForm.querySelector('#source-note')?.value);
    return;
  }
});

document.addEventListener('click', async event => {
  const campaignButton = event.target.closest('[data-open-campaign]');
  if (campaignButton) {
    if (campaignButton.closest('.hero') && performance.now() < heroSuppressClickUntil) return;
    const item = activeCampaigns().find(item => item.id === campaignButton.dataset.openCampaign);
    if (item) goCampaign(item);
    return;
  }
  // 必须限定 button：主题偏好在 <html> 上另有一个 data-theme-pref，
  // 但曾经它叫 data-theme-mode，结果 closest() 把每一次点击都匹配到 <html>，
  // 整个应用的点击全被主题切换吞掉。这里再挡一道。
  const themeChoice = event.target.closest('button[data-theme-mode]');
  if (themeChoice) {
    if (themeChoice.getAttribute('aria-checked') !== 'true') setThemeMode(themeChoice.dataset.themeMode);
    return;
  }
  if (event.target.closest('[data-goto-app-update]')) {
    // 这条链已经并成一行了，不用再滚动定位；直接查。
    checkAppUpdate();
    return;
  }
  if (event.target.closest('[data-player-settings]')) { goPlayerSettings(); return; }
  if (event.target.closest('[data-cover-diagnostics]')) { goCoverDiagnostics(); return; }
  const playerSet = event.target.closest('[data-player-set]');
  if (playerSet) {
    const [key, value] = String(playerSet.dataset.playerSet || '').split(':');
    if (key === 'core') savePlayerPrefs({ core: value });
    else if (key === 'decode') savePlayerPrefs({ decode: value });
    else if (key === 'cache') savePlayerPrefs({ cache: Number(value) });
    else if (key === 'autoFallback') savePlayerPrefs({ autoFallback: value === 'on' });
    else if (key === 'feedMode') setFeedModeEnabled(value === '1');
    renderPlayerSettings();
    return;
  }
  if (event.target.closest('[data-add-source],[data-market-use],[data-source-use],[data-source-refetch],[data-source-forget]') && window.HGSetup.resumeWait()) return;
  if (event.target.closest('[data-add-source]')) { window.HGSetup.open(); return; }
  if (event.target.closest('[data-source-settings]')) { goSourceSettings(); return; }
  const fileButton = event.target.closest('[data-source-file]');
  if (fileButton) {
    try {
      const result = await transferSourceFile(fileButton.dataset.sourceFile);
      if (typeof result === 'string') await window.HGSetup.submitScanned(result);
    } catch (error) { toast(error.message || String(error), true); }
    return;
  }
  if (event.target.closest('[data-market]')) { goMarket(); return; }
  if (event.target.closest('[data-market-reload]')) { goMarket(); return; }
  if (event.target.closest('[data-market-change]')) { setMarketSource(''); state.market = null; renderMarket(); return; }
  const marketUse = event.target.closest('[data-market-use]');
  if (marketUse) {
    const url = marketUse.dataset.marketUse;
    marketUse.disabled = true; marketUse.textContent = '正在切换…';
    addSourceFromMarket(url).catch(error => { toast(error.message, true); marketUse.disabled = false; marketUse.textContent = '添加并使用'; });
    return;
  }
  if (event.target.closest('[data-source-forget]')) {
    const dropButton = event.target.closest('[data-source-forget]');
    const dropUrl = dropButton.dataset.sourceForget;
    if (!dropUrl) return;
    const routeAtClick = state.route;
    dropButton.disabled = true;
    try {
      await sourceCommand('forget?url=' + encodeURIComponent(dropUrl));
      await refreshSources();
      // await 期间用户可能已经离开源设置页，别把旧页面盖到新路由上。
      if (state.route === routeAtClick) renderSourceSettings();
      toast('已删除');
    } catch (problem) { toast(problem.message, true); }
    return;
  }
  if (event.target.closest('[data-source-refetch]')) {
    const refetchButton = event.target.closest('[data-source-refetch]');
    const refetchUrl = refetchButton.dataset.sourceRefetch;
    if (!refetchUrl || isFileSource(refetchUrl) || refetchButton.disabled) return;
    refetchButton.disabled = true;
    const status = document.getElementById('source-error');
    if (status) status.hidden = true;
    const progress = window.HGSetup.showWait('正在更新内容源');
    try {
      // 两步，顺序不能反。
      //
      // refresh 是「把服务器上那份重新下下来，只写本地缓存，不动生效那份」——
      // 它本来就是为了后台悄悄更新缓存而写的，单独的它救不了「我现在就要用上」。
      // 跟着的 use 再从缓存取一遍：刚写进去的正好是新的，于是这次切源拿到的
      // 就是新配置，顺带把重启也带了。
      //
      // 想一步到位得给 Java 加个新动作，那要同时改 MainActivity 的 packed-switch
      // 两张表 —— 本工程最容易出事的地方，为这点事不值得。
      await sourceCommand('refresh?url=' + encodeURIComponent(refetchUrl));
      progress.update('正在应用新配置');
      // 配置拉完还得把脚本补上。
      //
      // 爬虫是刻意不随 APK 打包的（SpiderStore 只扫 files/spiders/），所以
      // 「重新拉配置」如果只拉 json，用户拿到的是一份指向不存在脚本的配置 ——
      // 之后每一次内容请求都报「找不到 spider: xxx」，而这个按钮看起来明明成功了。
      //
      // addOneSource 里已经写了「读 web.spider → 下载那份 js → 落盘」那一步，
      // 直接复用它，不另写一份。
      if (window.HGSetup && typeof window.HGSetup.addOneSource === 'function') {
        await window.HGSetup.addOneSource(refetchUrl, progress).catch(() => {});
      }
      await sourceCommand('use?url=' + encodeURIComponent(refetchUrl));
      restartAfterSource(() => {
        toast('已重新拉取，请退出后重新打开', true);
        refetchButton.disabled = false;
      });
    } catch (problem) {
      toast(problem.message || '更新内容源失败', true);
      refetchButton.disabled = false;
    } finally { progress.finish(); }
    return;
  }
  const noteEdit = event.target.closest('[data-source-note]');
  if (noteEdit) {
    state.sourceNote = noteEdit.dataset.sourceNote;
    renderSourceSettings();
    content.querySelector('#source-note')?.focus();
    return;
  }
  if (event.target.closest('[data-source-note-cancel]')) {
    state.sourceNote = '';
    renderSourceSettings();
    return;
  }
  const noteClear = event.target.closest('[data-source-note-clear]');
  if (noteClear) {
    if (noteClear.disabled) return;
    await saveSourceNote(noteClear.dataset.sourceNoteClear, '');
    return;
  }
  if (event.target.closest('[data-source-use]')) {
    const pickButton = event.target.closest('[data-source-use]');
    const pickUrl = pickButton.dataset.sourceUse;
    if (!pickUrl || pickButton.disabled) return;
    pickButton.disabled = true;
    const status = document.getElementById('source-error');
    if (status) status.hidden = true;
    const progress = window.HGSetup.showWait('正在切换内容源');
    try {
      // 走 addOneSource，不是裸 use。
      //
      // 区别只有一件事，但它是致命的：addOneSource 会读新配置里的 web.spider，
      // 把那份脚本装进 SpiderStore。市场里切到一个从没装过脚本的源时，
      // files/spiders/ 下没有对应文件，之后任何内容动作都报
      // 「找不到 spider: xxx」—— 而用户完全不知道「切源」还包含「装脚本」。
      //
      // set 和 use 在 Java 侧走的是同一条 applySource（SourceConfig:957），
      // 所以换走这条路不会丢切换语义。
      if (!isFileSource(pickUrl) && window.HGSetup && typeof window.HGSetup.addOneSource === 'function') {
        const one = await window.HGSetup.addOneSource(pickUrl, progress);
        if (!one || one.ok === false) throw new Error((one && one.error) || '切换失败');
      } else {
        await sourceCommand('use?url=' + encodeURIComponent(pickUrl));
      }
      restartAfterSource(() => {
        toast('已切换，请退出后重新打开', true);
        pickButton.disabled = false;
      });
    } catch (problem) {
      toast(problem.message || '切换内容源失败', true);
      pickButton.disabled = false;
    } finally { progress.finish(); }
    return;
  }
  const nav = event.target.closest('[data-nav]');
  if (nav) { tapDock(nav); return; }
  const libraryTab = event.target.closest('[data-library-tab]');
  if (libraryTab) { state.libraryTab = libraryTab.dataset.libraryTab; renderLibrary(); scroll.scrollTop = 0; return; }
  if (event.target.closest('[data-all-history]')) { state.libraryQuery = ''; goLibrary('history'); return; }
  const continueCard = event.target.closest('[data-continue-id]');
  if (continueCard) { resumeFromHome(continueCard.dataset.continueId).catch(error => toast(error.message || '续播失败，请重试', true)); return; }
  const historyCard = event.target.closest('[data-history-id]');
  if (historyCard) {
    const id = historyCard.dataset.historyId;
    const episode = Math.max(1, Number(historyCard.dataset.historyEpisode) || 1);
    Promise.resolve(resumeEpisode(id, episode, historyCard.dataset.historyCompleted === 'true'))
      .catch(error => toast(error.message || '打开失败，请重试', true));
    return;
  }
  if (event.target.closest('[data-all-tags]')) { goTags(); return; }
  const tagChoice = event.target.closest('[data-tag-slug]');
  if (tagChoice) { goTag(tagChoice.dataset.tagSlug, tagChoice.dataset.tagName); return; }
  const sub = event.target.closest('[data-sub]');
  if (sub) { goCategory(state.tab, Number(sub.dataset.sub), !!sub.closest('#compact-category')); return; }
  const featured = event.target.closest('[data-hero-play],[data-hero-save]');
  if (featured) {
    if (performance.now() < heroSuppressClickUntil || state.route !== 'home') return;
    const item = homeSlides()[Number(featured.closest('.hero-slide').dataset.index)];
    if (!item || String(item.id) !== featured.value) return;
    if (featured.hasAttribute('data-hero-save')) {
      const entry = toggleMark(bookmark, item.id, item, false);
      syncHeroMark();
      entry.done?.then(syncHeroMark);
    } else if (feedModeEnabled()) openFeedFrom('home', featured.value);
    else playFeatured(featured.value);
    return;
  }
  const card = event.target.closest('[data-open-id]');
  if (card?.dataset.openId) {
    if (card.closest('.hero') && performance.now() < heroSuppressClickUntil) return;
    // 刷视频模式开启：点列表/首页/分类/搜索里的卡片 → 进抖音式全屏竖滑（拉起原生），
    // 起点定位到被点的这条。开关关闭时维持现状：进详情（点开=单集/整剧连播）。
    if (feedModeEnabled()) {
      const browseKind = state.route === 'home' ? 'home'
        : state.route === 'category' ? 'category'
        : state.route === 'listing' ? 'listing'
        : state.route === 'search' ? 'search' : '';
      if (browseKind) { openFeedFrom(browseKind, card.dataset.openId); return; }
    }
    goDetail(card.dataset.openId, card); return;
  }
  // 搜索页的分类胶囊取消了（见 renderSearch 的注释）：它跟搜索词无关，
  // 而且过滤是靠标题正则猜的。按分类找东西走「全部类型」。
  const slide = event.target.closest('[data-slide]');
  if (slide) { const target = Number(slide.dataset.slide); changeBanner(target, target > bannerIndex() ? 1 : -1); return; }
  if (event.target.closest('[data-back]')) { window.hgBack(); return; }
  const episode = event.target.closest('[data-episode]');
  if (episode) { feedFrom(state.detail?.id ?? state.sourceItem?.id, Number(episode.dataset.episode)); return; }
  if (event.target.closest('[data-play]')) { playDetailDefault(); return; }
  const mark = event.target.closest('[data-like]') ? like : event.target.closest('[data-bookmark]') ? bookmark : null;
  if (mark) {
    if (!state.detail) return;
    return toggleMark(mark, state.detail.id, state.detail, true).done;
  }
  if (event.target.closest('[data-retry-category]')) { allowCatalogProbe(); state.category.error = false; loadMoreCategory(); return; }
  const more = event.target.closest('[data-more]');
  if (more) { openListing(more.dataset.more); return; }
  if (event.target.closest('[data-retry-listing]')) { allowCatalogProbe(); state.listing.error = false; loadMoreListing(); return; }
  const retry = event.target.closest('[data-retry]');
  if (retry) { performRetry(retry.dataset.retry); return; }
  if (event.target.closest('[data-check-update]')) { checkAppUpdate(); return; }
  if (event.target.closest('[data-download-update]')) { downloadAppUpdate(); return; }
  const backup = event.target.closest('[data-backup]');
  if (backup) return transferLocalData(backup.dataset.backup);
  const clear = event.target.closest('[data-clear]');
  if (clear) return clearLocalData(clear.dataset.clear);
  const reset = event.target.closest('[data-factory-reset]');
  if (reset) {
    if (!reset.disabled) runFactoryReset(reset);
    return;
  }
});

let heroTouch;
let heroSuppressClickUntil = 0;
// 预取：手指按下的瞬间就发详情请求。click 要等抬起、等合成，这一个提前量
// 通常有一两百毫秒；滑列表时顺手按到的卡片，详情页点进去就是秒开。
// 已有缓存或在飞的请求直接跳过，不浪费流量。
content.addEventListener('pointerdown', event => {
  const id = event.target.closest('[data-open-id]')?.dataset.openId
    ?? event.target.closest('[data-history-id]')?.dataset.historyId;
  if (!id || readCache(`detail:${id}`) || detailInflight.has(String(id))) return;
  fetchDetail(id).catch(() => {});
}, { capture: true, passive: true });
content.addEventListener('touchstart', event => {
  if (!event.target.closest('.hero') || event.touches.length !== 1) return;
  stopBannerAuto();
  const touch = event.touches[0];
  heroTouch = { x: touch.clientX, y: touch.clientY, moved: false };
}, { passive: true });
content.addEventListener('touchmove', event => {
  if (!heroTouch || !event.touches.length) return;
  const touch = event.touches[0];
  heroTouch.moved ||= Math.abs(touch.clientX - heroTouch.x) > 10 || Math.abs(touch.clientY - heroTouch.y) > 10;
}, { passive: true });
content.addEventListener('touchend', event => {
  if (!heroTouch) return;
  const touch = event.changedTouches[0];
  const move = touch.clientX - heroTouch.x;
  const vertical = touch.clientY - heroTouch.y;
  if (heroTouch.moved || Math.abs(move) > 10 || Math.abs(vertical) > 10) heroSuppressClickUntil = performance.now() + 400;
  heroTouch = null;
  scheduleBannerAuto();
  if (Math.abs(move) < 55 || Math.abs(move) <= Math.abs(vertical) || !isBannerRoute()) return;
  const count = bannerSlides().length;
  if (!count) return;
  const direction = move < 0 ? 1 : -1;
  changeBanner((bannerIndex() + direction + count) % count, direction);
}, { passive: true });
content.addEventListener('touchcancel', () => {
  if (!heroTouch) return;
  heroTouch = null; heroSuppressClickUntil = performance.now() + 400;
  scheduleBannerAuto();
}, { passive: true });

api('app-version').then(info => {
  // 2026-10-31 起返回 {version, debug}（debug 给「封面诊断」入口做显隐）。
  // 兼容只返回版本号字符串的宿主。
  const payload = (info && typeof info === 'object') ? info : { version: info };
  appVersion = String(payload.version || '');
  window.__hgDebugBuild = Boolean(payload.debug);
  const label = content.querySelector('.app-version-text');
  if (label) label.textContent = `版本 v${appVersion}`;
  // debug 构建补渲染设置页：首画时 app-version 多半还没回来，诊断行会缺席。
  if (window.__hgDebugBuild && state.route === 'settings') renderSettingsKeepScroll();
}).catch(() => {});
// 只等本机状态读取，不等待用户操作。
contentReady
  .then(() => (window.HGSetup ? window.HGSetup.ensure() : undefined))
  .then(() => {
      document.getElementById('app').classList.toggle('no-source', !!window.HGSetup?.unconfigured);
      renderDock();
      migrateSearchHistory().catch(error => toast('旧搜索历史导入失败：' + error.message, true));
      refreshSources().catch(() => {});
    })
    .then(() => startHome())
  .catch(error => renderError(error, 'home'));

// ---- 卡片铺满：数据不足一屏时撑开，避免右侧留白 ----
// 布局是「固定 2 行 + 横向滚动、每列 106px」，412px 宽能排 3 列。
// 「精选推荐」这类区块如果只返回 4 条，就只占 2 列，右边空掉一块。
// 这里在「撑满后每格仍不小于原尺寸」时才加 is-fit 让它铺开；列数够多时保持原样滚动。
let filmFitTimer = 0;
if (content) {
  // 只监听子节点增删，不监听属性，否则自身加的 class 会把回调再触发一遍
  const fitHome = () => { if (state.route === 'home') scheduleFilmFit(); };
  new MutationObserver(fitHome).observe(content, { childList: true, subtree: true });
  window.addEventListener('resize', fitHome);
  fitHome();
}

// 内容缓存跟数据来源绑定：换接口版本时把整批旧缓存丢掉，避免旧结构渲染出错。
const DATA_SOURCE_VERSION = 'api-v3';
try {
  if (localStorage.getItem('hgpref:dataver') !== DATA_SOURCE_VERSION) {
    localStorage.setItem('hgpref:dataver', DATA_SOURCE_VERSION);
    const stale = [];
    for (let index = 0; index < localStorage.length; index += 1) {
      const name = localStorage.key(index);
      if (name && name.startsWith(CACHE_PREFIX)) stale.push(name);
    }
    stale.forEach(name => localStorage.removeItem(name));
    api('clear-content-cache').catch(() => {});
  }
} catch (error) {}
