'use strict';
// 执行真实校正、缓存、预热和导航代码。手动触发计时器、交错返回请求，避免依赖运行速度。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const tick = () => new Promise(resolve => setImmediate(resolve));
const page = id => ({items:[{id, title:id}]});
const noop = () => {};

function load(w, files) {
  for (const file of files) {
    vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file});
  }
}

function fixture(storage = new Map()) {
  const calls = [], timers = new Set();
  const state = {route:'category', tab:'demo', sub:{demo:1}, category:page('中')};
  const pending = (action, args, timeout, priority = args.priority) =>
    new Promise((resolve, reject) => calls.push({action, args, timeout, priority, resolve, reject}));
  const w = vm.createContext({state, routeToken:1, HG_SOURCE_KEY:'A', HG_CACHE_SCOPE:'源甲',
    console:{log:noop, warn:noop}, document:{hidden:false, addEventListener:noop},
    performance:{now:() => 100}, remainingBudget:deadline => deadline - 100,
    localStorage:{getItem:key => storage.get(key), setItem:(key,value) => storage.set(key,value),
      removeItem:key => storage.delete(key), get length() { return storage.size; }, key:i => [...storage.keys()][i]},
    setTimeout(fn, ms) { const timer = {fn, ms}; timers.add(timer); return timer; },
    clearTimeout:timer => timers.delete(timer),
    siteUi:() => ({categoryIds:{demo:['左','中','右']}}), subIndex:tab => state.sub[tab],
    asArray:x => Array.isArray(x) ? x : [], netCoolingDown:() => false,
    api:pending, bridgeCall:pending, spiderIdOf:() => w.spider || '',
    spiderMetaOf:async () => ({caps:['reconcile']})});
  w.window = w;
  load(w, ['app-cache.js','app-reconcile.js','app-preload.js','app-banner.js','app-catalog.js','app-nav.js']);
  function fire(ms) {
    assert.equal(timers.size, 1, `应只剩一个 ${ms} 毫秒计时器`);
    const [timer] = timers;
    assert.equal(timer.ms, ms);
    timers.delete(timer);
    return timer.fn();
  }
  return {w, state, calls, timers, fire, storage};
}

async function cards() {
  const {w, calls, storage} = fixture();
  for (const name of ['warmupTimer','warming','reconciledFixes','reconcileUnsupported','restReconcileBroken']) {
    assert.equal(vm.runInContext(`typeof ${name}`, w), 'undefined', `${name} 不应泄露到全局`);
  }
  const first = {id:'007', title:'旧'}, second = {id:'007', episodeLabel:'保留'};
  const rows = w.homeItems({featured:[first], newest:{items:[second, {id:'a/b'}]}});
  let patches = 0;
  const done = w.reconcileCards(rows, () => patches++);
  assert.equal(calls[0].action, 'detail');
  assert.equal(calls[0].args.id, '/api/reconcile?ids=007%2Ca%2Fb');
  assert.equal(calls[0].priority, 'background');
  assert.equal(calls[0].timeout, 2500);
  const fix = {id:'007', title:'真标题', cover:'真封面', badge:'更新'};
  calls[0].resolve(JSON.stringify({data:{items:[fix]}}));
  await done;
  assert.equal(patches, 1);
  assert.deepEqual(first, {id:'007', title:fix.title, cover:fix.cover, episodeLabel:fix.badge});
  assert.equal(second.episodeLabel, '保留');
  assert.equal(second.title, fix.title);
  const key = 'hgreconcile:default:' + w.cacheScope();
  assert.deepEqual(JSON.parse(storage.get(key)).items['007'], fix);

  // 冷启动先同步套用已有结果，隐藏时不补缺项。切源后同号卡片互不覆盖。
  const cold = fixture(storage), another = {id:'007'};
  cold.w.document.hidden = true;
  const applied = cold.w.reconcileCards([another, {id:'缺项'}], () => patches++);
  assert.equal(another.title, fix.title);
  await applied;
  assert.equal(patches, 2);
  cold.w.HG_SOURCE_KEY = 'B';
  const other = {id:'007'};
  await cold.w.reconcileCards([other]);
  assert.equal(other.title, undefined);
  assert.equal(cold.calls.length, 0);
  storage.set(key, JSON.stringify({savedAt:1, items:{'007':fix}}));
  const expired = fixture(storage);
  expired.w.netCoolingDown = () => true;
  await expired.w.reconcileCards([other]);
  assert.equal(storage.has(key), false);
  assert.equal(other.title, undefined);
  assert.equal(expired.calls.length, 0);
}

