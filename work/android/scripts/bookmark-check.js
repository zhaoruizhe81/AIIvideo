// node scripts/bookmark-check.js [转译后的资源目录]
// 按页面顺序执行实际脚本。只替换宿主、绘制和网络，手动控制各次桥回包顺序。
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert').strict;
const root = path.resolve(process.argv[2] || path.join(__dirname, '../app/src/main/assets'));
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const scripts = Array.from(read('app.html').matchAll(/<script src="(app[^"/]*\.js)"/g), match => match[1]);
const tick = () => new Promise(resolve => setImmediate(resolve));

function page() {
  const pending = [], views = [], notices = [], noop = () => {};
  const storage = new Map();
  const node = { hidden: true, dataset: {}, style: {}, scrollTop: 0, firstElementChild: {},
    addEventListener: noop, setAttribute: noop, removeAttribute: noop, appendChild: noop,
    querySelectorAll: () => [], querySelector: () => node, classList: { toggle: noop, contains: () => false } };
  let click;
  const w = vm.createContext({ console, views, notices, noop, setTimeout: noop, clearTimeout: noop,
    document: { ...node, documentElement: node, getElementById: () => node,
      addEventListener(type, fn) { if (type === 'click') click = fn; } },
    MutationObserver: function () { this.observe = noop; }, addEventListener: noop,
    AndroidHost: { request: noop }, localStorage: { getItem:key => storage.get(key), setItem:(k,v) => storage.set(k,v), removeItem:key => storage.delete(key) },
    HGCardTransition: { capture: () => null }, HGCover: { create: () => ({ hydrate: noop }) },
    HGShape: { create: () => ({}) }, HGFeedPlayer: { create: () => ({}) },
    request(action, args, timeout) { return new Promise((resolve, reject) => pending.push({ action, args, timeout, resolve, reject })); }
  });
  w.window = w;
  const run = (code, filename) => vm.runInContext(code, w, { filename });
  for (const file of scripts) run(read(file), file);
  assert.match(w.updateSection(), /data-check-update/);
  run(`api = request; askConfirmation = async () => true;
    setNav = rememberScreen = updateBackEnabled = updateCompact = noop;
    renderSkeleton = renderSettingsKeepScroll = noop;
    toast = (message, error) => notices.push({message, error});
    window.drawLibrary = renderLibrary;
    window.drawDetail = renderDetail;
    renderDetail = () => views.push('detail');
    renderLibrary = () => views.push((state.library?.bookmarks || []).map(x => x.id).join(','));
    state.route = state.tab = 'library'; state.libraryTab = 'bookmarks';
    state.library = { bookmarks: [{id:'1', title:'甲'}], likes: [], progress: [] };
    state.feedContext = { items: [{id:'1'}, {id:'2'}] };`);
  function take(action) {
    const i = pending.findIndex(p => p.action === action);
    assert(i >= 0, '缺少桥请求 ' + action);
    return pending.splice(i, 1)[0];
  }
  return { w, views, pending, take, notices, storage, node, state: run('state'),
    click: (selector, dataset = {clear:'bookmarks'}) => click({ target: { closest: name => name === selector ? { dataset } : null } }) };
}

async function openData(w, take, state) {
  state.route = 'settings';
  state.sourceName = '测试源';
  const ready = w.openLocalDataPage();
  take('library').resolve(state.library);
  await tick();
  take('search-history').resolve([]);
  await ready;
}

