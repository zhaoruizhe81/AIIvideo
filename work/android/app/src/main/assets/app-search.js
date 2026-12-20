/**
 * 搜索历史与搜索页：历史读写、面板渲染、搜索页外壳与加载态。
 *
 * <p>2026-10-23 从 app.js 拆出。app.js 4280 行、236 个顶层声明，其中 2435 行没有
 * 一条分节线，改一处得全文搜。这里只搬**顶层函数声明** —— 它们靠提升生效，
 * 搬走不改变任何加载期行为；顶层 `const` 与立即执行的语句仍留在 app.js。
 *
 * <p>classic script，不是模块：函数仍落在同一个全局作用域里，调用点一行没动。
 * app.html 里这七块排在 app.js 之前。
 */
'use strict';

let searchMigration;
let searchRevision = 0;
let searchWrites = Promise.resolve();

// 老版本的搜索词没有来源。首次启动时交给当前源，原生用迁移标记保证重试幂等。
function migrateSearchHistory() {
  if (window.HGSetup?.unconfigured) return Promise.resolve();
  if (!searchMigration) searchMigration = (async () => {
    const raw = localStorage.getItem(SEARCH_HISTORY_KEY);
    if (!raw) return;
    const old = JSON.parse(raw);
    if (!Array.isArray(old)) throw new Error('旧搜索历史格式有误');
    const items = old.filter(word => typeof word === 'string' && word.trim());
    if (await api('migrate-search', { items }) !== true) throw new Error('旧搜索历史未导入');
    localStorage.removeItem(SEARCH_HISTORY_KEY);
  })().catch(error => { searchMigration = null; throw error; });
  return searchMigration;
}

function paintSearchHistory(words) {
  // 用 data-* 带回原词，不放 textContent 里 —— 词里可能有引号或 & ，esc 转义之后
  // 读回来还是原文。按钮的可见文字也走 esc，长词由 CSS 截断加省略号。
  searchHistoryTags.innerHTML = words.map(word => `<button type="button" data-history-word="${esc(word)}">${esc(word)}</button>`).join('');
  return words.length;
}

function alignSearchHistory() {
  const rect = searchForm.getBoundingClientRect();
  searchHistoryPanel.style.left = rect.left + 'px';
  searchHistoryPanel.style.width = rect.width + 'px';
  searchHistoryPanel.style.right = 'auto';   // 有 width 了，right 得让位
  searchHistoryPanel.style.top = (rect.bottom + 8) + 'px';
}

async function showSearchHistory() {
  if (LIBRARY_ROUTES.includes(state.route)) return;
  if (searchInput.value.trim()) return;
  const revision = ++searchRevision;
  try {
    await searchWrites;
    await migrateSearchHistory();
    const words = await api('search-history');
    if (revision !== searchRevision || searchInput.value.trim() || document.activeElement !== searchInput) return;
    if (!Array.isArray(words)) throw new Error('记录格式有误');
    if (!paintSearchHistory(words)) { hideSearchHistory(); return; }
    alignSearchHistory();
    searchHistoryPanel.hidden = false;
    updateBackEnabled();
  } catch (error) {
    if (revision === searchRevision) toast('搜索历史读取失败：' + error.message, true);
  }
}

function hideSearchHistory() {
  ++searchRevision;
  if (!searchHistoryPanel.hidden) {
    searchHistoryPanel.hidden = true;
    updateBackEnabled();
  }
}

function writeSearchHistory(action, args) {
  const operation = searchWrites.then(async () => {
    await migrateSearchHistory();
    if (await api(action, args) !== true) throw new Error('记录未更新');
  });
  searchWrites = operation.catch(error => console.warn('[搜索历史]', error.message));
  return operation;
}

function recordSearchHistory(query) {
  const word = String(query || '').trim();
  if (!word) return;
  return writeSearchHistory('save-search', { query:word }).catch(error => toast('搜索历史保存失败：' + error.message, true));
}

function syncSearchHistory() {
  if (searchInput.value.trim()) { hideSearchHistory(); return; }
  if (document.activeElement === searchInput) showSearchHistory();
}

function renderSearch() {
  // 搜索结果就是搜索结果，**不带分类胶囊**。
  //
  // 这里原来有一排写死的过滤条：黄果源那套「成人短剧 / 成人漫剧 / AI换脸 / AI魔改」，
  // 别的源换成「短剧 / 漫剧」。两个问题：
  //
  //   ① 它跟搜索词毫无关系。搜「爱」也照样挂在标题下面，看起来像「你搜的结果被
  //      这几类分好了」。
  //   ② 那个过滤是拿标题猜的 —— `/AI\s*换脸/.test(标题)`、`/漫剧/.test(标题)`。
  //      猜错的结果是「少了几个结果」，不报错；用户只会觉得「搜索不全」。
  //      而用户自带的 spider 源每家分类都不一样，写死一份必然对不上。
  //
  // 要按分类找东西有「全部类型」，那里列的是源自己的分类。搜索只负责搜索。
  const items = asArray(state.search?.items);
  let page = content.querySelector('.search-page');
  const images = page ? [] : null;
  if (!page) {
    content.innerHTML = '<div class="search-page"><h1>搜索结果</h1><p></p><div class="search-status"></div><div class="search-grid"></div><div class="empty-state">没有找到匹配的影片</div></div>';
    page = content.firstElementChild;
  }
  const status = searchFeedback();
  if (status !== page.feedback) {
    page.querySelector('.search-status').innerHTML = status;
    page.feedback = status;
  }
  patchText(page.querySelector('p'), `${state.query} · ${items.length} 部作品`);
  const grid = page.querySelector('.search-grid');
  grid.hidden = !items.length;
  page.querySelector('.empty-state').hidden = !!items.length;
  patchFilmCards(grid, items, images);
  if (!images) cover.hydrate();
  else if (images.length) cover.hydrateList(images, 6);
}

function searchFeedback() {
  if (state.searchPending) return '<div class="search-feedback" role="status" aria-live="polite"><span class="search-spinner" aria-hidden="true"></span><span>正在更新搜索结果…</span></div>';
  if (state.searchError) return `<div class="search-feedback search-feedback--error" role="status"><span>更新失败，当前显示缓存结果</span><button type="button" data-retry="search">重试</button></div>`;
  return '';
}

function renderSearchLoading() {
  content.innerHTML = `<section class="search-loading" role="status" aria-live="polite" aria-busy="true"><span class="search-spinner search-spinner--large" aria-hidden="true"></span><h1>正在搜索…</h1><p>${esc(state.query)}</p></section>`;
}
