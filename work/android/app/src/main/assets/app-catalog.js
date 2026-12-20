'use strict';

// ── 列表校正：网格页在乱写，拿详情页盖一遍 ──────────────────────────────
//
// 2026-10-18：老源 的首页/分类页每张卡上有三个 id（href 里的 viewkey、
// 容器 id `playvthumb_<n>`、封面 `thumb/<n>.jpg`），三个一致才靠得住。实测
// 一页 40 张卡里 12 个 viewkey 重复出现，同一个链接挂三四个不同封面，点进去
// 是另一部 —— 站点故意给爬虫的迷魂阵（搜索页反而干净，两次渲染 0 变化）。
//
// 所以不指望网格页：先照它把图铺出来，再拿每条自己的详情页把标题/封面盖掉。
// 只补「这次新见到的 id」，同一批 id 一次请求；拉过的详情在 Java 侧进缓存，
// 第二次进同一页零成本。失败就保留原值 —— 校正失败最多是回到站点的原样，
// 不能让一张卡把整页拖住。
// id → 详情页真值。**按 id 存，不按「这次请求过没」记** —— 同一个 id 会同时出现在
// 首页和分类页的两个数组里（两个不同对象），只记「请求过」的话，第二个列表永远
// 补不上（真机踩到：首页补好了，切到高清 tab 又变回假封面）。
const reconciledFixes = new Map();
// 试过一次「源没有 reconcile 能力」就记住，别再对同一个源反复问。
// 不为这个加一套能力协商：一次失败的调用换来本会话的静默，够了。
const reconcileUnsupported = new Set();
// REST 那条路（下面 else 分支）拼 `/api/reconcile` 时用的是**纯路径**，要靠源的
// origin 才能变成地址。2026-10-16 起允许「origin 留空、paths 全写绝对地址」这种
// 配置形态（接口开在另一个域名的那类源），这种源拼不出来，OkHttp 当场抛
//   Expected URL scheme 'http' or 'https' but no scheme was found for /api/reconcile?ids=…
// 线上跨 2.0.21 / 2.0.23 / 2.0.26 三个版本都在报（56 条 / 5 台），而且每次进网格页
// 重报一遍 —— 因为它既不是「源没有实现 xxx」（进不了 reconcileUnsupported），
// 又是个确定性失败。这类源的卡片错位校正本来就不该走这条路，直接关掉。
let restReconcileBroken = false;

// ── 校正结果落盘 ────────────────────────────────────────────────
//
// 校正很贵：真机上单条详情要 5-6 秒，一页 24 条哪怕并发 8 也要近 20 秒。
// 只在内存里记，冷启动一次就白干一次；用户每次开 App 都得等那 20 秒。
//
// 存 localStorage，按源分区（不同源的 id 可能撞车，老源 是纯数字 viewkey）。
// 加时间戳，超过 7 天整份丢掉 —— 同一个 viewkey 的标题基本不变，但站点的片子
// 会下架、会被投稿者改标题，留太久就会拿一份过期真值盖掉新的正确值。
const RECONCILE_TTL_MS = 7 * 24 * 3600 * 1000;
const RECONCILE_LIMIT = 400;
let reconcileStoreLoaded = '';

function reconcileStoreKey() {
  return 'hgreconcile:' + (spiderIdOf() || 'default') + ':' + cacheScope();
}

function loadReconcileStore() {
  const key = reconcileStoreKey();
  if (reconcileStoreLoaded === key) return;
  reconcileStoreLoaded = key;
  reconciledFixes.clear();
  restReconcileBroken = false;
  try {
    const raw = localStorage.getItem(reconcileStoreKey());
    if (!raw) return;
    const box = JSON.parse(raw);
    if (!box || !box.savedAt || Date.now() - box.savedAt > RECONCILE_TTL_MS) {
      localStorage.removeItem(reconcileStoreKey());
      return;
    }
    Object.keys(box.items || {}).forEach((id) => {
      const fix = box.items[id];
      if (fix && (fix.title || fix.cover)) reconciledFixes.set(id, fix);
    });
  } catch (error) {
    // 存储坏了就当成空 —— 校正失败最多是回到站点的原样，不影响主流程。
  }
}

function saveReconcileStore() {
  try {
    const entries = [...reconciledFixes.entries()].slice(-RECONCILE_LIMIT);
    const items = {};
    entries.forEach(([id, fix]) => { items[id] = fix; });
    localStorage.setItem(reconcileStoreKey(), JSON.stringify({ savedAt: Date.now(), items }));
  } catch (error) {
    // 超配额就放弃这次写入，内存里那份照样生效。
  }
}

