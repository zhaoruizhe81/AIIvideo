'use strict';

// 每个内容源使用独立的页面会话。喜欢、收藏分别按视频 id 跟踪读取和写入。
const bookmark = { action:'bookmark', list:'bookmarks', flag:'bookmarked', label:'收藏', entries:new Map() };
const like = { action:'like', list:'likes', flag:'liked', label:'喜欢', entries:new Map() };
let libraryRevision = 0;

function markValue(mark, value) {
  const on = typeof value === 'object' ? value?.[mark.flag] : value;
  if (typeof on !== 'boolean') throw new Error(`${mark.label}状态无效`);
  return on;
}

function savedInLibrary(mark, key) {
  return asArray(state.library?.[mark.list]).some(item => String(item.id) === key);
}

function markState(mark, id) {
  const key = String(id);
  const entry = mark.entries.get(key);
  return entry ? entry.on : savedInLibrary(mark, key);
}

function showDetailMark(mark, key, on, queue) {
  if (state.route !== 'detail' || String(state.detail?.id) !== key || state[mark.flag] === on) return;
  state[mark.flag] = on;
  const token = routeToken;
  const draw = () => {
    if (token === routeToken && state.route === 'detail' && String(state.detail?.id) === key) renderDetail();
  };
  if (queue) queue(draw); else draw();
}

function repaintLibrary() {
  if (state.route === 'library') renderLibrary();
  if (state.route === 'settings') renderSettingsKeepScroll();
  if (state.route === 'home') updateContinueWatching();
}

async function loadLibrary() {
  const revision = ++libraryRevision;
  state.libraryLoading = true;
  let data;
  try {
    data = await api('library');
    if (!Array.isArray(data?.progress) || !Array.isArray(data?.bookmarks) || !Array.isArray(data?.likes)) throw new Error('片单数据不完整');
  } catch (error) {
    if (revision !== libraryRevision) return false;
    state.libraryError = error.message || '读取失败';
    throw error;
  } finally {
    if (revision === libraryRevision) state.libraryLoading = false;
  }
  if (revision !== libraryRevision) return false;
  state.libraryError = '';
  state.library = data;
  for (const mark of [bookmark, like]) {
    const ids = new Set(data[mark.list].map(item => String(item.id)));
    mark.entries.forEach((entry, key) => {
      if (!entry.writing) mark.entries.set(key, { on: ids.has(key) });
    });
    if (state.detail) showDetailMark(mark, String(state.detail.id), markState(mark, state.detail.id));
  }
  return true;
}

function refreshLibrary() {
  return loadLibrary().then(applied => { if (applied) repaintLibrary(); return applied; }, () => {
    repaintLibrary();
    return false;
  });
}

function invalidateLibrary(list) {
  ++libraryRevision;
  state.libraryLoading = false;
  for (const mark of [bookmark, like]) {
    if (list && list !== mark.list) continue;
    mark.entries.clear();
    state[mark.flag] = false;
  }
  if (!list) state.library = null;
  else if (state.library) state.library[list] = [];
  if (state.route === 'detail' && state.detail) renderDetail();
}

function initDetailMarks(id) {
  state.bookmarked = markState(bookmark, id);
  state.liked = markState(like, id);
}

function readDetailMarks(id, queue) {
  readMark(bookmark, id, queue);
  readMark(like, id, queue);
}

function readMark(mark, id, queue) {
  const key = String(id);
  const previous = mark.entries.get(key);
  if (previous?.writing || previous?.reading) return;
  const entry = { on: markState(mark, key), reading: true };
  mark.entries.set(key, entry);
  api(mark.action + '-state', {id:key}).then(value => {
    if (mark.entries.get(key) !== entry) return;
    entry.on = markValue(mark, value);
    entry.reading = false;
    showDetailMark(mark, key, entry.on, queue);
    if (state.library && savedInLibrary(mark, key) !== entry.on) refreshLibrary();
  }).catch(error => {
    if (mark.entries.get(key) !== entry) return;
    mark.entries.delete(key);
    if (state.route === 'detail' && String(state.detail?.id) === key) toast(`${mark.label}状态读取失败：${error.message}`, true);
  });
}

function toggleMark(mark, id, item, fromDetail) {
  const key = String(id);
  const current = mark.entries.get(key);
  // 原生执行的是翻转，重复派发会翻回去。未确认时共用同一次写入。
  if (current?.writing) return current;
  const before = markState(mark, key);
  const entry = { on: !before, writing: true };
  const token = routeToken;
  mark.entries.set(key, entry);
  showDetailMark(mark, key, entry.on);
  entry.done = (async () => {
    let failure;
    try {
      if (!item) item = await api('detail', {id:key});
      if (mark.entries.get(key) !== entry) return;
      entry.on = markValue(mark, await api(mark.action, item));
    } catch (error) {
      failure = error;
      entry.on = before;
    }
    if (mark.entries.get(key) !== entry) return;
    entry.writing = false;
    ++libraryRevision;
    state.libraryLoading = false;
    if (!failure && state.library) {
      const list = asArray(state.library[mark.list]).filter(row => String(row.id) !== key);
      if (entry.on) list.unshift({ ...item, id:key, addedAt:Date.now() });
      state.library[mark.list] = list;
    }
    showDetailMark(mark, key, entry.on);
    if (state.library) repaintLibrary(); else refreshLibrary();
    if (fromDetail && token === routeToken && state.route === 'detail' && String(state.detail?.id) === key) {
      toast(failure ? `${mark.label}操作失败：${failure.message}` : (entry.on ? '已' : '已取消') + mark.label, Boolean(failure));
    }
  })();
  return entry;
}

// VlcPlayerActivity 用 evaluateJavascript 同步取布尔值。轮询期间保留乐观值，
// Ready 单独表示已确认或已回滚，重复查询不会再次发起读取。
function feedMarkReady(mark, id) {
  const entry = mark.entries.get(String(id));
  return Boolean(entry && !entry.reading && !entry.writing);
}
function feedMarkState(mark, id) {
  if (!mark.entries.has(String(id))) readMark(mark, id);
  return markState(mark, id);
}
function warmFeedMarks(mark, items, startIndex) {
  const start = Math.max(0, Number(startIndex) || 0);
  asArray(items).slice(start, start + 6).forEach(item => {
    if (item?.id != null) feedMarkState(mark, item.id);
  });
}
function toggleFeedMark(mark, id) {
  const key = String(id);
  const item = asArray(state.feedContext?.items).find(row => String(row.id) === key);
  return toggleMark(mark, key, item && { id:key, title:item.title || '', cover:item.cover || '',
    source:item.source || window.HG_SOURCE_KEY || '' }, false).on;
}
window.__hgFeedBookmarkReady = id => feedMarkReady(bookmark, id);
window.__hgFeedBookmarkState = id => feedMarkState(bookmark, id);
window.__hgFeedToggleBookmark = id => toggleFeedMark(bookmark, id);
window.__hgFeedWarmBookmarks = (items, start) => warmFeedMarks(bookmark, items, start);
window.__hgFeedLikeReady = id => feedMarkReady(like, id);
window.__hgFeedLikeState = id => feedMarkState(like, id);
window.__hgFeedToggleLike = id => toggleFeedMark(like, id);
window.__hgFeedWarmLikes = (items, start) => warmFeedMarks(like, items, start);
