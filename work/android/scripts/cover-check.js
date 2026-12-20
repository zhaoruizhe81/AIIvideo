'use strict';
// node scripts/cover-check.js [转译目录]。只模拟桥、图片事件、时间和视口。
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const source = fs.readFileSync(path.join(root, 'cover.js'), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));
const bytes = 'data:image/jpeg;base64,AA==';

function image(id, top = 0, left = 0) {
  const classes = new Set(['loading']);
  const poster = { classList: {
    add: name => classes.add(name), remove: (...names) => names.forEach(name => classes.delete(name))
  } };
  return {
    dataset: { cover: 'https://cdn.test/' + id }, isConnected: true, naturalWidth: 0,
    classes, decodes: 0, classList: { contains: name => name === 'hero-image' && id === 'hero' },
    closest(selector) { return selector === '.poster' ? poster : selector === '.hero' ? this : null; },
    colors: {}, style: { setProperty(name, value) { this[name] = value; } },
    hasAttribute(name) { return name in this; },
    removeAttribute(name) { delete this[name]; this.naturalWidth = 0; },
    box: { top, bottom: top + 80, left, right: left + 60 },
    getBoundingClientRect() { assert.fail('同步读取图片布局'); },
    decode() { this.decodes++; return new Promise(resolve => { this.decoded = resolve; }); },
    loaded() { this.naturalWidth = 100; this.onload(); }
  };
}

function page(images) {
  const calls = [], observed = new Set(), listeners = {}, timers = [];
  let notify, rootBounds, notifyRetry, now = 1000;
  const retryTargets = new Set();
  const content = { images, scans: 0, querySelectorAll() { this.scans++; return this.images; } };
  const scroll = { get scrollTop() { assert.fail('同步读取滚动位置'); },
    addEventListener(name, fn) { listeners[name] = fn; },
    getBoundingClientRect() { assert.fail('同步读取容器布局'); } };
  const window = { addEventListener: scroll.addEventListener };
  const document = { hidden: false, addEventListener: scroll.addEventListener };
  vm.runInNewContext(source, {
    window, document, URL, console: { warn() {} }, Date: { now: () => now },
    localStorage: { getItem: () => JSON.stringify({ 'https://cdn.test/hero': { light: 'pink', dark: 'red' } }) },
    setTimeout(fn, delay) { const timer = { fn, delay, at: now + delay }; timers.push(timer); return timer; },
    clearTimeout(timer) { const index = timers.indexOf(timer); if (index >= 0) timers.splice(index, 1); },
    IntersectionObserver: class {
      constructor(fn, options) {
        assert.equal(options.root, scroll);
        this.targets = options.rootMargin ? observed : retryTargets;
        if (!options.rootMargin) { notifyRetry = fn; return; }
        notify = fn;
        const [y, x] = options.rootMargin.split(' ').map(value => parseInt(value, 10));
        rootBounds = { top: -y, bottom: 600 + y, left: -x, right: 360 + x };
      }
      observe(target) { this.targets.add(target); }
      unobserve(target) { this.targets.delete(target); }
      takeRecords() { return []; }
      disconnect() { this.targets.clear(); }
    }
  }, { filename: 'cover.js' });
  const cover = window.HGCover.create({ content, scroll, api(action, { url }) {
    assert.equal(action, 'cover');
    return new Promise((resolve, reject) => calls.push({ url, resolve, reject }));
  } });
  function intersect(targets, isIntersecting = true) {
    notify(targets.filter(target => observed.has(target)).map(target => ({ target, isIntersecting,
      rootBounds, boundingClientRect: target.box })));
  }
  function visible(targets, isIntersecting = true) {
    notifyRetry(targets.filter(target => retryTargets.has(target)).map(target => ({ target, isIntersecting })));
  }
  async function advance(ms) {
    const until = now + ms;
    while (timers.length) {
      timers.sort((a, b) => a.at - b.at);
      if (timers[0].at > until) break;
      const timer = timers.shift();
      now = timer.at;
      timer.fn();
      await tick();
    }
    now = until;
  }
  return { cover, calls, content, observed, intersect, listeners, timers, visible, advance, document };
}

