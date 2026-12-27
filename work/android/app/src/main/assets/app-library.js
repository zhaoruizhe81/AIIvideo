'use strict';

const librarySections = [
  { tab:'history', list:'progress', label:'观看历史', icon:'history', title:'还没有观看记录', empty:'播放影片后，回到这里就能接着看。' },
  { tab:'likes', list:'likes', label:'我的喜欢', icon:'heart', title:'还没有喜欢的影片', empty:'在影片详情页点爱心，把喜欢的影片留在这里。' },
  { tab:'bookmarks', list:'bookmarks', label:'我的收藏', icon:'star', title:'收藏夹还是空的', empty:'在影片详情页点星标，收藏想看的影片。' }
];

function libraryEmpty({icon:symbol, title, empty}, setup = false) {
  return `<div class="empty-state">${icon(symbol)}<h2>${title}</h2><p>${empty}</p>${setup ? '<button type="button" data-add-source>添加内容源</button>' : ''}</div>`;
}

function libraryStatus() {
  if (state.libraryError) return `<div class="search-feedback search-feedback--error" role="alert"><span>本机片单读取失败${state.library ? '，显示上次记录' : ''}：${esc(state.libraryError)}</span><button type="button" data-retry="library">重试</button></div>`;
  return state.library ? '' : '<div class="search-feedback" role="status">正在读取本机片单…</div>';
}

let libraryEdit = null;
let libraryDeleting = false;

window.libraryManaging = () => Boolean(libraryEdit);

function setLibraryEdit(edit) {
  libraryEdit = edit;
  updateBackEnabled();
}

window.exitLibraryManagement = function () {
  if (!libraryEdit) return false;
  setLibraryEdit(null);
  if (state.route === 'library') renderLibrary();
  return true;
};

function manageableSection() {
  if (state.route !== 'library' || state.libraryQuery.trim() || state.libraryError || state.libraryLoading || !state.library?.source
      || state.library.source !== (window.HG_SOURCE_KEY || 'hongguo')) return null;
  const section = librarySections.find(row => row.tab === state.libraryTab);
  return section && asArray(state.library[section.list]).length ? section : null;
}

function editCurrent(edit) {
  return edit === libraryEdit && edit.token === routeToken && edit.source === state.library?.source
    && edit.section === manageableSection();
}

const libraryBatch = 24;
// 路由没有保留节点时，也要在外层恢复 scrollTop 前铺回已展开的行。
let libraryDepth = {key:'', counts:{}};
let libraryScrollBound = false;

function bindLibraryScroll() {
  if (libraryScrollBound) return;
  libraryScrollBound = true;
  let scheduled = false;
  scroll.addEventListener('scroll', () => {
    if (scheduled || state.route !== 'library') return;
    const view = content.firstElementChild?.libraryView;
    const group = view?.groups[0];
    if (!group || view.query || group.more.hidden) return;
    scheduled = true;
    requestAnimationFrame(() => {
      scheduled = false;
      if (state.route === 'library' && scroll.scrollHeight - scroll.scrollTop - scroll.clientHeight < 640) appendLibraryBatch(view, group);
    });
  }, {passive:true});
}

function libraryCard(group, index) {
  const item = group.items[index];
  return group.section.tab === 'history' ? historyCard(item, group.featured && !index) : itemCard(item);
}

// 比较原始模板，避免读回封面加载器和管理态改过的 DOM。只替换变化区间，
// 单条进度更新、头部插入、连续删除都可以保留两侧已解码的封面。
function patchLibraryCards(group) {
  const {list, markup, items, count} = group;
  const next = items.slice(0, count).map((_, i) => libraryCard(group, i));
  let start = 0, end = markup.length, nextEnd = next.length;
  while (start < end && start < nextEnd && markup[start] === next[start]) start++;
  if (start === end && start === nextEnd) return false;
  while (end > start && nextEnd > start && markup[end - 1] === next[nextEnd - 1]) { end--; nextEnd--; }
  if (!start && end === markup.length) list.innerHTML = next.join('');
  else {
    for (let i = end - 1; i >= start; i--) list.removeChild(list.children[i]);
    const added = next.slice(start, nextEnd).join('');
    if (added && list.children[start]) list.children[start].insertAdjacentHTML('beforebegin', added);
    else if (added) list.insertAdjacentHTML('beforeend', added);
  }
  group.markup = next;
  return true;
}

