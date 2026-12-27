'use strict';

function homeItems(data) {
  return [...asArray(data?.featured), ...asArray(data?.homepageRecommend), ...asArray(data?.homepageNewest),
          ...asArray(data?.recommend?.items), ...asArray(data?.newest?.items)];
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