async function list() {
  const cards = Array.from({ length: 2000 }, (_, i) => image(i, i < 10 ? 700 : 5000));
  cards[0] = image('横向预热', 0, 420);
  const p = page(cards);
  const preload = p.cover.get('https://cdn.test/banner');
  p.cover.hydrate();
  p.cover.hydrateList([image('追加', 9000)]);
  assert.equal(p.calls.length, 0);
  const visible = image('可见');
  p.cover.observe(visible);
  p.intersect([...cards.slice(0, 10), visible]);
  assert.equal(p.calls[0].url, visible.dataset.cover);
  assert.equal(p.calls.length, 4);
  p.intersect(cards.slice(0, 10), false);
  p.calls.forEach(call => call.resolve(bytes));
  await tick();
  assert.equal(p.calls.length, 5);
  assert.equal(p.calls[4].url, 'https://cdn.test/banner');
  assert.equal(p.timers.length, 0);
  p.calls[4].resolve(bytes);
  assert.equal(await preload, bytes);
  assert.ok(cards.every(card => !card.src && !card.dataset.loading));
  p.intersect([cards[0]]);
  await tick();
  assert.equal(cards[0].src, bytes);
  assert.equal(p.calls.length, 5);
  p.listeners.scroll?.();
  assert.equal(p.content.scans, 1);
  assert.equal(p.timers.length, 0);
}

async function standalone() {
  const p = page([]);
  const preload = p.cover.get('https://cdn.test/solo');
  assert.equal(p.cover.get('https://cdn.test/solo?q=1'), preload);
  assert.equal(p.calls.length, 0);
  assert.ok(p.timers[0].delay > 0 && p.timers[0].delay <= 100);
  p.timers[0].fn();
  assert.equal(p.calls.length, 1);
  p.calls[0].resolve(bytes);
  await tick();
  assert.equal(await preload, bytes);
}

async function cancelDecode() {
  const cards = Array.from({ length: 6 }, (_, i) => image(i));
  const p = page(cards);
  p.cover.hydrate();
  p.intersect(cards);
  p.calls.forEach(call => call.resolve(bytes));
  await tick();
  cards.slice(0, 4).forEach(card => card.loaded());
  assert.equal(p.calls.length, 4);
  p.intersect([cards[0]], false);
  await tick();
  assert.equal(p.calls[4].url, cards[4].dataset.cover, '取消后无需等待 decode 或超时');
  assert.equal(p.timers.length, 3);
  cards[0].decoded();
  await tick();
  assert.equal(p.calls.length, 5, '解码晚到不可重复释放');
  assert.ok(!cards[0].src && !cards[0].classes.has('has-image'));
  p.timers[0].fn();
  await tick();
  assert.ok(cards[1].classes.has('has-image'));
  assert.equal(p.calls[5].url, cards[5].dataset.cover);
}

async function restore() {
  const hero = image('hero'), twin = image('hero?q=1'), other = image('hero');
  other.dataset.cover = 'https://other.test/hero';
  const p = page([hero, twin, other]);
  p.cover.hydrate();
  assert.equal(p.calls.length, 0);
  p.intersect(p.content.images);
  p.cover.hydrate();
  p.intersect(p.content.images);
  assert.equal(p.calls.length, 2);
  p.calls[0].resolve(bytes);
  await tick();
  hero.loaded();
  assert.equal(hero.decoding, 'async');
  assert.ok(hero.classes.has('loading'));
  hero.decoded();
  await tick();
  assert.equal(hero.style['--hero-tint-light'], 'pink');
  assert.ok(hero.classes.has('has-image'));
  twin.loaded();
  p.content.images = [];
  for (const card of [hero, twin, other]) card.isConnected = false;
  p.cover.hydrate();
  twin.decoded();
  p.calls[1].resolve(bytes);
  await tick();
  assert.ok(!other.src && !twin.src && !twin.dataset.retryAfter);
  const existing = image('已有');
  existing.src = bytes;
  p.content.images = [hero, twin, other, existing];
  for (const card of p.content.images) card.isConnected = true;
  p.cover.hydrate();
  p.intersect(p.content.images);
  await tick();
  assert.equal(p.calls.length, 2);
  assert.ok(!p.observed.has(hero) && !p.observed.has(existing));
  assert.equal(hero.decodes, 1);
  assert.equal(other.src, bytes);
  twin.decode = undefined;
  twin.loaded();
  await tick();
  assert.ok(twin.classes.has('has-image'));
}

