/**
 * 详情拉取与播放器衔接，外加分类页的翻页。
 *
 * <p>2026-10-23 从 app.js 拆出。app.js 4280 行、236 个顶层声明，其中 2435 行没有
 * 一条分节线，改一处得全文搜。这里只搬**顶层函数声明** —— 它们靠提升生效，
 * 搬走不改变任何加载期行为；顶层 `const` 与立即执行的语句仍留在 app.js。
 *
 * <p>classic script，不是模块：函数仍落在同一个全局作用域里，调用点一行没动。
 * app.html 里这七块排在 app.js 之前。
 */
'use strict';

function feedCleanup() { feedPlayer.cleanup(); }

function feedClose() { return feedPlayer.close(); }

function feedFrom(videoId, episode, previewStart) {
  if (state.route !== 'detail' || state.detailLoading || !detailEpisodes().includes(Number(episode))) return;
  state.playerDetail = { id: String(videoId), source: window.HG_SOURCE_KEY, top: scroll.scrollTop };
  feedPlayer.open(videoId, episode, previewStart);
}

function detailPreviewPoint(episodes) {
  const saved = state.feedReturnContext;
  if (!saved || saved.id !== String(state.detail?.id) || saved.source !== (window.HG_SOURCE_KEY || '')
      || saved.episode !== 1 || !episodes.includes(1) || !Number.isSafeInteger(saved.position) || saved.position < 1000
      || !(saved.at <= Date.now() && Date.now() - saved.at <= FEED_RETURN_TTL)) return 0;
  return saved.position;
}

function playDetailPreview() {
  const start = detailPreviewPoint(detailEpisodes());
  if (!start) { toast('预览记录已过期，请重新选集'); renderDetail(); return; }
  feedFrom(state.detail.id, 1, start);
}

function detailEpisodes(data = state.detail) {
  const rows = asArray(data?.episodes);
  return rows.length ? window.HGFeedPlayer.episodeNumbers(rows) : [];
}

function detailTarget(episodes) {
  let latest;
  for (const episode of episodes) {
    const row = state.detailProgress?.get(episode);
    if (!row || (!row.completed && !(row.position > 5000))) continue;
    const at = Number(row.updatedAt || 0), last = Number(latest?.updatedAt || 0);
    if (!latest || at > last || (at === last && episode > Number(latest.episode))) latest = row;
  }
  return window.HGFeedPlayer.episodeTarget(episodes, latest?.episode, latest?.completed);
}

function currentDetail(id, token, source) {
  return routeToken === token && state.route === 'detail' && String(state.detail?.id) === String(id)
    && source === window.HG_SOURCE_KEY;
}

async function readDetailProgress(id, queue, pending) {
  const token = routeToken, source = window.HG_SOURCE_KEY;
  const request = {};
  state.detailProgressRequest = request;
  const active = () => state.detailProgressRequest === request && currentDetail(id, token, source);
  try {
    if (pending) await pending;
    if (!active()) return;
    const rows = await api('episode-progress', { id: String(id) });
    if (!active()) return;
    if (!Array.isArray(rows)) throw new Error('逐集进度格式无效');
    state.detailProgress = new Map(rows.map(row => [Number(row.episode), row]));
  } catch (error) {
    console.warn('[detail] 读取进度失败', error);
  } finally {
    if (active()) {
      state.detailProgressRequest = null;
      const draw = () => { if (currentDetail(id, token, source)) renderDetail(); };
      if (queue) queue(draw); else draw();
    }
  }
}

function playDetailDefault() {
  const episodes = detailEpisodes();
  if (state.detailProgressRequest || !episodes.length) return;
  feedFrom(state.detail.id, detailTarget(episodes).episode);
}

async function resumeEpisode(id, episode, completed) {
  const token = routeToken + 1, source = window.HG_SOURCE_KEY;
  const refreshing = goDetail(id, null, episode);
  // 命中上次观看的集数即可播放。缓存缺集时，只有刷新成功才能判断下架。
  if (currentDetail(id, token, source) && !state.detailLoading && detailEpisodes().includes(Number(episode))) {
    feedFrom(id, window.HGFeedPlayer.episodeTarget(detailEpisodes(), episode, completed).episode);
    refreshing.catch(error => console.warn('[detail] 续播刷新失败', error));
    return;
  }
  const refreshed = await refreshing;
  if (!currentDetail(id, token, source) || state.detailLoading) return;
  const episodes = detailEpisodes();
  if (!episodes.length) return;
  if (!episodes.includes(Number(episode))) {
    if (refreshed) toast('上次观看的集数已下架，请重新选集', true);
    return;
  }
  feedFrom(id, window.HGFeedPlayer.episodeTarget(episodes, episode, completed).episode);
}

function restorePlayerDetail(back, pending) {
  const saved = state.playerDetail;
  if (!saved || saved.id !== String(back) || saved.source !== window.HG_SOURCE_KEY
      || String(state.detail?.id) !== saved.id || !detailEpisodes().length) return false;
  state.playerDetail = null;
  state.route = 'detail';
  state.detailLoading = false;
  const written = Promise.resolve(pending).catch(error => console.warn('[detail] 收进度失败', error));
  if (state.previous?.route === 'library') {
    // 用户可能在写回结束前就返回历史列表，等写完再取一次片单。
    written.then(() => {
      if (saved.source === window.HG_SOURCE_KEY && (state.route === 'library' || state.route === 'detail')) refreshLibrary();
    });
  }
  readDetailProgress(back, null, written);
  renderDetail();
  scroll.scrollTop = saved.top;
  readDetailMarks(back);
  return true;
}

// 分页只追加，刷新首屏会换掉数组。索引跟随数组释放，不写入缓存或快照。
const categoryItemIds = new WeakMap();

async function loadMoreCategory() {
  const category = state.category;
  if (state.route !== 'category' || !category?.nextPage || category.loading || category.refreshing || category.error) return;
  const token = routeToken;
  const source = window.HG_SOURCE_KEY;
  const next = category.nextPage;
  const id = categoryId();
  const active = () => token === routeToken && state.category === category && state.route === 'category'
    && categoryId() === id && source === window.HG_SOURCE_KEY;
  category.loading = true;
  updateCategoryFooter();
  try {
    const page = await api('category', { id, page: next });
    if (!active()) return;
    let existing = categoryItemIds.get(category.items);
    if (!existing) {
      existing = new Set(category.items.map(item => String(item.id)));
      categoryItemIds.set(category.items, existing);
    }
    const added = asArray(page.items).filter(item => {
      const itemId = String(item.id);
      if (existing.has(itemId)) return false;
      existing.add(itemId);
      return true;
    });
    window.HGFeed?.notePage(added, next);
    category.items.push(...added);
    category.nextPage = page.items?.length && page.nextPage > next ? page.nextPage : null;
    const grid = content.querySelector('.category-grid');
    if (grid && added.length) {
      const images = [];
      appendFilmCards(grid, added, images);
      cover.hydrateList(images, 8);
    }
    const count = content.querySelector('.category-count');
    if (count) count.textContent = `已显示 ${category.items.length} 部`;
  } catch (error) {
    if (active()) category.error = true;
  } finally {
    category.loading = false;
    if (source === window.HG_SOURCE_KEY && state.category === category && state.route === 'category') updateCategoryFooter();
  }
}