const cases = {
  async 同步读取写入与回滚({ w, take, pending, state }) {
    const ready = () => w.__hgFeedBookmarkReady('2');
    const value = () => w.__hgFeedBookmarkState(2);
    assert.equal(ready(), false);
    assert.equal(value(), false);
    assert.equal(ready(), false);
    take('bookmark-state').resolve({bookmarked:false}); await tick();
    assert.equal(ready(), true);
    assert.equal(w.__hgFeedToggleBookmark('2'), true);
    assert.equal(value(), true);
    assert.equal(ready(), false);
    take('bookmark').resolve(true); await tick();
    assert.equal(ready(), true);
    assert.equal(value(), true);
    assert.equal(w.__hgFeedToggleBookmark(2), false);
    assert.equal(ready(), false);
    assert.equal(value(), false);
    take('bookmark').reject(new Error('写入失败')); await tick();
    assert.equal(ready(), true);
    assert.equal(value(), true);
    assert.equal(state.library.bookmarks[0].id, '2');
    assert.equal(pending.length, 0);
  },
  async 读取失败可重试且旧回包不提前就绪({w, take}) {
    w.__hgFeedBookmarkState(2);
    take('bookmark-state').reject(new Error('读取失败')); await tick();
    assert.equal(w.__hgFeedBookmarkReady(2), false);
    w.__hgFeedBookmarkState(2);
    const old = take('bookmark-state');
    w.__hgFeedToggleBookmark(2);
    old.resolve(false); await tick();
    assert.equal(w.__hgFeedBookmarkReady(2), false);
    assert.equal(w.__hgFeedBookmarkState(2), true);
    take('bookmark').resolve(false); await tick();
    assert.equal(w.__hgFeedBookmarkReady(2), true);
    assert.equal(w.__hgFeedBookmarkState(2), false);
  },
  async 片单刷新覆盖旧缓存({w, take, state}) {
    w.__hgFeedBookmarkState(1);
    take('bookmark-state').resolve(true); await tick();
    const done = w.refreshLibrary();
    take('library').resolve({ bookmarks:[{id:'2'}], likes:[], progress:[] }); await done;
    assert.equal(w.__hgFeedBookmarkState(1), false);
    assert.equal(state.library.bookmarks[0].id, '2');
  },
  async 详情取消后返回片单({ w, take, views, click }) {
    const open = w.goDetail('1');
    take('detail').resolve({ id:'1' });
    take('bookmark-state').resolve(true);
    await open;
    const done = click('[data-bookmark]');
    take('bookmark').resolve(false);
    await done;
    w.returnFromDetail();
    assert.equal(views.pop(), '');
    assert.equal(w.__hgFeedBookmarkState(1), false);
    assert.equal(w.__hgFeedBookmarkReady(1), true);
  },
  async 写回晚于页面返回({ w, take, views, click, state }) {
    const open = w.goDetail('1');
    take('detail').resolve({id:'1'});
    take('bookmark-state').resolve(true);
    await open;
    const done = click('[data-bookmark]');
    w.returnFromDetail();
    take('bookmark').resolve({bookmarked:false});
    await done;
    assert.equal(state.route, 'library');
    assert.equal(views.pop(), '');
  },
  async 预热迟到({w, take, state}) {
    w.__hgFeedBookmarkState(2);
    const old = take('bookmark-state');
    assert.equal(w.__hgFeedToggleBookmark('2'), true);
    take('bookmark').resolve(true);
    await tick(); old.resolve(false); await tick();
    assert.equal(w.__hgFeedBookmarkState(2), true);
    assert.equal(state.library.bookmarks[0].id, '2');
  },
  async 详情返回后原生可复读回滚值({w, take, click, views}) {
    const open = w.goDetail('1');
    take('detail').resolve({id:'1'});
    take('bookmark-state').resolve(true);
    await open;
    const done = click('[data-bookmark]');
    w.returnFromDetail();
    assert.equal(w.__hgFeedBookmarkReady(1), false);
    assert.equal(w.__hgFeedBookmarkState(1), false);
    take('bookmark').reject(new Error('写入失败')); await done;
    assert.equal(w.__hgFeedBookmarkReady(1), true);
    assert.equal(w.__hgFeedBookmarkState(1), true);
    assert.equal(views.pop(), '1');
  },
  async 清空后旧请求失效({w, take, click, state}) {
    w.__hgFeedBookmarkState(1);
    take('bookmark-state').resolve(true); await tick();
    w.__hgFeedBookmarkState(2);
    const old = take('bookmark-state');
    w.__hgFeedToggleBookmark(1);
    const write = take('bookmark');
    await openData(w, take, state);
    const done = click('[data-clear]'); await tick();
    take('clear-bookmarks').resolve(true); await tick();
    take('library').resolve({bookmarks:[],likes:[],progress:[]}); await done;
    old.resolve(true); write.resolve(true); await tick();
    assert.equal(w.__hgFeedBookmarkState('1'), false);
    assert.equal(w.__hgFeedBookmarkState('2'), false);
  },
  async 旧请求结束不得提前开放管理({w, take, state}) {
    const first = w.goLibrary('history');
    const stale = take('library');
    const second = w.goLibrary('likes');
    const current = take('library');
    stale.resolve({bookmarks:[],likes:[],progress:[]}); await first;
    assert.equal(state.libraryLoading, true);
    current.reject(new Error('稍后重试')); await second;
    assert.equal(state.libraryLoading, false);
    assert.equal(state.libraryError, '稍后重试');
  },
  async 恢复后丢弃旧片单与写回({w, take, state, click}) {
    const load = w.goLibrary('bookmarks');
    const old = take('library');
    w.__hgFeedToggleBookmark('2');
    state.route = 'settings';
    const restore = click('[data-backup]', {backup:'import-data'}); await tick();
    const picker = take('import-data');
    assert.equal(picker.timeout, 0);
    picker.resolve({added:1, updated:0, skipped:0}); await tick();
    take('library').resolve({bookmarks:[],likes:[{id:'2'}],progress:[]}); await restore;
    old.resolve({bookmarks:[{id:'1'}],likes:[],progress:[]}); await load;
    take('bookmark').resolve(true); await tick();
    assert.equal(w.__hgFeedBookmarkState('2'), false);
    assert.equal(state.library.likes[0].id, '2');
    assert.equal(state.library.bookmarks.length, 0);
  },
  async 清空后详情补查禁止写入({w, take, pending, state, click}) {
    w.__hgFeedToggleBookmark('3');
    await openData(w, take, state);
    const done = click('[data-clear]'); await tick();
    take('clear-bookmarks').resolve(true); await tick();
    take('library').resolve({bookmarks:[],likes:[],progress:[]}); await done;
    take('detail').resolve({id:'3'}); await tick();
    assert(!pending.some(p => p.action === 'bookmark'));
  },
  async 喜欢和收藏独立回写与回滚({w, state, take, click, node, pending}) {
    const open = w.goDetail('1');
    take('detail').resolve({id:'1', title:'甲'});
    take('bookmark-state').resolve(true);
    const old = take('like-state'); await open;
    const add = click('[data-like]');
    const repeat = click('[data-like]');
    const remove = click('[data-bookmark]');
    old.resolve(false);
    take('bookmark').reject(new Error('写入失败'));
    take('like').resolve(true);
    await Promise.all([add, repeat, remove]);
    assert.equal(pending.length, 0);
    assert.equal(state.library.likes[0].id, '1');
    assert.equal(state.library.bookmarks[0].id, '1');
    w.drawDetail();
    assert.match(node.innerHTML, /data-like=.*aria-pressed="true"/);
    const cancel = click('[data-like]');
    take('like').reject(new Error('写入失败')); await cancel;
    assert.equal(state.liked, true);
    assert.equal(w.__hgFeedBookmarkState('1'), true);
    await openData(w, take, state);
    const clear = click('[data-clear]', {clear:'likes'}); await tick();
    take('clear-likes').resolve(true); await tick();
    assert.equal(state.library.likes.length, 0);
    assert.equal(state.library.bookmarks.length, 1);
    take('library').resolve(state.library); await clear;
  },
  async 文件选择取消与失败保留原记录({state, take, click, notices, pending}) {
    const original = state.library;
    const save = click('[data-backup]', {backup:'export-data'}); await tick();
    const picker = take('export-data');
    assert.equal(picker.timeout, 0);
    picker.resolve(false); await save;
    assert.equal(notices.length, 0);
    const load = click('[data-backup]', {backup:'import-data'}); await tick();
    take('import-data').reject(new Error('文件损坏')); await load;
    assert.equal(notices.pop().error, true);
    assert.equal(state.library, original);
    assert.equal(pending.length, 0);
  },
  async 搜索迁移失败保留旧记录并重试({storage, w, take}) {
    const key = 'hgpref:search-history';
    storage.set(key, '["电影",1,"甲"]');
    const failed = w.migrateSearchHistory();
    take('migrate-search').reject(new Error('空间不足'));
    await assert.rejects(failed, /空间不足/);
    assert(storage.has(key));
    const save = w.recordSearchHistory('  甲  '); await tick();
    const migration = take('migrate-search');
    assert.deepEqual(Array.from(migration.args.items), ['电影','甲']);
    migration.resolve(true); await tick();
    assert(!storage.has(key));
    const req = take('save-search');
    assert.equal(req.args.query, '甲');
    req.resolve(true); await save;
    const clear = w.clearLocalData('search'); await tick();
    take('clear-search').resolve(true); await clear;
  },
  async 本地错误可重试且提示转义({w, take, state, node}) {
    const load = w.refreshLibrary();
    take('library').reject(new Error('<失败>')); await load;
    state.libraryTab = 'likes';
    w.drawLibrary();
    assert.match(node.innerHTML, /&lt;失败&gt;/);
    assert.match(node.innerHTML, /data-retry="library"/);
    w.performRetry('library');
    take('library').resolve({bookmarks:[],likes:[],progress:[]}); await tick();
    assert.equal(state.libraryError, '');
  },
  async 搜索历史迟到不重开面板({w, take, state, node}) {
    state.route = 'home';
    node.value = '';
    node.getBoundingClientRect = () => ({left:0,width:300,bottom:50});
    w.document.activeElement = node;
    const open = w.showSearchHistory(); await tick();
    w.hideSearchHistory();
    take('search-history').resolve(['旧记录']); await open;
    assert.equal(node.hidden, true);
    const retry = w.showSearchHistory(); await tick();
    take('search-history').resolve(['<新记录>']); await retry;
    assert.equal(node.hidden, false);
    assert.match(node.innerHTML, /&lt;新记录&gt;/);
  },
  async 换源后同名视频不复用旧续刷快照({w, state}) {
    state.detail = {id:'1'};
    w.HG_SOURCE_KEY = 'hgsrc:first';
    w.rememberFeedReturnContext('1');
    state.feedReturnContext = null;
    w.HG_SOURCE_KEY = 'hgsrc:second';
    assert.equal(w.takeFeedReturnContext(), null);
    w.rememberFeedReturnContext('1');
    state.feedReturnContext = null;
    assert.equal(w.takeFeedReturnContext().id, '1');
  }
};
(async () => {
  const timeout = setTimeout(() => { throw new Error('收藏回归仍在等待回包'); }, 10000);
  for (const [name, check] of Object.entries(cases)) {
    try { await check(page()); console.log('通过', name); }
    catch (error) { console.error(name, error); process.exitCode = 1; }
  }
  clearTimeout(timeout);
})();