function setLibraryCardMode(card, edit) {
  if (edit) {
    // 管理时同时撤掉详情和续播入口。
    if (card.dataset.libId == null) {
      card.libraryLabel = card.getAttribute('aria-label');
      card.dataset.libId = card.dataset.historyId || card.dataset.openId;
      delete card.dataset.historyId;
      delete card.dataset.openId;
      card.setAttribute('aria-label', '选择' + card.querySelector('strong, .film-title').textContent);
    }
    card.setAttribute('aria-pressed', String(edit.ids.has(card.dataset.libId)));
  } else if (card.dataset.libId != null) {
    card.dataset[card.dataset.historyEpisode != null ? 'historyId' : 'openId'] = card.dataset.libId;
    delete card.dataset.libId;
    card.removeAttribute('aria-pressed');
    card.setAttribute('aria-label', card.libraryLabel);
  }
}

function appendLibraryBatch(view, group) {
  if (!group || group.count >= group.items.length || view.token !== routeToken || state.route !== 'library'
      || view.source !== (window.HG_SOURCE_KEY || 'hongguo') || view !== content.firstElementChild?.libraryView) return;
  const start = group.count;
  group.count = Math.min(start + libraryBatch, group.items.length);
  const cards = [];
  for (let i = start; i < group.count; i++) cards.push(libraryCard(group, i));
  group.list.insertAdjacentHTML('beforeend', cards.join(''));
  group.markup.push(...cards);
  libraryDepth.counts[group.section.tab] = group.count;
  for (let i = start; i < group.count; i++) {
    const card = group.list.children[i];
    if (libraryEdit) setLibraryCardMode(card, libraryEdit);
    cover.observe(card.querySelector('img[data-cover]'));
  }
  if (group.count === group.items.length) group.more.hidden = true;
}

