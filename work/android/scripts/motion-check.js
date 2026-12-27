'use strict';
// 运行真实路由和手势状态机。可传入转译后的 WebView 资源目录。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const noop = () => {};
const listeners = new Set();
const preference = { matches: false, addListener: fn => listeners.add(fn), removeListener: fn => listeners.delete(fn) };
const classes = new Set();
const app = { dataset: {}, classList: { toggle: noop, contains: name => classes.has(name),
  add: name => classes.add(name), remove: name => classes.delete(name) },
  addEventListener: noop, removeEventListener: noop };
const animations = [], springs = [];
const content = { animate() {
  const effect = { cancel() { this.cancelled = true; } };
  animations.push(effect);
  return effect;
} };
const state = { route: 'library', tab: 'library', libraryTab: 'likes', libraryQuery: '猫' };
const searchInput = { value: '猫', setAttribute: noop };
const scroll = { scrollTop: 480 };
let now = 0, navigations = 0, managing = true, backEnabled, exits = 0;
const window = { matchMedia: () => preference, libraryManaging: () => managing,
  exitLibraryManagement() { managing = false; exits++; },
  AndroidHost: { setBackEnabled(value) { backEnabled = value; } },
  FlipToolkit: { spring(options) { springs.push(options); return { destroy: noop }; } } };
const ctx = vm.createContext({ window, state, searchInput, scroll, content, FlipToolkit: window.FlipToolkit,
  performance: { now: () => now }, setInterval, clearInterval, lastDockTap: {}, detailCard: null,
  unlockOverlay: { hidden: true }, confirmOverlay: { hidden: true }, headerSettings: {},
  LIBRARY_ROUTES: ['library'], stopBannerAuto: noop, cancelCategoryWarmup: noop, hideSearchHistory: noop,
  isRootColumn: () => ['home','category','library'].includes(state.route),
  document: { getElementById: id => ({ app, content })[id], querySelector: () => null },
  goLibrary() { throw Error('双击重载了片单'); },
  goCategory(tab) { navigations++; ctx.setRoute('category'); state.tab = tab; }
});
for (const name of ['app-motion.js','card-transition.js','app-route.js','app-list.js']) {
  vm.runInContext(fs.readFileSync(path.join(dir, name), 'utf8'), ctx, { filename: name });
}
function tap(nav) {
  now += 100;
  ctx.tapDock({ dataset: { nav }, querySelector: () => null });
}
ctx.updateBackEnabled();
assert.equal(backEnabled, true);
tap('library');
assert.equal(scroll.scrollTop, 480);
tap('library');
assert.equal(scroll.scrollTop, 0);
assert.equal(state.libraryTab, 'likes');
tap('one'); tap('one');
assert.equal(exits, 1);
assert.equal(backEnabled, false);
assert.equal(navigations, 1);
tap('two');
assert.equal(animations.length, 2);
assert.ok(animations[0].cancelled);
animations[0].oncancel();
assert.ok(classes.has('motion-entering'));
classes.add('predictive-active');
searchInput.value = '海';
ctx.setRoute('search');
assert.equal(animations.length, 2);
assert.ok(animations[1].cancelled);
assert.ok(!classes.has('motion-entering'));
classes.clear();
state.query = '海';
state.previous = { route: 'search', query: state.query };
ctx.setRoute('detail');
assert.equal(searchInput.value, '');
ctx.setRoute('search');
assert.equal(searchInput.value, '海');
state.query = state.previous.query;
ctx.setRoute('home');
assert.equal(searchInput.value, '');
assert.equal(state.query, '');
window.HGMotion.pulse({ querySelector: () => ({ animate: content.animate }) });
animations[animations.length - 1].onfinish();
assert.ok(classes.has('motion-entering'));
animations[animations.length - 2].onfinish();
assert.ok(!classes.has('motion-entering'));

let renders = 0, closes = 0;
const card = new window.HGCardTransition({ app, surface: {}, full: {}, small: {},
  cleanup: noop, onOpened: () => renders++, onClose: () => closes++ });
card.settle(card.full);
assert.ok(card.begin());
card.cancel();
springs[0].onComplete();
assert.equal(renders, 0);
springs[1].onComplete();
card.begin(); card.cancel(); springs[2].onComplete();
assert.equal(renders, 1);
card.close(); card.cancel(); springs[3].onComplete();
assert.equal(closes, 1);
card.dispose();

const frames = new Map();
let frameId = 0;
ctx.requestAnimationFrame = fn => { frames.set(++frameId, fn); return frameId; };
ctx.cancelAnimationFrame = id => frames.delete(id);
function runFrame() {
  assert.equal(frames.size, 1);
  const [id, fn] = frames.entries().next().value;
  frames.delete(id);
  fn();
}
const writes = [];
function row(length, width, fit, strip = false) {
  return { children: { length }, get clientWidth() {
    assert.equal(writes.length, 0, '测量前已改动网格');
    return width;
  }, classList: { contains: name => name === 'is-fit' ? fit : name === 'continue-strip' && strip, toggle(name, value) {
    assert.equal(name, 'is-fit'); fit = value; writes.push(value);
  } } };
}
const rows = [row(0, 0, true), row(4, 247, false), row(4, 246, true), row(2, 300, true), row(2, 300, false, true)];
content.querySelectorAll = () => rows;
ctx.getComputedStyle = () => ({ paddingLeft: '10px', paddingRight: '10px', columnGap: '10px' });
ctx.filmFitTimer = 0;
ctx.clearTimeout = noop;
ctx.setTimeout = fn => fn();
ctx.scheduleFilmFit(); ctx.scheduleFilmFit(); runFrame();
assert.deepEqual(writes, [false, true, false]);
writes.length = 0;
ctx.fitFilmRows();
assert.deepEqual(writes, []);

