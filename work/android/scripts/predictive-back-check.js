'use strict';
// 跑真实路由和预测返回脚本，手动推进帧、计时器和页面替换，重放已撤销的回调。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const w = vm.createContext({});
w.window = w;
for (const name of ['app-route.js', 'app-predictive-back.js']) {
  vm.runInContext(fs.readFileSync(path.join(dir, name), 'utf8'), w, { filename: name });
}
// 此时 app.js 尚未执行，加载和空清理都不应读页面变量。
const { hgPredictiveBackStart: start, hgPredictiveBackProgress: progress,
  hgPredictiveBackCancel: cancel, hgPredictiveBackCommit: commit, clearPredictivePreview: clear } = w;
clear();

class Element {
  constructor() {
    this.children = [];
    this.parentNode = null;
    this.style = { removeProperty(key) { delete this[key]; } };
  }
  get firstChild() { return this.children[0] || null; }
  get firstElementChild() { return this.firstChild; }
  get isConnected() { return app.contains(this); }
  contains(node) { return this === node || this.children.some(child => child.contains(node)); }
  appendChild(node) { node.remove(); this.children.push(node); node.parentNode = this; }
  removeChild(node) { this.children.splice(this.children.indexOf(node), 1); node.parentNode = null; }
  remove() { if (this.parentNode) this.parentNode.removeChild(this); }
  setAttribute(key, value) { this[key] = value; }
  querySelectorAll(selector) { return selector.includes('.film-row') && this.contains(source) ? [row] : []; }
}
const app = new Element(), content = new Element(), page = new Element(), source = new Element();
const row = {}, scroll = new Element(), classes = new Set();
app.classList = { add: key => classes.add(key), remove: key => classes.delete(key) };
app.appendChild(content);
content.appendChild(page);
const state = { route: 'search' };
const snapshot = { source: 'a', pageNode: source, scrollTop: 379, horizontalScroll: [43] };
const frames = new Map(), timers = new Map(), observers = new Set();
let nextId = 0;
function schedule(queue, fn, delay) {
  const id = nextId++;
  queue.set(id, { fn, delay });
  return id;
}
function only(queue, delay) {
  assert.equal(queue.size, 1);
  const [id, task] = queue.entries().next().value;
  assert.equal(task.delay, delay);
  return () => { queue.delete(id); task.fn(); };
}
Object.assign(w, {
  content, scroll, state, screenSnapshots: { home: snapshot }, HG_SOURCE_KEY: 'a',
  reducedMotionQuery: { matches: false }, isRootColumn: () => state.route === 'home',
  confirmOverlay: { hidden: true }, unlockOverlay: { hidden: true }, searchHistoryPanel: { hidden: true },
  document: { createElement: () => new Element(), getElementById: id => id === 'app' ? app : { hidden: true } },
  requestAnimationFrame: fn => schedule(frames, fn), cancelAnimationFrame: id => frames.delete(id),
  setTimeout: (fn, delay) => schedule(timers, fn, delay), clearTimeout: id => timers.delete(id),
  MutationObserver: class {
    constructor(fn) { this.notify = fn; }
    observe(target, options) { assert.equal(target, content); assert.ok(options.childList); observers.add(this); }
    disconnect() { observers.delete(this); }
  }
});
function preview() {
  assert.equal(app.children.length, 2);
  const layer = app.children[1];
  assert.equal(layer.className, 'back-preview');
  assert.equal(layer['aria-hidden'], 'true');
  assert.ok(layer.contains(source) && classes.has('predictive-active'));
  return layer;
}
function released(parent = null) {
  assert.equal(source.parentNode, parent);
  assert.equal(app.children.length, 1);
  assert.ok(!classes.has('predictive-active'));
  assert.equal(scroll.style.transition, undefined);
  assert.equal(scroll.style.transform, undefined);
  assert.deepEqual([frames.size, timers.size, observers.size], [0, 0, 0]);
}

// 减弱动效、弹层、跨源或已上屏时不借节点。没有预览时透传普通返回结果。
w.reducedMotionQuery.matches = true;
assert.equal(start(false), false);
w.reducedMotionQuery.matches = false;
w.confirmOverlay.hidden = false;
assert.equal(start(false), false);
w.confirmOverlay.hidden = true;
w.HG_SOURCE_KEY = 'b';
assert.equal(start(false), false);
w.HG_SOURCE_KEY = 'a';
w.mountScreen(source);
assert.equal(start(false), false);
released(content);
w.mountScreen(page);
w.hgBack = () => false;
assert.equal(commit(), false);
released();