function homeItems(data) {
  return [...asArray(data?.featured), ...asArray(data?.homepageRecommend), ...asArray(data?.homepageNewest),
          ...asArray(data?.recommend?.items), ...asArray(data?.newest?.items)];
}
// 把手上的真值套到这批 item 上，返回改了几个字段。
function applyFixes(items) {
  let touched = 0;
  asArray(items).forEach(item => {
    const fix = item && reconciledFixes.get(item.id);
    if (!fix) return;
    if (fix.title && fix.title !== item.title) { item.title = fix.title; touched += 1; }
    if (fix.cover && fix.cover !== item.cover) { item.cover = fix.cover; touched += 1; }
    if (fix.badge && !item.episodeLabel) { item.episodeLabel = fix.badge; touched += 1; }
  });
  return touched;
}
async function reconcileCards(items, onPatched) {
  // 网格页的标题/封面会错位，用详情页盖一遍。
  //
  // ── 2026-10-19 改：spider 源也要校正 ──────────────────────────────
  //
  // 这里原来有一句 `if (spiderIdOf()) return;`，理由写得很像回事：「spider 的
  // 卡片是它自己从详情页里取的 id，一上来就是真的」。**那句话是错的。**
  // 旧播放器的 parseCards 是从网格页抠 href + 标题 + <img src>，和 Java 时代
  // 一模一样，站点那套迷魂阵原样回来了：
  //
  //   列表卡  viewkey=1536834169  标题「调教07母狗…」  封面 thumb/1252773.jpg
  //   详情页  viewkey=1536834169  标题「怪兽酒馆…」    封面 thumb/1252788.jpg
  //   真身    viewkey=1514471335  标题「调教07母狗…」  封面 thumb/1252737.jpg
  //
  // 也就是标题和封面被挂到了第三个 viewkey 上，点进去就是「货不对版」。
  // 实测 5 条里错 2 条，不是偶发。
  //
  // 现在：源里实现了 reconcile 才问（能力集自报，见 spiderMetaOf）；一次调用、
  // 源内用 netAll 并发拉详情（Java 侧线程池，8 并发，24 条约 7 秒）。
  // 逐条走 bridge 的老路不能要 —— 一次 detail 调用的开头就要重捡一次游客标记，
  // 24 条等于 24 倍请求量。
  loadReconcileStore();
  const list = asArray(items).filter(item => item && item.id);
  if (!list.length) return;
  // 已经校正过的 id 立刻套一遍（不花请求，也不等网络）
  const touchedFirst = applyFixes(list);
  if (touchedFirst && typeof onPatched === 'function') onPatched();

  const missing = [...new Set(list.map(item => item.id))].filter(id => !reconciledFixes.has(id)).slice(0, 30);
  if (!missing.length || netCoolingDown() || document.hidden) return;

  const token = routeToken, source = window.HG_SOURCE_KEY;
  const active = () => token === routeToken && source === window.HG_SOURCE_KEY;
  const deadline = performance.now() + 2500;
  let fixed = [];
  if (spiderIdOf()) {
    const spiderId = spiderIdOf();
    // 源里实现了 reconcile 才问。**开关不再写在配置里**（`web.reconcile`）：
    // 那是把源的实现细节漏到了源配置的结构里，而配置是给人填参数用的。
    // 能力集里有没有这个函数，才是这件事本身。
    if (reconcileUnsupported.has(spiderId)) return;
    try {
      const info = await spiderMetaOf(spiderId, deadline, 'background');
      if (!active() || netCoolingDown() || document.hidden) return;
      if (info.caps.length && info.caps.indexOf('reconcile') < 0) return;
      const timeoutMs = remainingBudget(deadline);
      const payload = await bridgeCall('spider', {
        op: 'call', id: spiderId, cap: 'reconcile', args: { ids: missing }, timeoutMs, priority: 'background'
      }, timeoutMs);
      fixed = asArray(payload && payload.items);
    } catch (error) {
      const why = String((error && error.message) || error);
      // **超时不能记成「源不支持」**：超时是网络或预算问题，下一次可能就通了，
      // 记住它等于这一会话再也不校正，用户会一直看到错卡。
      if (why.indexOf('没有实现') >= 0) reconcileUnsupported.add(spiderId);
      console.log('[reconcile] ' + spiderId + ' 本轮没校正：' + why);
      return;                       // 整批失败：什么都不记，下次进来还能重试
    }
  } else {
    // 源没有 origin（paths 全写绝对地址那种）就拼不出地址，见 restReconcileBroken。
    if (restReconcileBroken) return;
    let data = null;
    try {
      const timeoutMs = remainingBudget(deadline);
      const reply = await bridgeCall('detail', { id: '/api/reconcile?ids=' + encodeURIComponent(missing.join(',')), timeoutMs, priority: 'background' }, timeoutMs);
      const result = typeof reply === 'string' ? JSON.parse(reply) : reply;
      data = (result && (result.data || result)) || null;
    } catch (error) {
      const why = String((error && error.message) || error);
      // 这个错误是配置形态决定的，不是网络抖动 —— 重试只会一遍遍刷同一条。
      if (active() && (why.indexOf('no scheme was found') >= 0 || why.indexOf('Expected URL scheme') >= 0)) {
        restReconcileBroken = true;
      }
      return;                       // 整批失败：什么都不记（除非上面那条确定性的）
    }
    fixed = asArray(data && data.items);
  }
  if (!active() || !fixed.length) return;
  fixed.forEach(entry => { if (entry && entry.id) reconciledFixes.set(entry.id, entry); });
  saveReconcileStore();
  const touched = applyFixes(list);
  if ((touched || fixed.length) && typeof onPatched === 'function') onPatched();
}