async function retry() {
  const card = image('失败');
  const p = page([card]);
  p.cover.hydrate();
  p.intersect([card]);
  p.calls[0].reject(new Error('网络'));
  await tick();
  assert.equal(card.src, card.dataset.cover);
  card.onerror();
  await tick();
  assert.equal(card.dataset.retryAfter, '31000');
  p.cover.hydrate();
  p.intersect([card]);
  p.visible([card]);
  p.cover.retry();
  assert.equal(p.calls.length, 1);
  p.listeners.online();
  p.calls[1].resolve(bytes);
  await tick();
  card.onerror();
  await tick();
  assert.equal(card.dataset.retryAfter, '301000');
  assert.ok(card.classes.has('fallback'));
  p.listeners.online();
  p.cover.retry(true);
  await p.advance(299999);
  assert.equal(p.calls.length, 2);
  p.intersect([card], false);
  p.cover.retry(true);
  await p.advance(1000);
  assert.equal(p.calls.length, 2);
  p.intersect([card]);
  p.visible([card]);
  assert.equal(p.calls.length, 3);
}

async function backoff() {
  const card = image('退避');
  const p = page([card]);
  p.cover.hydrate();
  p.intersect([card]);
  p.calls[0].reject(new Error('断线'));
  await tick();
  const stale = card.onload;
  await p.advance(8000);
  assert.ok(!card.src && card.classes.has('fallback'));
  p.visible([card]);
  await p.advance(29999);
  assert.equal(p.calls.length, 1);
  await p.advance(1);
  p.calls[1].reject(new Error('断线'));
  await tick();
  stale();
  assert.equal(card.decodes, 0);
  card.onerror();
  await tick();
  assert.equal(p.timers.length, 1);
  assert.equal(p.timers[0].delay, 60000);
  p.document.hidden = true;
  p.listeners.visibilitychange();
  await p.advance(61000);
  assert.equal(p.calls.length, 2);
  p.document.hidden = false;
  p.listeners.visibilitychange();
  p.calls[2].resolve(bytes);
  await tick();
  card.loaded();
  card.decoded();
  await tick();
  assert.ok(card.classes.has('has-image') && !card.dataset.retryAfter);
  assert.equal(p.timers.length, 0);
}

async function outage() {
  const cards = Array.from({ length: 10 }, (_, i) => image(i));
  const p = page(cards);
  p.cover.hydrate();
  p.intersect(cards);
  p.listeners.offline();
  p.calls.forEach(call => call.reject(new Error('断线')));
  await tick();
  assert.ok(cards.every(card => !card.src));
  p.visible(cards.slice(0, 7));
  await p.advance(90000);
  assert.equal(p.calls.length, 4);
  p.listeners.online();
  p.listeners.online();
  p.cover.retry(true);
  assert.equal(p.calls.length, 5);
  assert.equal(p.timers.length, 1);
  await p.advance(250);
  assert.equal(p.calls.length, 6);
  p.visible(cards.slice(1), false);
  p.calls[5].resolve(bytes);
  p.calls[4].reject(new Error('断线'));
  await tick();
  cards[0].onerror();
  await tick();
  p.listeners.online();
  await p.advance(2000);
  assert.equal(p.calls.length, 6);
  assert.ok(!cards[1].src);
  p.visible([cards[4]]);
  assert.equal(p.calls.length, 7);
  assert.equal(p.calls[6].url, cards[4].dataset.cover);
}

async function saturated() {
  const cards = Array.from({ length: 8 }, (_, i) => image(i));
  const p = page(cards);
  p.listeners.offline();
  p.cover.hydrate();
  p.intersect(cards);
  p.visible(cards);
  assert.equal(p.calls.length, 0);
  p.listeners.online();
  await p.advance(10000);
  assert.equal(p.calls.length, 4);
  assert.equal(p.timers.length, 0);
  p.calls.forEach(call => call.resolve(bytes));
  await tick();
  cards.slice(0, 4).forEach(card => { card.loaded(); card.decoded(); });
  await tick();
  assert.equal(p.calls.length, 5, '同时释放四席也只补一张');
  await p.advance(249);
  assert.equal(p.calls.length, 5);
  await p.advance(1);
  assert.equal(p.calls.length, 6);
  p.content.images = [];
  cards.forEach(card => { card.isConnected = false; });
  p.cover.hydrate();
  p.calls.slice(4).forEach(call => call.reject(new Error('旧页面')));
  await tick();
  assert.equal(p.timers.length, 0);
  assert.ok(cards.slice(4).every(card => !card.src && !card.dataset.retryAfter));
}

(async () => {
  await list();
  await standalone();
  await cancelDecode();
  await restore();
  await retry();
  await backoff();
  await outage();
  await saturated();
  console.log('封面回归通过（无同步布局读取、首屏优先、并发与预取、取消与超时、长列表、缓存恢复、调色、断网与可见恢复、分档退避、过期回调）');
})().catch(error => { console.error(error); process.exitCode = 1; });
