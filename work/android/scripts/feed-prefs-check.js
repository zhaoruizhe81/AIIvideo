'use strict';
// node scripts/feed-prefs-check.js [转译后的资源目录]
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const a = 'hgsrc:a', b = 'hgsrc:b';
const stored = new Map(), notices = [];
const localStorage = {
  getItem: key => stored.get(key) ?? null,
  setItem: (key, value) => stored.set(key, value)
};
const input = {};
const content = {
  querySelector: selector => selector === '#feed-keywords' ? input : null,
  querySelectorAll: () => []
};
let opened;
const w = vm.createContext({
  content, localStorage, state:{}, HG_SOURCE_KEY:a, icon:() => '',
  esc:value => String(value).replace(/</g, '&lt;').replace(/"/g, '&quot;'),
  clearFeedReturnContext:() => {}, captureScreen:() => ({}),
  feedPlayer:{openFeedList:(ctx, index) => { opened = {ctx, index}; }},
  toast:message => notices.push(message)
});
w.window = w;
for (const file of ['app-feed.js', 'app-feed-prefs.js', 'app-playback.js', 'app-settings.js']) {
  vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file});
}
const prefs = w.HGFeedPrefs;
const item = (id, title = '影片') => Object.freeze({id, title, source:a});
const cards = Object.freeze([item('001'), item('1'), item('abc-002'), item('0'), item('toString'),
  item('2'), item('1', '重复'), item('3', '花絮'), item('4', 'New TRAILER'), item('5', '片段.*')]);
const library = {
  source:a, likes:[item('001'), item('abc-002'), item('2'), {id:'toString', source:b}],
  bookmarks:[item('1'), item('2'), item('001')], progress:[item('001')]
};
w.state.library = library;
function checkOrder(kind, expected, target) {
  const items = cards.slice();
  const ctx = {kind, items, nextPage:2, hasMore:true};
  prefs.prepare(ctx, target);
  assert.equal(ctx.items, items);
  assert.deepEqual(items.map(row => row.id), expected, kind);
  assert.equal(items.find(row => row.id === '1'), cards[1]);
  assert.equal(ctx.nextPage, 2);
  assert.equal(ctx.hasMore, true);
}

const original = ['001', '1', 'abc-002', '0', 'toString', '2'];
const sorted = ['2', '1', 'abc-002', '0', 'toString', '001'];
assert.equal(prefs.dataSaver(), false);
checkOrder('home', [...original, '3', '4', '5']);
assert.equal(stored.size, 0);
assert.equal(prefs.save(a, {dataSaver:true, homeSort:true}), true);
w.renderPlayerSettings();
assert.match(content.innerHTML, /aria-checked="true"[^>]*data-feed-set="dataSaver:1"/);
assert.match(content.innerHTML, /aria-checked="true"[^>]*data-feed-set="homeSort:1"/);
assert.match(content.innerHTML, /data-player-set="feedMode:0"/);
input.value = ' 花絮， trailer, 、.*；"<词>';
input.oninput();
w.renderPlayerSettings();
assert.match(content.innerHTML, /&quot;&lt;词/);
assert.equal(prefs.dataSaver(), true);
assert.equal(prefs.allow(item('6', 'Trailer 合作')), false);
assert.equal(prefs.allow(item('7', '片段')), true);
checkOrder('home', sorted);
checkOrder('home', ['2', '1', 'abc-002', '0', 'toString', '3', '001'], '3');
for (const kind of ['category', 'listing', 'search']) checkOrder(kind, original);
checkOrder('search', [...original, '4'], '4');
const exact = {kind:'search', items:[item('001', '花絮'), item('1', '花絮'), item('0', '花絮')]};
prefs.prepare(exact, '001');
assert.deepEqual(exact.items.map(row => row.id), ['001']);
assert.equal(prefs.allow(exact.items[0]), false);

// 从真实点击入口验证排序后按 ID 重新定位。续页不继承首条的放行例外。
const featured = cards.map(row => ({...row, episodeCount:1}));
w.state.home = {featured};
w.openFeedFrom('home', '3');
assert.equal(opened.ctx.items[opened.index].id, '3');
assert.equal(opened.ctx.items[0].id, '2');
assert.deepEqual(featured.map(row => row.id), cards.map(row => row.id));
w.state.search = {items:featured, nextPage:2};
w.openFeedFrom('search', '4');
assert.equal(opened.ctx.items[opened.index].id, '4');
const added = w.HGFeed.appendFeedItems(opened.ctx, [
  {id:'6', title:'花絮', episodeCount:1}, {id:'7', title:'正片', episodeCount:1}
], 3);
assert.deepEqual(Array.from(added, row => row.id), ['7']);
assert.deepEqual(Array.from(opened.ctx.items, row => row.id), [...original, '4', '7']);

// 只有同源片单参与排序，读取未完成或切源时沿用原序。
w.state.library = null;
checkOrder('home', original);
w.state.library = {...library, source:b};
checkOrder('home', original);
w.state.library = library;
w.HG_SOURCE_KEY = b;
assert.equal(prefs.dataSaver(), false);
assert.equal(prefs.allow({title:'花絮'}), true);
input.value = '失效页面';
input.oninput();
assert.equal(notices.length, 1);
assert.equal(stored.size, 1);
assert.deepEqual(Object.keys(JSON.parse([...stored.values()][0])).sort(), ['dataSaver', 'homeSort', 'keywords']);
assert.equal(prefs.save(b, {keywords:'影片'}), true);
assert.equal(prefs.allow({title:'影片'}), false);
w.HG_SOURCE_KEY = a;
assert.equal(prefs.allow(item('6', '花絮')), false);
assert.equal(prefs.dataSaver(), true);
assert.equal(prefs.save(a, {homeSort:false}), true);
checkOrder('home', original);
assert.equal(prefs.save(a, {keywords:''}), true);
assert.equal(prefs.allow(item('6', '花絮')), true);
localStorage.setItem = () => { throw new Error('存储空间不足'); };
assert.equal(prefs.save(a, {dataSaver:false}), false);
assert.equal(prefs.dataSaver(), true);
localStorage.getItem = () => '{';
assert.equal(prefs.dataSaver(), false);
checkOrder('home', [...original, '3', '4', '5']);
w.HGSetup = {unconfigured:true};
w.renderPlayerSettings();
assert.doesNotMatch(content.innerHTML, /data-feed-set|id="feed-keywords"/);
console.log('通过 刷视频偏好、关键词过滤与点选保留、字符串去重、首页本机排序、来源隔离和存储异常');