function filmInfo(item) {
  return item.episodeLabel || asArray(item.tags).slice(0, 2).join(' · ') || '打开详情';
}

function itemCard(item) {
  const id = esc(item.id);
  const title = esc(item.title || '影片');
  const info = esc(filmInfo(item));
  return `<button class="film-card" type="button" data-open-id="${id}" aria-label="查看${title}">
    <span class="poster loading"><span class="poster-letter">${esc(String(item.title || '影片').slice(0, 1))}</span><img data-cover="${esc(item.cover || '')}" alt=""><span class="poster-score" ${item.score ? '' : 'hidden'}>${esc(item.score || '')}</span></span>
    <span class="film-title">${title}</span><span class="film-info">${info}</span></button>`;
}

function section(title, kind) {
  return `<section class="film-section" data-section="${kind}"><div class="section-heading"><h2>${esc(title)}</h2><button class="more" data-more="${kind}" type="button">更多 ${icon('arrow')}</button></div><div class="film-row"></div></section>`;
}

// 校正会原地改 item，保留上次显示值，不能按对象引用判断。
function filmValues(item) {
  return [String(item.id), item.cover || '', item.title || '影片', filmInfo(item), item.score || ''];
}

function appendFilmCards(grid, items, images) {
  if (!items.length) return;
  const batch = document.createElement('template');
  batch.innerHTML = items.map(itemCard).join('');
  if (images) batch.content.querySelectorAll('img[data-cover]').forEach(image => images.push(image));
  grid.appendChild(batch.content);
  if (grid.filmValues) items.forEach(item => grid.filmValues.push(filmValues(item)));
}

function patchFilmCards(grid, items, images) {
  if (!grid.filmValues || grid.filmValues.length !== grid.children.length) {
    grid.textContent = '';
    grid.filmValues = [];
  }
  const old = grid.filmValues;
  if (old.length && !items.some((item, i) => String(item.id) === old[i]?.[0])) {
    grid.textContent = '';
    old.length = 0;
  }
  while (old.length > items.length) { grid.lastElementChild.remove(); old.pop(); }
  for (let i = 0; i < old.length; i++) {
    const next = filmValues(items[i]);
    if (next.every((value, j) => value === old[i][j])) continue;
    const card = grid.children[i];
    const [id, url, title, info, score] = next;
    if (id !== old[i][0]) {
      card.outerHTML = itemCard(items[i]);
      if (images) images.push(grid.children[i].querySelector('img'));
    } else {
      if (url !== old[i][1]) {
        // 旧请求的失败回调会操作原图，换图节点隔离回调，保留卡片和焦点。
        const poster = card.querySelector('.poster');
        const image = document.createElement('img');
        image.alt = '';
        image.dataset.cover = url;
        poster.className = 'poster loading';
        poster.querySelector('img').replaceWith(image);
        if (images) images.push(image);
      }
      card.setAttribute('aria-label', '查看' + title);
      patchText(card.querySelector('.poster-letter'), String(title).slice(0, 1));
      patchText(card.querySelector('.film-title'), title);
      patchText(card.querySelector('.film-info'), info);
      const badge = card.querySelector('.poster-score');
      badge.hidden = !score;
      patchText(badge, score);
    }
    old[i] = next;
  }
  if (items.length > old.length) appendFilmCards(grid, items.slice(old.length), images);
}
function homeTagBar() {
  const ui = siteUi();
  // 首页「按类型浏览」那排。publicPopularTags 是给公开源用的，popularTags 是
  // 更早的一版字段；两份都空就只剩「全部类型」一个按钮（不是错误，只是空）。
  const choices = (ui.publicPopularTags && ui.publicPopularTags.length)
    ? ui.publicPopularTags : (ui.popularTags || []);
  return `<nav class="home-tags" aria-label="按类型浏览"><button type="button" class="all-tags-link" data-all-tags="1">全部类型 ${icon('arrow')}</button>
    <div class="home-tag-scroll">${choices.map(([slug, name]) => `<button type="button" class="home-tag" data-tag-slug="${esc(slug)}" data-tag-name="${esc(name)}">${esc(name)}</button>`).join('')}</div></nav>`;
}

function homeSignature(data) {
  return JSON.stringify([asArray(data.featured), asArray(data.homepageRecommend), asArray(data.homepageNewest), asArray(data.recommend?.items), asArray(data.newest?.items)]
    .map(list => list.map(item => [filmValues(item), item.description, item.episodeLabel])));
}
function listSignature(data) {
  return JSON.stringify(asArray(data.items).map(filmValues));
}

