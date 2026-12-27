'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const events = {}, timers = new Set(), changes = [];
let now = 100, focused = false, reduced = false;
const state = { route:'home', home:{featured:[{},{},{}]}, banner:2, category:{items:[{},{}]}, categoryBanner:0 };
const listen = (name, callback) => { events[name] = callback; };
const content = { addEventListener:listen, querySelector:selector => selector === '.hero' || focused };
const w = vm.createContext({ state, routeToken:1, content, scroll:{scrollTop:0}, asArray:Array.from,
  document:{hidden:false, addEventListener:listen}, performance:{now:() => now}, matchMedia:() => ({matches:reduced}),
  setTimeout(fn, ms) { const timer = {fn, ms}; timers.add(timer); return timer; }, clearTimeout:t => timers.delete(t) });
w.window = w;
vm.runInContext(fs.readFileSync(path.join(root, 'app-banner.js'), 'utf8'), w, {filename:'app-banner.js'});
const suppressed = w.bindBannerGestures(content);
w.changeBanner = (...args) => changes.push(args);
function touch(name, clientX, clientY = 0, count = 1) {
  const point = {clientX, clientY};
  events['touch' + name]({target:{closest:() => true}, touches:Array(count).fill(point), changedTouches:[point]});
}
function fire() {
  assert.equal(timers.size, 1);
  const [timer] = timers;
  assert.equal(timer.ms, 6500);
  timers.delete(timer);
  timer.fn();
}

w.scheduleBannerAuto();
touch('start', 130);
assert.equal(timers.size, 0);
touch('end', 60);
assert.deepEqual(changes.pop(), [0, 1]);
now += 399;
assert.equal(suppressed(), true);
now += 1;
assert.equal(suppressed(), false);
touch('start', 50);
touch('end', 51);
assert.equal(suppressed(), false);
touch('start', 50);
touch('end', 110, 80);
assert.equal(suppressed(), true);
now += 500;
touch('start', 50);
touch('move', 70);
touch('end', 50);
assert.equal(suppressed(), true);
touch('start', 100);
touch('cancel', 60);
touch('end', 10);
touch('start', 100);
touch('start', 90, 0, 2);
touch('end', 10);
touch('start', 100);
state.route = 'category';
w.routeToken++;
touch('end', 10);
assert.equal(suppressed(), false);
assert.equal(timers.size, 0);
assert.deepEqual(changes, []);
touch('start', 30);
touch('end', 95);
assert.deepEqual(changes.pop(), [1, -1]);

w.scheduleBannerAuto();
focused = true;
fire();
focused = false;
w.scroll.scrollTop = 400;
fire();
w.scroll.scrollTop = 0;
assert.deepEqual(changes, []);
w.document.hidden = true;
events.visibilitychange();
assert.equal(timers.size, 0);
w.document.hidden = false;
events.visibilitychange();
fire();
assert.deepEqual(changes.pop(), [1, 1, true]);
w.scheduleBannerAuto();
w.routeToken++;
fire();
assert.deepEqual(changes, []);
reduced = true;
w.scheduleBannerAuto();
assert.equal(timers.size, 0);
console.log('轮播检查通过，覆盖滑动方向、误触、取消、多指、切页、可见性和自动切换');