// 第一帧句柄为 0。同一帧只画最新进度，取消后迟到的帧不能覆盖回弹。
assert.equal(start(true), true);
assert.equal(preview().firstChild.style.transform, 'translateY(-379px)');
assert.equal(row.scrollLeft, 43);
progress(.2); progress(.75); only(frames)();
assert.equal(scroll.style.transform, 'translate3d(-75%,0,0)');
progress(2);
const staleFrame = only(frames);
cancel(); cancel(); progress(.6);
assert.equal(frames.size, 0);
staleFrame();
assert.equal(scroll.style.transform, 'translate3d(0,0,0)');
const staleCancel = only(timers, 180);
staleCancel();
released();

// 提交动画中重启，旧提交既不能导航，也不能取消新帧。
let backs = 0;
w.hgBack = () => { backs++; return true; };
assert.ok(start(false));
progress(.3);
assert.ok(commit());
assert.equal(frames.size, 0);
assert.equal(scroll.style.transform, 'translate3d(100%,0,0)');
const staleCommit = only(timers, 150);
assert.ok(start(false));
assert.equal(timers.size, 0);
progress(2);
staleFrame(); staleCancel(); staleCommit();
assert.equal(backs, 0);
assert.equal(scroll.style.transform, undefined);
only(frames)();
assert.equal(scroll.style.transform, 'translate3d(100%,0,0)');

// 未换页时保留预览。下一手势接管时立刻断开观察并撤掉兜底。
function waitForPage() {
  assert.ok(commit());
  only(timers, 150)();
  assert.equal(observers.size, 1);
  const [observer] = observers;
  observer.notify();
  preview();
  return { notify: observer.notify, fallback: only(timers, 1500) };
}
const old = waitForPage();
assert.equal(backs, 1);
assert.ok(start(true));
assert.deepEqual([timers.size, observers.size], [0, 0]);
const next = preview();
w.mountScreen(new Element());
old.notify(); old.fallback();
assert.equal(preview(), next);
assert.equal(backs, 1);
const pending = waitForPage();
w.mountScreen(source);
pending.notify();
released(content);
w.mountScreen(page);
assert.ok(start(false));
waitForPage().fallback();
released();

// 同步接回原节点、普通返回失败、同步重入和外部清理。
w.hgBack = () => { w.mountScreen(source); return true; };
assert.ok(start(false)); commit(); only(timers, 150)();
released(content);
w.mountScreen(page);
w.hgBack = () => false;
assert.ok(start(false)); commit(); only(timers, 150)();
released();
w.hgBack = () => { throw Error('返回异常'); };
assert.ok(start(false)); commit();
assert.throws(only(timers, 150), /返回异常/);
released();
w.hgBack = () => start(true);
assert.ok(start(false)); commit(); only(timers, 150)();
preview();
assert.deepEqual([timers.size, observers.size], [0, 0]);
progress(.5); clear(); clear();
released();

// 设置页借用媒体库快照，复制顶栏时去掉重复 ID。回弹中重启也要撤掉旧计时器。
state.route = 'settings';
state.libraryQuery = '海';
w.screenSnapshots.library = snapshot;
const input = { id: 'search', removeAttribute(name) { delete this[name]; } }, settings = {};
w.document.querySelector = () => ({ cloneNode() {
  const header = new Element();
  header.querySelector = selector => selector === '.search-input' ? input : settings;
  header.querySelectorAll = selector => selector === '[id]' ? [input] : [];
  return header;
} });
assert.ok(start(false));
assert.equal(preview().children.length, 2);
assert.equal(input.value, '海');
assert.equal(input.id, undefined);
assert.equal(settings.hidden, false);
cancel();
const interrupted = only(timers, 180);
assert.ok(start(true));
assert.equal(timers.size, 0);
interrupted();
preview(); clear();
released();

// 详情卡片由自身驱动，不借页面节点，也不接管卡片自行发起的拖动。
state.route = 'detail';
const calls = [];
w.detailCard = {
  phase: 'opened',
  begin() { if (this.phase === 'dragging') return false; this.phase = 'dragging'; return true; },
  predictive(value, right) { calls.push([value, right]); },
  cancel() { calls.push('取消'); this.phase = 'opened'; },
  close() { calls.push('关闭'); this.phase = 'closing'; }
};
assert.ok(start(true)); progress(-1); cancel();
w.detailCard.begin();
assert.equal(start(false), false);
progress(.3); cancel();
assert.equal(w.detailCard.phase, 'dragging');
w.detailCard.phase = 'opened';
assert.ok(start(false)); progress(2); assert.ok(commit());
assert.deepEqual(calls, [[0, true], '取消', [1, false], '关闭']);
released();
console.log('预测返回通过：加载、预览借还、进度合帧、取消、同步和异步提交、超时、连续手势与详情卡片');