function activeCampaigns() {
  return [];
}
function campaignArtwork(item) {
  return new URL(item.artwork, 'https://appassets.androidplatform.net/assets/').href;
}
function homeSlides() {
  const featured = asArray(state.home?.featured);
  const videos = featured.length ? featured : asArray(state.home?.recommend?.items).slice(0, 5);
  return [...activeCampaigns().map(item => ({ ...item, kind: 'campaign', cover: '' })), ...videos];
}
function campaignSlide(item, index, count) {
  return '<div class="hero-slide hero-campaign" data-index="' + index + '">'
    + '<img class="hero-image campaign-image" src="' + esc(campaignArtwork(item)) + '" alt="">'
    + '<button class="hero-cover-button" type="button" data-open-campaign="' + esc(item.id) + '" aria-label="查看国庆庆祝页"></button>'
    + '<div class="hero-copy"><h2>' + esc(item.title) + '</h2><p>' + esc(item.description || '').split('\n').join('<br>') + '</p>'
    + '<button class="hero-action" type="button" data-open-campaign="' + esc(item.id) + '">' + esc(item.button || '查看庆祝页') + '</button></div>'
    + '<span class="campaign-date">' + esc(item.dateLabel || '') + '</span>'
    + '<div class="hero-index"><b>' + String(index + 1).padStart(2, '0') + '</b> / ' + String(count).padStart(2, '0') + '</div></div>';
}
function goCampaign(item) {
  state.campaignReturn = captureScreen();
  ++routeToken;
  setRoute('campaign');
  state.campaign = item;
  content.innerHTML = '<article class="campaign-page"><button class="campaign-back" type="button" data-back>' + icon('back') + ' 返回首页</button>'
    + '<section class="campaign-poster"><img src="' + esc(campaignArtwork(item)) + '" alt="">'
    + '<div><h1>' + esc(item.title) + '</h1><p>' + esc(item.description || '').split('\n').join('<br>') + '</p><span>' + esc(item.dateLabel || '') + '</span></div></section>'
    + '<section class="campaign-message"><h2>共庆好时光</h2><p>' + esc(item.message || '') + '</p><button type="button" data-back>返回首页</button></section></article>';
  scroll.scrollTop = 0;
}
function isBannerRoute() { return state.route === 'home' || state.route === 'category'; }
function bannerSlides() { return state.route === 'category' ? asArray(state.category?.items).slice(0, 5) : homeSlides(); }
function bannerIndex() { return state.route === 'category' ? state.categoryBanner : state.banner; }
function restoreBannerIndex() {
  const index = Number(content.querySelector('.hero-slide:last-child')?.dataset.index || 0);
  if (state.route === 'category') state.categoryBanner = index;
  else if (state.route === 'home') state.banner = index;
}
function categorySlide(item, index, count) {
  return `<div class="hero-slide" data-index="${index}"><img class="hero-image" data-cover="${esc(item.cover || '')}" alt=""><button class="hero-cover-button" type="button" data-open-id="${esc(item.id)}" aria-label="查看${esc(item.title)}详情"></button><div class="hero-shade"></div><div class="category-spotlight-copy"><h2>${esc(item.title)}</h2><button type="button" data-open-id="${esc(item.id)}">查看作品 ${icon('arrow')}</button></div><div class="hero-index"><b>${String(index + 1).padStart(2, '0')}</b> / ${String(count).padStart(2, '0')}</div></div>`;
}
function stopBannerAuto() {
  clearTimeout(bannerTimer);
  bannerTimer = null;
}
function scheduleBannerAuto() {
  stopBannerAuto();
  if (window.matchMedia?.('(prefers-reduced-motion: reduce)').matches) return;
  if (!isBannerRoute() || document.hidden || bannerSlides().length < 2 || !content.querySelector('.hero')) return;
  bannerTimer = setTimeout(() => {
    bannerTimer = null;
    if (!isBannerRoute() || document.hidden) return;
    const count = bannerSlides().length;
    if (content.querySelector('.hero:focus-within') || scroll.scrollTop > 360) { scheduleBannerAuto(); return; }
    if (count > 1) changeBanner((bannerIndex() + 1) % count, 1, true);
  }, 6500);
}
document.addEventListener('visibilitychange', () => {
  if (document.hidden) stopBannerAuto();
  else scheduleBannerAuto();
});
async function playFeatured(id) {
  const token = routeToken + 1, source = window.HG_SOURCE_KEY;
  const pending = goDetail(id);
  if (state.detailLoading || !detailEpisodes().length) await pending;
  if (!currentDetail(id, token, source) || state.detailLoading || !detailEpisodes().length) return;
  state.playerDetail = { id, source, top:0 };
  feedPlayer.open(id);
}
function syncHeroMark() {
  if (state.route !== 'home') return;
  content.querySelectorAll('[data-hero-save]').forEach(button => {
    const saved = markState(bookmark, button.value);
    button.setAttribute('aria-pressed', String(saved));
    button.setAttribute('aria-label', saved ? '取消收藏' : '收藏');
    button.disabled = !!bookmark.entries.get(button.value)?.writing;
  });
}
function heroSlide(item, index, count) {
  if (!count) return '';
  if (item.kind === 'campaign') return campaignSlide(item, index, count);
  return `<div class="hero-slide" data-index="${index}"><img class="hero-image" data-cover="${esc(item.cover || '')}" alt=""><button class="hero-cover-button" type="button" data-open-id="${esc(item.id || '')}" aria-label="查看${esc(item.title || '作品')}详情"></button><div class="hero-shade"></div>
    <div class="hero-copy"><h2>${esc(item.title || '为你推荐')}</h2><p>${esc(item.episodeLabel || item.description || '')}</p>
    <div class="hero-actions"><button class="hero-action" data-hero-play value="${esc(item.id)}" type="button">${icon('play')} 播放</button>
    <button type="button" data-hero-save value="${esc(item.id)}" aria-label="收藏">${icon('star')}</button>
    <button type="button" data-open-id="${esc(item.id)}">详情 ${icon('arrow')}</button></div></div></div>`;
}
async function changeBanner(targetIndex, direction, automatic = false) {
  const slides = bannerSlides();
  const route = state.route, token = routeToken;
  const hero = content.querySelector('.hero');
  const currentRoute = () => hero.parentNode === content.firstElementChild && state.route === route && routeToken === token && !document.hidden;
  if (!isBannerRoute() || !hero || !slides.length || bannerChanging || targetIndex === bannerIndex()) return;
  stopBannerAuto();
  bannerChanging = true;
  let incoming = null;
  try {
    const item = slides[targetIndex];
    const renderSlide = route === 'category' ? categorySlide : heroSlide;
    const markup = renderSlide(item, targetIndex, slides.length);
    // 没有封面就别去问桥。adapters.js 的选集适配器会给条目 cover: ''，而
    // cover.get('') 会一路走到 Java 的 coverUrl('') —— 它当场抛「无效封面地址：」
    // （冒号后面是空的），被记成一次失败。线上 13 台设备 15 条就是这么来的，
    // 每轮 banner 重报一遍（ms 只有 0~3ms，压根没到网络）。
    const data = item.kind === 'campaign'
      ? campaignArtwork(item)
      : (item.cover ? await cover.get(item.cover) : '');
    if (!currentRoute()) return;
    const latest = bannerSlides();
    if (latest.length !== slides.length || renderSlide(latest[targetIndex], targetIndex, latest.length) !== markup) return;
    const template = document.createElement('template');
    template.innerHTML = markup;
    incoming = template.content.firstElementChild;
    incoming.slideMarkup = markup;
    const image = incoming.querySelector('img');
    if (data && image) image.src = data;
    incoming.style.transform = `translateX(${direction > 0 ? 100 : -100}%)`;
    hero.appendChild(incoming);
    syncHeroMark();
    if (data && image?.decode) await image.decode();
    if (!currentRoute()) { incoming.remove(); return; }
    if (data && image && route === 'home' && item.kind !== 'campaign') cover.applyPalette(image);
    const current = hero.querySelector('.hero-slide:not(:last-child)');
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    incoming.classList.add('animating');
    current.classList.add('animating');
    incoming.style.transform = 'translateX(0)';
    current.style.transform = `translateX(${direction > 0 ? -100 : 100}%)`;
    await new Promise(resolve => setTimeout(resolve, 330));
    current.remove();
    incoming.classList.remove('animating');
    incoming.style.transform = '';
    if (currentRoute()) {
      if (route === 'category') state.categoryBanner = targetIndex;
      else state.banner = targetIndex;
    }
    updateBannerDots(hero.nextElementSibling, targetIndex);
  } catch (error) {
    incoming?.remove();
    hero.querySelectorAll('.hero-slide').forEach(slide => { slide.classList.remove('animating'); slide.style.transform = ''; });
    if (!automatic && currentRoute()) toast('封面加载失败，请重试', true);
  }
  finally { bannerChanging = false; scheduleBannerAuto(); }
}
function updateBannerDots(dots, index) {
  Array.from(dots.children).forEach((dot, i) => {
    dot.classList.toggle('active', i === index);
    dot.setAttribute('aria-pressed', String(i === index));
  });
}
function continueWatchingMarkup() {
  const items = asArray(state.library?.progress).filter(sameSource).slice(0, 6);
  if (!items.length) return '';
  return `<section class="continue-section"><div class="section-heading"><h2>继续观看</h2><button type="button" class="more" data-all-history="1">全部历史 ${icon('arrow')}</button></div><div class="continue-strip film-row">${items.map(continueCardMarkup).join('')}</div></section>`;
}
function continueCardMarkup(item) {
  const episode = Math.max(1, Number(item.episode) || 1);
  const total = Number(item.episodeCount) || 0;
  const episodes = detailEpisodes(readCache(`detail:${item.id}`)?.data || null);
  const target = episodes.includes(episode) ? window.HGFeedPlayer.episodeTarget(episodes, episode, item.completed) : null;
  const seconds = Math.floor(Math.max(0, Number(item.position) || 0) / 1000);
  const time = `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`;
  const percent = item.completed ? 100 : item.duration > 0 ? Math.min(100, Math.floor(seconds * 100000 / item.duration)) : 0;
  return `<button type="button" class="continue-card" data-continue-id="${esc(item.id)}" aria-label="${esc(item.title)}，${target?.action || '继续观看'}">
      <span class="continue-poster poster loading"><span class="poster-letter">${esc(String(item.title || '影片').slice(0, 1))}</span><img data-cover="${esc(item.cover || '')}" alt=""></span>
      <span class="continue-copy"><strong>${esc(item.title || '影片')}</strong><span>已看到第 ${episode} 集${total ? ` · 共 ${total} 集` : ''}</span><span class="continue-time">${item.completed ? '本集已看完' : `上次看到 ${time}`}</span></span>
      <span class="continue-action">${icon('play')}${target?.action || (item.completed ? '继续看' : '续播')}</span>
      <span class="resume-meter" aria-hidden="true"><i style="width:${percent}%"></i></span>
    </button>`;
}
function updateContinueWatching(loadImages = true) {
  syncHeroMark();
  const host = content.querySelector('.home-continue');
  if (!host) return;
  const markup = continueWatchingMarkup();
  if (host.continueMarkup === markup) return;
  host.innerHTML = markup;
  host.continueMarkup = markup;
  if (loadImages) host.querySelectorAll('img[data-cover]').forEach(cover.loadInto);
}
async function refreshHomeHistory() {
  if (window.HGSetup?.unconfigured) return;
  const token = routeToken, source = window.HG_SOURCE_KEY;
  try {
    if (!await loadLibrary() || token !== routeToken || source !== window.HG_SOURCE_KEY) return;
    if (state.route === 'home') updateContinueWatching();
  } catch (_) { }
}
async function resumeFromHome(id) {
  const item = asArray(state.library?.progress).find(row => sameSource(row) && String(row.id) === id);
  if (!item) return;
  return resumeEpisode(id, item.episode, item.completed);
}