function renderLibrary() {
  const downloads = `<button type="button" class="library-downloads" data-download="open">${icon('update')}我的下载${icon('chevron')}</button>`;
  if (window.HGSetup?.unconfigured) {
    if (libraryEdit) setLibraryEdit(null);
    content.innerHTML = `<div class="library-page"><div class="my-heading"><h1>媒体库</h1></div>${downloads}${libraryEmpty({icon:'library', title:'添加内容源后查看片单', empty:'观看记录、喜欢和收藏按内容源分别保存。'}, true)}</div>`;
    return;
  }
  if (state.library?.source && state.library.source !== (window.HG_SOURCE_KEY || 'hongguo')) {
    if (libraryEdit) setLibraryEdit(null);
    content.innerHTML = `<div class="library-page">${downloads}<div class="search-feedback search-feedback--error" role="alert"><span>内容源已切换，请重新读取片单</span><button type="button" data-retry="library">重试</button></div></div>`;
    return;
  }
  const query = state.libraryQuery.trim().toLocaleLowerCase();
  const source = state.library?.sourceName || state.sourceName || '本机片单';
  if (libraryEdit && !editCurrent(libraryEdit)) setLibraryEdit(null);
  const sourceKey = window.HG_SOURCE_KEY || 'hongguo';
  const key = JSON.stringify([sourceKey, query || '', query ? '' : state.libraryTab, !!state.library]);
  let page = content.firstElementChild;
  let view = page?.libraryView;
  if (libraryDepth.key !== key) libraryDepth = {key, counts:{}};
  const fresh = !view || view.key !== key;
  const tabs = librarySections.map(({ tab, label, list }) => `<button type="button" role="tab" data-library-tab="${tab}" aria-selected="${tab === state.libraryTab}" class="${tab === state.libraryTab ? 'selected' : ''}">${label}${state.library ? ` <small>${asArray(state.library[list]).length}</small>` : ''}</button>`).join('');
  const status = libraryStatus();
  if (fresh) {
    const groups = state.library ? librarySections.filter(section => query || section.tab === state.libraryTab)
      .map(section => ({section, featured:!query, count:0, markup:[]})) : [];
    const sections = groups.map(({section}) => `<section data-group="${section.tab}">${query ? '<h2></h2>' : ''}
      <div class="${section.tab === 'history' ? 'history-list' : 'search-grid library-bookmark-grid'}"></div>
      <button type="button" data-lib="more" hidden>加载更多${section.label}</button>
      ${query ? '' : libraryEmpty(section)}</section>`).join('');
    content.innerHTML = `<div class="library-page"><div class="my-heading"><h1>媒体库</h1><span class="library-edit"></span></div>
      <p class="library-count">${esc(source)}</p>
      ${downloads}
      ${query ? '' : `<div class="segmented library-tabs" role="tablist" aria-label="我的片单分类">${tabs}</div>`}
      <div class="library-status">${status}</div><div class="library-tools" hidden><button type="button" data-lib="all">全选</button><span aria-live="polite"></span><button type="button" data-lib="delete" disabled>删除</button></div>
      ${query ? `<div class="library-results">${sections}${libraryEmpty({icon:'library', title:'没有匹配的影片', empty:'试试更短的片名，或清空搜索查看全部片单。'})}</div>` : sections}</div>`;
    page = content.firstElementChild;
    view = page.libraryView = {key, groups, query, source:sourceKey, status, tabs, name:source, label:'', managing:false};
    for (const group of groups) {
      group.root = content.querySelector(`[data-group="${group.section.tab}"]`);
      group.list = group.root.querySelector('.history-list, .library-bookmark-grid');
      group.more = group.root.querySelector('[data-lib="more"]');
    }
  } else {
    if (source !== view.name) page.querySelector('.library-count').textContent = view.name = source;
    if (!query && tabs !== view.tabs) page.querySelector('.library-tabs').innerHTML = view.tabs = tabs;
    if (status !== view.status) page.querySelector('.library-status').innerHTML = view.status = status;
  }
  let hydrate = fresh || view.token !== routeToken;
  view.token = routeToken;
  for (const group of view.groups) {
    const {section, root, list} = group;
    const rows = asArray(state.library[section.list]);
    if (group.rows === rows) continue;
    group.rows = rows;
    const items = group.items = query ? rows.filter(item => String(item.title || '').toLocaleLowerCase().includes(query)) : rows;
    if (query) root.querySelector('h2').textContent = `${section.label} · ${items.length}`;
    if (libraryEdit && libraryEdit.ids.size) {
      const ids = new Set(items.map(item => String(item.id)));
      libraryEdit.ids.forEach(id => { if (!ids.has(id)) libraryEdit.ids.delete(id); });
    }
    group.count = Math.min(items.length, Math.max(libraryBatch, group.count, libraryDepth.counts[section.tab] || 0));
    libraryDepth.counts[section.tab] = group.count;
    group.more.hidden = group.count === items.length;
    list.hidden = !items.length;
    if (query) root.hidden = !items.length;
    else root.querySelector('.empty-state').hidden = !!items.length;
    if (patchLibraryCards(group)) hydrate = true;
    if (!query && !group.more.hidden) bindLibraryScroll();
  }
  if (query) page.querySelector('.library-results .empty-state').hidden = !state.library || view.groups.some(group => group.count);
  const edit = libraryEdit;
  const label = manageableSection() && !libraryDeleting ? (edit ? '完成' : '管理') : '';
  if (view.label !== label) {
    content.querySelector('.library-edit').innerHTML = label ? `<button type="button" data-lib="edit">${label}</button>` : '';
    view.label = label;
  }
  if (view.managing !== !!edit || (hydrate && edit)) {
    view.managing = !!edit;
    page.classList.toggle('is-managing', !!edit);
    content.querySelector('.library-tools').hidden = !edit;
    for (const group of view.groups) {
      for (let i = 0; i < group.count; i++) setLibraryCardMode(group.list.children[i], edit);
    }
  }
  if (edit) syncLibrarySelection(edit);
  if (hydrate) cover.hydrate();
}

function historyCard(item, featured = false) {
  const episode = Number(item.episode) || 1;
  const completed = Boolean(item.completed);
  const percentage = completed ? 100 : Math.max(0, Math.min(100, item.duration ? item.position / item.duration * 100 : 0));
  const action = completed ? '继续播放或重播' : '继续观看';
  const seconds = Math.max(0, Math.floor((Number(item.position) || 0) / 1000));
  const minutes = Math.floor(seconds / 60);
  const elapsed = minutes < 60 ? String(minutes) : `${Math.floor(minutes / 60)}:${String(minutes % 60).padStart(2, '0')}`;
  const hint = completed ? '本集已看完' : `看到 ${elapsed}:${String(seconds % 60).padStart(2, '0')}`;
  return `<button type="button" class="history-card${featured ? ' library-featured' : ''}" data-history-id="${esc(item.id)}" data-history-episode="${episode}" data-history-completed="${completed}" aria-label="${esc(item.title || '影片')}，第 ${episode} 集，${hint}，${action}">
    <span class="history-poster poster loading"><span class="poster-letter">${esc(String(item.title || '影片').slice(0, 1))}</span><img data-cover="${esc(item.cover || '')}" alt="">${featured ? icon('play') : ''}</span>
    <span class="history-copy">${featured ? `<span class="history-status">${action}</span>` : ''}<strong>${esc(item.title || '影片')}</strong>
    <span class="history-hint">第 ${episode} 集 · ${hint}</span><span class="progress"><i style="width:${percentage}%"></i></span></span></button>`;
}