// 从真实 prepare 进入拖动，挂载后禁止读取布局，横向滚动只能在首帧样式就位后恢复。
let mounted = false, scrollReads = 0;
const restored = [], layers = [];
function node() {
  return { style: {}, classList: { add: noop }, appendChild: noop, setAttribute: noop,
    removeAttribute: noop, remove: noop, cloneNode: node, querySelector: () => null,
    querySelectorAll(selector) {
      if (!selector.includes('.film-row')) return [];
      return [0, 1].map(index => ({ set scrollLeft(value) {
        assert.ok(layers.some(layer => layer.className === 'card-transition-surface' && layer.style.transform));
        restored.push([index, value]);
      } }));
    }, contains: () => true };
}
app.getBoundingClientRect = () => {
  assert.ok(!mounted); return { left: 0, top: 0, width: 360, height: 720 };
};
app.appendChild = child => { mounted = true; layers.push(child); };
ctx.document.createElement = node;
ctx.getComputedStyle = () => {
  assert.ok(!mounted); return { color: 'rgb(0,0,0)', getPropertyValue: () => '22px' };
};
const bounds = { x: 10, y: 40, w: 120, h: 180 };
const live = new window.HGCardTransition({ app, content: node(),
  scroll: { get scrollTop() { assert.ok(!mounted); scrollReads++; return 42; } },
  source: { bounds, art: bounds, radius: 10, element: node(), header: node(), compact: node(), extras: [],
    image: 'cover', imageWidth: 100, imageHeight: 150, imagePosition: [.5,.5], titleSize: 14, titleColor: 'rgb(1,2,3)' },
  snapshot: { scrollTop: 15, pageNode: node(), horizontalScroll: [0, 23] } });
live.open();
assert.equal(scrollReads, 1);
assert.deepEqual(restored, [[1, 23]]);
assert.ok(!live.shadow);
function checkCrop(width, height) {
  const factors = layer => layer.style.transform.match(/scale\(([^,]+),([^)]+)\)$/).slice(1).map(Number);
  const [cx, cy] = factors(live.photo), [ix, iy] = factors(live.image);
  assert.ok(Math.abs(360 * cx - width) < .001 && Math.abs(720 * cy - height) < .001);
  assert.ok(Math.abs(cx * ix - cy * iy) < .0001, '裁切后图片变形');
  assert.ok(Math.abs(cx * ix - Math.max(width / 360, height / 540)) < .0001);
}
checkCrop(120, 180);
const opening = springs[springs.length - 1];
opening.onUpdate(.5);
checkCrop(240, 282.5);
assert.ok(!live.photo.style.clipPath);
assert.equal(live.shade.style.opacity, '0.5');
assert.ok(live.begin());
const before = live.surface.style.transform;
live.drag(1, 10, .1); live.drag(5, 45, .3);
assert.equal(live.surface.style.transform, before);
runFrame();
assert.notEqual(live.surface.style.transform, before);
assert.equal(live.shadow.style.transform, live.surface.style.transform);
assert.equal(live.current.y, live.dragBase.y + 45);
live.drag(6, 55, .4);
preference.matches = true;
listeners.forEach(fn => fn());
assert.equal(frames.size, 0);
assert.equal(live.phase, 'opened');
assert.ok(!classes.has('card-transition-active'));
assert.equal(live.photo, null);
live.dispose();
assert.equal(listeners.size, 1);
assert.equal(window.HGCardTransition.capture({}), null);
const count = animations.length;
ctx.setRoute('library');
preference.matches = false;
delete content.animate;
ctx.setRoute('home');
assert.equal(animations.length, count);
async function checkLocalEntry() {
  const titles = [];
  content.animate = () => assert.fail('片单与设置切换不应移动整个长列表');
  ctx.document.querySelector = selector => !selector.startsWith('#content ') ? null : ({ animate(frames) {
    titles.push([selector, frames[0].transform]);
    return { cancel: noop };
  } });
  ctx.setRoute('library');
  ctx.setRoute('settings');
  await Promise.resolve();
  assert.deepEqual(titles, [['#content .settings-main h1','translateX(8px)']]);
  ctx.setRoute('library');
  await Promise.resolve();
  assert.deepEqual(titles[1], ['#content .library-page .my-heading','translateX(-8px)']);
  ctx.setRoute('settings');
  window.HGMotion.stop();
  await Promise.resolve();
  assert.equal(titles.length, 2, '手势接管后不再播放迟到的入场动画');
}
checkLocalEntry().then(() => console.log('底栏、片单管理、搜索、局部入场、列表批量布局、卡片裁切与中断、减弱动效和旧内核回归通过'));