function patchBanner(page, slides, index, images) {
  const category = state.route === 'category';
  let hero = page.querySelector('.hero');
  const dots = page.querySelector('.hero-dots');
  const markup = category ? (slides.length ? categorySlide(slides[index], index, slides.length) : '')
    : heroSlide(slides[index] || {}, index, slides.length);
  if ((hero.lastElementChild?.slideMarkup || '') !== markup) {
    // 旧轮播可能还在等解码，换掉容器使旧回调失效。
    if (hero.firstElementChild) {
      const replacement = hero.cloneNode(false);
      hero.replaceWith(replacement);
      hero = replacement;
    }
    hero.innerHTML = markup;
    if (markup) hero.firstElementChild.slideMarkup = markup;
    const image = hero.querySelector('img[data-cover]');
    if (images && image) images.push(image);
  }
  if (hero.hidden !== !markup) hero.hidden = dots.hidden = !markup;
  if (dots.children.length !== slides.length) {
    dots.innerHTML = slides.map((_, i) => `<button type="button" data-slide="${i}" aria-label="第 ${i+1} 张海报"></button>`).join('');
  }
  dots.hidden = slides.length < 2;
  updateBannerDots(dots, index);
  const urls = slides.map(item => item.cover).filter(Boolean);
  const key = JSON.stringify(urls);
  if (page.preloadedSlides !== key) {
    page.preloadedSlides = key;
    urls.forEach(url => cover.get(url).catch(() => {}));
  }
}