async function legacyStore() {
  const {w, storage, calls} = fixture();
  const key = 'hgreconcile:default:' + w.cacheScope();
  const items = {};
  for (let i = 0; i < 400; i++) items[`卡${i}`] = {title:`标题${i}`};
  storage.set(key, JSON.stringify({savedAt:Date.now(), items}));
  const row = {id:'卡1'};
  const pending = w.reconcileCards([row, {id:'new'}]);
  assert.equal(row.title, '标题1');
  assert.equal(calls[0].args.id, '/api/reconcile?ids=new');
  calls[0].resolve(page('new'));
  await pending;
  const saved = JSON.parse(storage.get(key)).items;
  assert.equal(Object.keys(saved).length, 400);
  assert.equal(saved['卡0'], undefined);
  assert.equal(saved.new.title, 'new');

  const failed = w.reconcileCards([{id:'x'}]);
  calls[1].reject(new Error('Expected URL scheme'));
  await failed;
  await w.reconcileCards([{id:'x'}]);
  assert.equal(calls.length, 2, '缺少 origin 时不应反复请求');
  w.HG_CACHE_SCOPE = '源乙';
  const retry = w.reconcileCards([row]);
  calls[2].resolve(page('卡1'));
  await retry;
  assert.equal(row.title, '卡1');
}

async function staleCards() {
  for (const invalidate of [w => w.routeToken++, w => w.HG_SOURCE_KEY = 'B', w => w.HG_CACHE_SCOPE = '源乙']) {
    const {w, calls, storage} = fixture();
    const row = {id:'1'};
    let patches = 0;
    const pending = w.reconcileCards([row], () => patches++);
    invalidate(w);
    calls[0].resolve(page('1'));
    await pending;
    assert.equal(row.title, undefined);
    assert.equal(patches, 0);
    assert.equal(storage.size, 0);
  }

  const {w, calls} = fixture();
  w.spider = 'shared';
  const rows = Array.from({length:35}, (_, i) => ({id:String(i)}));
  const probe = w.reconcileCards(rows);
  w.HG_CACHE_SCOPE = '源乙';
  await probe;
  assert.equal(calls.length, 0, '能力探测期间换源应停止调用');
  for (const why of ['超时','没有实现 reconcile']) {
    const pending = w.reconcileCards(rows);
    await tick();
    const call = calls.at(-1);
    assert.equal(call.action, 'spider');
    assert.equal(call.args.cap, 'reconcile');
    assert.equal(call.priority, 'background');
    assert.deepEqual([...call.args.args.ids], rows.slice(0, 30).map(row => row.id));
    call.reject(new Error(why));
    await pending;
  }
  await w.reconcileCards(rows);
  assert.equal(calls.length, 2, '超时应重试，明确缺少能力才停');
  w.HG_CACHE_SCOPE = '源丙';
  const retry = w.reconcileCards(rows);
  await tick();
  calls[2].resolve(page('0'));
  await retry;
  assert.equal(rows[0].title, '0', '同一脚本的其他源仍可校正');
}

async function warmup() {
  const {w, calls, timers, fire} = fixture();
  w.scheduleCategoryWarmup();
  const [replaced] = timers;
  w.scheduleCategoryWarmup();
  replaced.fn();
  assert.equal(calls.length, 0);
  const pending = fire(2500);
  await w.runCategoryWarmup();
  assert.deepEqual(calls.map(c => [c.action, c.args.id, c.args.page, c.priority]), [['category','右',1,'background']]);
  calls[0].resolve(page('右'));
  await tick();
  assert.equal(calls.length, 1);
  fire(400);
  await tick();
  assert.equal(calls[1].args.id, '左');
  calls[1].resolve(page('左'));
  await pending;
  for (const id of ['右','左']) assert.equal(w.readCache(`category:${id}:1`).data.items[0].id, id);
  await w.runCategoryWarmup();
  assert.equal(calls.length, 2, '新鲜缓存应跳过');
  assert.equal(timers.size, 0);
}

