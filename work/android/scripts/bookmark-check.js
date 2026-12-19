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
  const pending = [], views = [], noop = () => {};
  const node = { hidden: true, dataset: {}, style: {}, scrollTop: 0, firstElementChild: {},
    addEventListener: noop, setAttribute: noop, removeAttribute: noop, appendChild: noop,
    querySelectorAll: () => [], querySelector: () => node, classList: { toggle: noop, contains: () => false } };
  let click;
  const w = vm.createContext({ console, views, noop, setTimeout: noop, clearTimeout: noop,
    document: { ...node, documentElement: node, getElementById: () => node,
      addEventListener(type, fn) { if (type === 'click') click = fn; } },
    MutationObserver: function () { this.observe = noop; }, addEventListener: noop,
    AndroidHost: { request: noop }, localStorage: { getItem: () => null, setItem: noop },
    HGCardTransition: { capture: () => null }, HGCover: { create: () => ({ hydrate: noop }) },
    HGShape: { create: () => ({}) }, HGFeedPlayer: { create: () => ({}) },
    request(action, args) { return new Promise((resolve, reject) => pending.push({ action, args, resolve, reject })); }
  });
  w.window = w;
  const run = (code, filename) => vm.runInContext(code, w, { filename });
  for (const file of scripts) run(read(file), file);
  assert.match(w.updateSection(), /data-check-update/);
  run(`api = request; askConfirmation = async () => true;
    setNav = rememberScreen = updateBackEnabled = hideSearchHistory = updateCompact = noop;
    renderSkeleton = renderSettingsKeepScroll = toast = noop;
    renderDetail = () => views.push('detail');
    renderLibrary = () => views.push((state.library?.bookmarks || []).map(x => x.id).join(','));
    state.route = state.tab = 'library'; state.libraryTab = 'bookmarks';
    state.library = { bookmarks: [{id:'1', title:'甲'}], progress: [] };
    state.feedContext = { items: [{id:'1'}, {id:'2'}] };`);
  function take(action) {
    const i = pending.findIndex(p => p.action === action);
    assert(i >= 0, '缺少桥请求 ' + action);
    return pending.splice(i, 1)[0];
  }
  return { w, views, pending, take, state: run('state'),
    click: selector => click({ target: { closest: name => name === selector ? { dataset: {clear:'bookmarks'} } : null } }) };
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
  async 云同步覆盖旧缓存({w, take, state}) {
    w.__hgFeedBookmarkState(1);
    take('bookmark-state').resolve(true); await tick();
    const done = w.hgCloudSynced();
    take('library').resolve({ bookmarks:[{id:'2'}], progress:[] }); await done;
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
    state.route = 'settings';
    const done = click('[data-clear]'); await tick();
    take('clear-bookmarks').resolve(true); await tick();
    take('library').resolve({bookmarks:[],progress:[]}); await done;
    old.resolve(true); write.resolve(true); await tick();
    assert.equal(w.__hgFeedBookmarkState('1'), false);
    assert.equal(w.__hgFeedBookmarkState('2'), false);
  },
  async 切账号丢弃旧片单与写回({w, take, state}) {
    const load = w.goLibrary('bookmarks');
    const old = take('library');
    w.__hgFeedToggleBookmark('2');
    state.route = 'settings';
    w.setAccount({ loggedIn:true, userId:'B' });
    old.resolve({bookmarks:[{id:'1'}]}); await load;
    take('bookmark').resolve(true); await tick();
    assert.equal(w.__hgFeedBookmarkState('2'), false);
    assert(!state.library || !state.library.bookmarks.length);
  },
  async 跨账号详情补查禁止写入({w, take, pending, state}) {
    w.__hgFeedToggleBookmark('3');
    state.route = 'settings';
    w.setAccount({ loggedIn:true, userId:'B' });
    take('detail').resolve({id:'3'}); await tick();
    assert(!pending.some(p => p.action === 'bookmark'));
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