function hydrateCatalog(page, images) {
  // 跨路由期间封面观察器已转给别页，重挂时要接管未加载的旧图。
  if (!images) cover.hydrate();
  else if (images.length) cover.hydrateList(images, 6);
  page.catalogToken = routeToken;
  scheduleBannerAuto();
}

function renderHome() {
  if (state.route !== 'home') return;
  const data = state.home;
  if (!data) { renderSkeleton(); return; }
  const slides = homeSlides();
  const index = Math.min(state.banner, Math.max(0, slides.length - 1));
  state.banner = index;
  const tags = homeTagBar();
  let page = content.querySelector('.home-page');
  if (!page) {
    content.innerHTML = `<div class="home-page"><div class="hero" data-hero="1"></div><div class="hero-dots"></div>
      ${tags}<div class="home-continue"></div>${section('精选推荐', 'recommend')}${section('最新上架', 'newest')}</div>`;
    page = content.firstElementChild;
  } else if (page.tagMarkup !== tags) page.querySelector('.home-tags').outerHTML = tags;
  page.tagMarkup = tags;
  const images = page.catalogToken === routeToken ? [] : null;
  patchBanner(page, slides, index, images);
  updateContinueWatching(Boolean(images));
  for (const [kind, preferred] of [['recommend', data.homepageRecommend], ['newest', data.homepageNewest]]) {
    const items = asArray(preferred).length ? preferred : asArray(data[kind]?.items).slice(0, 12);
    const host = page.querySelector(`[data-section="${kind}"]`);
    if (host.hidden !== !items.length) host.hidden = !items.length;
    patchFilmCards(host.querySelector('.film-row'), items, images);
  }
  hydrateCatalog(page, images);
}