async function staleWarmup() {
  for (const invalidate of [w => w.routeToken++, w => w.HG_SOURCE_KEY = 'B', w => w.HG_CACHE_SCOPE = '源乙',
    w => w.state.sub.demo++, w => w.document.hidden = true, w => w.netCoolingDown = () => true]) {
    const {w, calls, fire, timers} = fixture();
    w.scheduleCategoryWarmup();
    invalidate(w);
    await fire(2500);
    assert.equal(calls.length, 0, '旧调度不得在新页面启动');
    assert.equal(timers.size, 0);
  }
  const {w, calls, storage, timers, fire} = fixture();
  const old = w.runCategoryWarmup();
  w.HG_CACHE_SCOPE = '源乙';
  w.scheduleCategoryWarmup();
  const fresh = fire(2500);
  assert.equal(calls.length, 2, '旧请求不应阻塞新源');
  calls[0].resolve(page('旧'));
  await old;
  assert.equal(storage.size, 0);
  await w.runCategoryWarmup();
  assert.equal(calls.length, 2, '旧请求结束不能释放新任务');
  calls[1].resolve(page('新'));
  await tick();
  assert.equal(w.readCache('category:右:1').data.items[0].id, '新');
  assert.equal(timers.size, 1);
  w.cancelCategoryWarmup();
  await fresh;
  assert.equal(timers.size, 0);
  assert.equal(calls.length, 2, '取消间隔等待后应直接退出');
  const next = w.runCategoryWarmup();
  assert.equal(calls[2].args.id, '左');
  w.cancelCategoryWarmup();
  calls[2].resolve(page('丢弃'));
  await next;
  assert.equal(w.readCache('category:左:1'), null);
}

// 经过真实目录合并逻辑。同身份换了配置地址，旧源在途的同参请求也必须隔离。
async function pendingScope() {
  const {w, state, calls} = fixture();
  state.sub.demo = 0;
  w.contentReady = null;
  w.shape = {apiPathFor:() => '/category', envelopeKey:() => '', adaptCategory:x => x};
  load(w, ['app-api.js','app-data.js']);
  const old = w.runCategoryWarmup();
  w.HG_CACHE_SCOPE = '源乙';
  const fresh = w.runCategoryWarmup();
  assert.equal(calls.length, 2, '同身份换源时目录请求被错误合并');
  calls[1].resolve(page('乙'));
  await fresh;
  calls[0].resolve(page('甲'));
  await old;
  assert.equal(w.readCache('category:中:1').data.items[0].id, '乙');
}

async function failedRefresh() {
  const {w, calls, timers} = fixture();
  Object.assign(w, {categoryObserver:null, setNav:noop, setRoute:noop, applySubSelection:noop,
    setCategoryBusy:noop, renderCategory:w.scheduleCategoryWarmup, renderError:noop});
  const loading = w.goCategory('demo');
  assert.equal(timers.size, 1);
  calls[0].reject(new Error('离线'));
  await loading;
  assert.equal(timers.size, 0, '分类刷新失败应清理预热调度');
  const old = w.goCategory('demo');
  w.HG_CACHE_SCOPE = '源乙';
  w.scheduleCategoryWarmup();
  calls[1].reject(new Error('旧源离线'));
  await old;
  assert.equal(timers.size, 1, '旧源刷新失败不得清掉新调度');
  w.cancelCategoryWarmup();
  assert.equal(timers.size, 0);
}

const guard = setTimeout(() => assert.fail('存在未结束的请求或计时器'), 5000);
Promise.all([cards(), legacyStore(), staleCards(), warmup(), staleWarmup(), pendingScope(), failedRefresh()]).then(() => {
  console.log('卡片校正、按源缓存、相邻预热、过期调度和回包隔离、取消及清理检查通过');
}).catch(error => { console.error(error); process.exitCode = 1; }).finally(() => clearTimeout(guard));