function syncLibrarySelection(edit, changed) {
  if (changed) changed.setAttribute('aria-pressed', String(edit.ids.has(changed.dataset.libId)));
  content.querySelector('[data-lib="all"]').textContent = edit.ids.size === state.library[edit.section.list].length ? '取消全选' : '全选';
  content.querySelector('.library-tools span').textContent = `已选 ${edit.ids.size} 部`;
  content.querySelector('[data-lib="delete"]').disabled = !edit.ids.size || libraryDeleting;
}

async function deleteLibrarySelection(edit) {
  if (!edit.ids.size || libraryDeleting || edit.confirming) return;
  const ids = Array.from(edit.ids);
  const kind = edit.section.list;
  const message = kind === 'progress' ? `将删除所选 ${ids.length} 部作品的全部剧集进度。` : `将从「${edit.section.label}」移除所选 ${ids.length} 部作品。`;
  edit.confirming = true;
  const accepted = await askConfirmation('删除所选作品', message, '删除', true);
  edit.confirming = false;
  if (!accepted || !editCurrent(edit) || ids.length !== edit.ids.size || !ids.every(id => edit.ids.has(id))) return;
  libraryDeleting = true;
  syncLibrarySelection(edit);
  try {
    const count = await api('library-delete', {source:edit.source, kind, ids});
    if (!Number.isSafeInteger(count) || count < 0 || count > ids.length) throw new Error('未收到删除结果，请重试');
    if (edit.source !== (window.HG_SOURCE_KEY || 'hongguo') || state.library?.source !== edit.source) return;
    // 先失效旧读请求与已删标记，再刷新。即使重读失败也不会恢复已删除的卡片。
    ++libraryRevision;
    state.libraryLoading = false;
    const deleted = new Set(ids);
    state.library[kind] = state.library[kind].filter(item => !deleted.has(String(item.id)));
    const mark = [bookmark, like].find(value => value.list === kind);
    if (mark) ids.forEach(id => {
      if (mark.entries.get(id)?.writing) return;
      mark.entries.delete(id);
      showDetailMark(mark, id, false);
    });
    if (libraryEdit === edit) setLibraryEdit(null);
    if (edit.token === routeToken && state.route === 'library') toast(`已删除 ${count} 部作品`);
  } catch (error) {
    if (editCurrent(edit)) toast(error.message || '删除失败，请重试', true);
  } finally {
    libraryDeleting = false;
    if (edit.source === (window.HG_SOURCE_KEY || 'hongguo')) {
      repaintLibrary();
      refreshLibrary();
    }
  }
}

// 在全局详情、续播点击处理之前拦截管理态卡片。
window.addEventListener('click', event => {
  if (state.route !== 'library' || !event.target.closest('.library-page')) return;
  const button = event.target.closest('button');
  if (!button) return;
  const action = button.dataset.lib;
  const edit = libraryEdit;
  const id = button.dataset.libId;
  if (!action && !(edit && id)) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  if (libraryDeleting || edit?.confirming) return;
  if (action === 'more') {
    const view = content.firstElementChild?.libraryView;
    if (view) appendLibraryBatch(view, view.groups.find(group => group.more === button));
    return;
  }
  const section = manageableSection();
  if (edit && !editCurrent(edit)) { window.exitLibraryManagement(); return; }
  if (!section) return;
  if (action === 'edit') {
    setLibraryEdit(edit ? null : {section, source:state.library.source, token:routeToken, ids:new Set()});
    renderLibrary();
  } else if (edit) {
    if (action === 'delete') return deleteLibrarySelection(edit);
    if (action === 'all') {
      const items = state.library[section.list];
      edit.ids = new Set(edit.ids.size === items.length ? [] : items.map(item => String(item.id)));
      content.querySelectorAll('[data-lib-id]').forEach(card => setLibraryCardMode(card, edit));
    } else if (id && !edit.ids.delete(id)) edit.ids.add(id);
    syncLibrarySelection(edit, id ? button : null);
  }
}, true);