function renderTags() {
  const tags = asArray(state.tags?.items);
  // ── 2026-10-17 修：非 private 模式原来**不看配置** ──────────────────
  //
  // 原代码：
  //   const sections = （曾经按双态分叉，现在只剩配置这一条）
  //
  // 而当时的双态判断只对内置源成立。
  // 于是**所有用户自带源**都被按死在那一对短剧/漫剧上：配置里写了什么
  // tagGroups 都没用，标签的 group 只要不是 short/comic 就一个都渲染不出来。
  //
  // 症状极具误导性：接口明明拿到了 240 个标签（右上角就写着「240 个标签」），
  // 页面却是空的，而且不报错 —— 正是站点配置参考里警告过的那种静默失败。
  //
  // 现在的顺序：**配置优先**。只有配置里没写 tagGroups 时才退回内置分组，
  // 这样黄果那套和旧的短剧/漫剧源行为不变。
  const configured = siteUi().tagGroups || [];
  // 配置里没写组就空着 —— 下面那段「数据里出现的组按需补上」会把它们捡回来，
  // 分组标题用 GROUP_TITLE 兜底。原来这里默认塞「短剧类型 / 漫剧类型」，
  // 那是内置源的分组词汇，对别的源是错的。
  const base = configured;
  // **数据里出现的组必须都能渲染。** 配置是「这份源有哪些组」的声明，但源是会
  // 变的（老源 就是：标签页列的是站点分类栏，组名叫 category，而它那份
  // user-source.json 是更早的版本生成的，里面根本没有 tagGroups）。只按配置
  // 渲染的结果是「10 个标签」写在标题上、页面一片空 —— 数字对、内容没有，
  // 最难查的那种。所以配置里没声明的组按数据补上，标题用通用名。
  const GROUP_TITLE = { popular: '热门', story: '题材', setting: '场景', plot: '玩法',
                        style: '外貌', relationship: '关系', other: '其他', cms: '分类',
                        category: '分类', short: '短剧类型', comic: '漫剧类型', hanime: '里番' };
  const declared = new Set(base.map(([id]) => id));
  const extra = [...new Set(tags.map(tag => tag.group || 'other'))]
    .filter(group => !declared.has(group))
    .map(group => [group, GROUP_TITLE[group] || '其他']);
  const sections = [...base, ...extra];
  const groups = sections.map(([id, title]) => {
    const members = tags.filter(tag => tag.group === id);
    if (!members.length) return '';
    return `<section class="tags-group"><h2>${esc(title)}</h2><div class="tags-grid">${members.map(tag => {
      const name = String(tag.name || tag.slug);
      const size = name.length > 8 ? 'wide' : name.length > 4 ? 'medium' : '';
      return `<button type="button" class="tag-choice ${size}" data-tag-slug="${esc(tag.slug)}" data-tag-name="${esc(name)}">${esc(name)}</button>`;
    }).join('')}</div></section>`;
  }).join('');
  content.innerHTML = `<div class="tags-page"><div class="tags-heading"><button type="button" data-back="1" aria-label="返回上一页">${icon('back')}</button><h1>全部类型</h1><span>${tags.length} 个标签</span></div>
    <p class="tags-intro">点选标签，发现相关作品</p>${groups}</div>`;
}

function refreshMissingImages(items) {
  const byId = new Map(items.filter(item => item?.id && item?.cover).map(item => [String(item.id), item.cover]));
  content.querySelectorAll('[data-open-id]').forEach(button => {
    const image = button.querySelector('img[data-cover]') || button.closest('.hero-slide,.category-spotlight')?.querySelector('img[data-cover]');
    // 这个局部别叫 cover —— 会遮住模块级那个 cover 对象（第 80 行），
    // 于是下面 cover.loadInto 变成「对字符串取属性」，抛 TypeError。
    // 症状极具误导性：首页接口明明 200，界面上却弹「内容更新失败，正在显示缓存」。
    const url = byId.get(button.dataset.openId);
    if (!image || !url || image.naturalWidth > 0 || image.dataset.loading === '1') return;
    image.dataset.cover = url;
    if (Date.now() >= Number(image.dataset.retryAfter || 0)) cover.observe(image);
  });
}

function categoryId() {
  const ids = siteUi().categoryIds || {};
  return (ids[state.tab] || [])[subIndex(state.tab)];
}
// 分类页顶部那根「滚动时收成一条」的紧凑头，是内置私密源的双分区产物。
// 双态拆掉之后它没有触发条件了，留两个空函数是为了不动调用点（renderCategory
// 和 scroll 监听都在用）——真要复用得先想清楚它对单分区的源是什么语义。
function compactMarkup() { return ''; }
function updateCompact() { compact.classList.remove('visible'); }

