'use strict';

// AppStore 按账号和字符串 id 存储。换账号或清空时丢弃条目，旧回包凭对象身份失效。
const bookmarkEntries = new Map();
let accountGeneration = 0;
let libraryRevision = 0;

function bookmarkValue(value) {
  return Boolean(value && typeof value === 'object' ? value.bookmarked : value);
}

function savedInLibrary(key) {
  return asArray(state.library?.bookmarks).some(item => String(item.id) === key);
}

function bookmarkState(id) {
  const key = String(id);
  const entry = bookmarkEntries.get(key);
  return entry ? entry.on : savedInLibrary(key);
}

function showDetailBookmark(key, on, queue) {
  if (state.route !== 'detail' || String(state.detail?.id) !== key || state.bookmarked === on) return;
  state.bookmarked = on;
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
  const data = await api('library');
  if (!data || revision !== libraryRevision) return false;
  state.library = data;
  const ids = new Set(asArray(data.bookmarks).map(item => String(item.id)));
  // 片单是全量快照，包含取消收藏的信息。进行中的切换仍等原生确认。
  bookmarkEntries.forEach((entry, key) => {
    if (!entry.writing) bookmarkEntries.set(key, { on: ids.has(key) });
  });
  if (state.detail) showDetailBookmark(String(state.detail.id), bookmarkState(state.detail.id));
  return true;
}

function refreshLibrary() {
  return loadLibrary().then(applied => { if (applied) repaintLibrary(); return applied; });
}

function invalidateBookmarks() {
  ++libraryRevision;
  bookmarkEntries.clear();
  state.bookmarked = false;
}

function changeLibraryAccount() {
  ++accountGeneration;
  invalidateBookmarks();
  state.library = null;
  if (state.route === 'detail' && state.detail) {
    renderDetail();
    readBookmark(state.detail.id);
  }
  if (state.route === 'home') updateContinueWatching();
  refreshLibrary().catch(() => {});
}

function readBookmark(id, queue) {
  const key = String(id);
  const previous = bookmarkEntries.get(key);
  if (previous?.writing || previous?.reading) return;
  const entry = { on: bookmarkState(key), reading: true };
  bookmarkEntries.set(key, entry);
  api('bookmark-state', {id:key}).then(value => {
    if (bookmarkEntries.get(key) !== entry) return;
    entry.on = bookmarkValue(value);
    entry.reading = false;
    showDetailBookmark(key, entry.on, queue);
    if (state.library && savedInLibrary(key) !== entry.on) refreshLibrary().catch(() => {});
  }, () => {
    if (bookmarkEntries.get(key) === entry) bookmarkEntries.delete(key);
  });
}

function toggleBookmark(id, item, fromDetail) {
  const key = String(id);
  const current = bookmarkEntries.get(key);
  // 原生执行的是翻转，重复派发会翻回去。未确认时共用同一次写入。
  if (current?.writing) return current;
  const before = bookmarkState(key);
  const entry = { on: !before, writing: true };
  const token = routeToken;
  bookmarkEntries.set(key, entry);
  showDetailBookmark(key, entry.on);
  entry.done = (async () => {
    let failure;
    try {
      if (!item) item = await api('detail', {id:key});
      if (bookmarkEntries.get(key) !== entry) return;
      entry.on = bookmarkValue(await api('bookmark', item));
    } catch (error) {
      failure = error;
      entry.on = before;
    }
    if (bookmarkEntries.get(key) !== entry) return;
    entry.writing = false;
    ++libraryRevision;
    if (!failure && state.library) {
      const list = asArray(state.library.bookmarks).filter(row => String(row.id) !== key);
      if (entry.on) list.unshift({ ...item, id:key, addedAt:Date.now() });
      state.library.bookmarks = list;
    }
    showDetailBookmark(key, entry.on);
    if (state.library) repaintLibrary(); else refreshLibrary().catch(() => {});
    if (fromDetail && token === routeToken && state.route === 'detail' && String(state.detail?.id) === key) {
      toast(failure ? failure.message : entry.on ? '已加入我的片单' : '已取消收藏', Boolean(failure));
    }
  })();
  return entry;
}

// VlcPlayerActivity 用 evaluateJavascript 同步取布尔值。轮询期间保留乐观值，
// Ready 单独表示已确认或已回滚，重复查询不会再次发起读取。
window.__hgFeedBookmarkReady = function (id) {
  const entry = bookmarkEntries.get(String(id));
  return Boolean(entry && !entry.reading && !entry.writing);
};
window.__hgFeedBookmarkState = function (id) {
  if (!bookmarkEntries.has(String(id))) readBookmark(id);
  return bookmarkState(id);
};
window.__hgFeedWarmBookmarks = function (items, startIndex) {
  const start = Math.max(0, Number(startIndex) || 0);
  asArray(items).slice(start, start + 6).forEach(item => {
    if (item?.id != null) window.__hgFeedBookmarkState(item.id);
  });
};
window.__hgFeedToggleBookmark = function (id) {
  const key = String(id);
  const item = asArray(state.feedContext?.items).find(row => String(row.id) === key);
  return toggleBookmark(key, item && { id:key, title:item.title || '', cover:item.cover || '',
    source:item.source || window.HG_SOURCE_KEY || '' }, false).on;
};