function renderCategory(keepCompact = false) {
  const tabs = categoryTabs();
  const sub = subIndex(state.tab);
  const items = asArray(state.category?.items);
  const slides = items.slice(0, 5);
  const banner = Math.min(state.categoryBanner, Math.max(0, slides.length - 1));
  state.categoryBanner = banner;
  // 分类多于两个时挂 `many`：CSS 那边 .segmented 是写死的两列网格（黄果就两个），
  // 塞八个进去会塌成四行、高度还卡在 51px，于是盖住下面的卡片。
  // 挂上类之后改成横向滚动，两个的源看起来跟原来一模一样。
  // 一个 tab 底下有多个分类才需要这排切换器。原来它只在「私密态」渲染，
  // 于是苹果CMS 那种一个 tab 挂四十多个分类的源永远切不到别的分类。
  // 副标题只有配置给了才画（见 categoryLead）；加载中画骨架卡，不是一片空白。
  //
  // 原来加载时这里是「已显示 0 部」+ 空网格 + 一行「正在加载…」—— 一屏全黑，
  // 用户唯一能判断「它在动」的就是那行小字。骨架至少有形状：6 张海报位在那儿
  // 呼吸，用户知道「这一屏马上有东西」。
  const leadText = categoryLead();
  const loading = !state.category;
  let page = content.querySelector('.category-page');
  if (!page) {
    content.innerHTML = `<div class="category-page"><div class="category-head"></div>
      <div class="hero category-spotlight category-carousel"></div><div class="hero-dots"></div>
      <section class="category-section"><div class="section-heading"><h2></h2><span class="category-count"></span></div>
      <div class="search-grid category-grid"></div><div class="category-footer"></div></section></div>`;
    page = content.firstElementChild;
  }
  const head = page.querySelector('.category-head');
  const heading = `<h1>${esc(categoryTitle())}</h1>${leadText ? `<p>${esc(leadText)}</p>` : ''}`;
  if (page.heading !== heading) { head.innerHTML = heading; page.heading = heading; }
  const tabKey = JSON.stringify(tabs);
  if (page.tabKey !== tabKey) {
    page.querySelector('.segmented')?.remove();
    if (tabs.length > 1) head.insertAdjacentHTML('afterend', `<div class="segmented${tabs.length > 2 ? ' many' : ''}" role="tablist">${tabs.map((name, i) => `<button type="button" role="tab" data-sub="${i}" aria-selected="${i === sub}" class="${i === sub ? 'selected' : ''}">${esc(name)}</button>`).join('')}</div>`);
    page.tabKey = tabKey;
  } else if (tabs.length > 1 && page.querySelector('[aria-selected="true"]')?.dataset.sub !== String(sub)) {
    applySubSelection(sub);
  }
  patchText(page.querySelector('.category-section h2'), `${tabs[sub] ?? ''}作品`);
  patchText(page.querySelector('.category-count'), loading ? '正在加载…' : `已显示 ${items.length} 部`);
  const images = page.catalogToken === routeToken ? [] : null;
  patchBanner(page, slides, banner, images);
  const grid = page.querySelector('.category-grid');
  grid.classList.remove('is-stale');
  if (loading) {
    if (!page.loading) grid.innerHTML = skeletonCards(6);
    grid.filmValues = null;
  } else patchFilmCards(grid, items, images);
  if (keepCompact && (!images || page.loading)) scroll.scrollTop = 150;
  page.loading = loading;
  state.compactHeld = keepCompact;
  page.classList.toggle('is-collapsed', keepCompact);
  updateCompact();
  updateCategoryFooter();
  hydrateCatalog(page, images);
  scheduleCategoryWarmup();
}

function categoryFooter() {
  const category = state.category;
  // 壳刚画出来、数据还没到：这时候上面已经是骨架卡 + 「正在加载…」了，
  // 这里再写一句就是同一个词在一屏里出现两次。留空比重复好。
  if (!category) return '';
  if (category?.error) return '<button type="button" data-retry-category="1">加载失败，点击重试</button>';
  if (category?.loading) return '<span role="status">正在加载更多…</span>';
  if (category?.refreshing) return '<span role="status">正在更新列表…</span>';
  if (category?.nextPage) return '<span class="category-sentinel" aria-hidden="true"></span>';
  return '<span>已经到底了</span>';
}

function observeCategoryEnd() {
  categoryObserver?.disconnect();
  const category = state.category;
  if (state.route !== 'category' || !category?.nextPage || category.loading || category.refreshing || category.error) return;
  const sentinel = content.querySelector('.category-sentinel');
  if (!sentinel) return;
  if (!categoryObserver) {
    categoryObserver = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) loadMoreCategory();
    }, { root: scroll, rootMargin: '0px 0px 320px 0px' });
  }
  categoryObserver.observe(sentinel);
}

function updateCategoryFooter() {
  const footer = content.querySelector('.category-footer');
  if (!footer) return;
  const markup = categoryFooter();
  if (footer.footerMarkup !== markup) { footer.innerHTML = markup; footer.footerMarkup = markup; }
  observeCategoryEnd();
}
