'use strict';
// 真实导航、缓存及分页，用可控回包区分首帧和刷新完成后的状态。
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const noop = () => {};
const page = title => ({ items:[{id:title, title}], nextPage:2 });
const home = title => ({ featured:page(title).items });
const detail = (...numbers) => ({id:'007', episodes:numbers.map(number => ({number}))});

function fixture() {
  const calls = [], frames = [], errors = [], notices = [], plays = [], storage = new Map();
  const ids = Array.from({length:46}, (_, i) => `c${i}`);
  const state = {route:'home', tab:'home', sub:{demo:22}};
  const w = vm.createContext({state, routeToken:0, categoryObserver:null, listingObserver:null,
    clearTimeout:noop, detailCard:null, detailInflight:new Map(),
    HG_SOURCE_KEY:'A', HG_CACHE_SCOPE:'A', HGCardTransition:{capture:() => null},
    document:{hidden:false, addEventListener:noop, getElementById:() => null, querySelectorAll:() => []},
    content:{firstElementChild:{}, querySelector:() => null}, scroll:{scrollTop:0},
    compact:{querySelectorAll:() => [], classList:{remove:noop}},
    console:{warn:noop, log:noop}, setTimeout:fn => fn(),
    localStorage:{getItem:key => storage.get(key), setItem:(key,value) => storage.set(key,value),
      get length() { return storage.size; }, key:i => [...storage.keys()][i]},
    siteUi:() => ({categoryIds:{demo:ids}}), subIndex:tab => state.sub[tab] || 0,
    asArray:x => Array.isArray(x) ? x : [], setRoute:route => { state.route = route; },
    rememberScreen:noop, initDetailMarks:noop, readDetailMarks:noop,
    loadLibrary:() => new Promise(noop), netCoolingDown:() => false,
    renderSkeleton:() => frames.push('骨架'), renderError:(_,route) => errors.push(route),
    toast:text => notices.push(text), feedPlayer:{open:(_,ep) => plays.push(ep)},
    api(action,args,timeout,priority) {
      if (action === 'episode-progress') return Promise.resolve([]);
      return new Promise((resolve,reject) => calls.push({action,args,priority,resolve,reject}));
    }});
  w.window = w;
  for (const file of ['feed-episodes.js','feed-session.js','feed-player.js','app-cache.js','app-reconcile.js',
    'app-preload.js','app-banner.js','app-catalog.js','app-nav.js','app-detail.js']) {
    vm.runInContext(fs.readFileSync(path.join(root,file),'utf8'), w, {filename:file});
  }
  Object.assign(w, {stopBannerAuto:noop, reconcileCards:noop, refreshMissingImages:noop,
    renderHome:() => frames.push(state.home.featured[0].title),
    renderCategory:() => frames.push(state.category?.items[0]?.title || '骨架'),
    renderDetail:() => frames.push(state.detailLoading ? '加载中' : w.detailEpisodes().join(','))});
  function stale(key,data) { storage.set(w.cacheKeyOf(key), JSON.stringify({at:1,data})); }
  return {w,state,calls,frames,notices,errors,plays,stale};
}

async function catalogs() {
  for (const [key,make,open] of [['home',home,w => w.goHome()], ['category:c22:1',page,w => w.goCategory('demo')]]) {
    const {w,stale,calls,frames,notices,errors} = fixture();
    stale(key,make('旧'));
    const pending = open(w);
    assert.deepEqual(frames,['旧']);
    assert.equal(calls[0].priority,'background');
    calls[0].reject(new Error('离线'));
    await pending;
    const empty = open(w);
    calls[1].resolve(key === 'home' ? {featured:[]} : {items:[]});
    await empty;
    assert.equal(w.readCache(key).at,1);
    assert.deepEqual([...errors,...notices],[]);
    const slow = open(w), fast = open(w);
    calls[3].resolve(make('新'));
    await fast;
    calls[2].resolve(make('迟到'));
    await slow;
    assert.equal(frames.at(-1),'新');
    assert.equal(JSON.stringify(w.readCache(key).data),JSON.stringify(make('新')));
    await open(w);
    assert.equal(calls.length,4);
    const cold = fixture();
    const first = open(cold.w);
    assert.equal(cold.calls[0].priority,'normal');
    cold.calls[0].reject(new Error('断开'));
    await first;
    assert.deepEqual(cold.errors,[key.split(':')[0]]);
  }
  const {w,state,stale,calls} = fixture();
  stale('category:c22:1',page('旧'));
  const refresh = w.goCategory('demo');
  const more = w.loadMoreCategory();
  assert.equal(calls[1].args.page,2);
  calls[1].resolve(page('下一页'));
  await more;
  calls[0].resolve(page('新'));
  await refresh;
  assert.equal(state.category.items.map(row => row.title).join(','),'旧,下一页');
  assert.equal(w.readCache('category:c22:1').data.items[0].title,'新');
}

async function details() {
  {
    const {w,calls} = fixture();
    const old = w.fetchDetail('007','background');
    const current = w.fetchDetail('007');
    assert.equal(w.fetchDetail('007'),current);
    assert.equal(w.fetchDetail('007','background'),current);
    assert.deepEqual(calls.map(c => c.priority),['background','interactive']);
    calls[1].resolve(detail(1,2));
    await current;
    calls[0].resolve(detail(1));
    await assert.rejects(old,/过期/);
    assert.equal(w.readCache('detail:007').data.episodes.length,2);
  }
  for (const episode of [2,3]) {
    const {w,stale,calls,frames,plays,errors,notices} = fixture();
    stale('detail:007',detail(1,2));
    const resume = w.resumeEpisode('007',episode,false);
    assert.equal(calls[0].priority,episode === 2 ? 'background' : 'interactive');
    assert.equal(frames[0],'1,2');
    assert.deepEqual(plays,episode === 2 ? [2] : []);
    calls[0].reject(new Error('连接中断'));
    await resume;
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual([...errors,...notices],[]);
    assert.equal(w.readCache('detail:007').at,1);
  }
  const {w,calls,stale,plays} = fixture();
  stale('detail:007',detail(1));
  const resume = w.resumeEpisode('007',2,false);
  calls[0].resolve(detail(1,2));
  await resume;
  assert.deepEqual(plays,[2]);
  const empty = w.goDetail('007');
  calls[1].resolve(detail());
  await empty;
  assert.equal(w.detailEpisodes().join(','),'1,2');
  assert.equal(w.readCache('detail:007').data.episodes.length,2);
  const old = w.fetchDetail('007');
  w.HG_SOURCE_KEY = w.HG_CACHE_SCOPE = 'B';
  const fresh = w.fetchDetail('007');
  calls[2].resolve(detail(4));
  await assert.rejects(old,/过期/);
  assert.equal(w.readCache('detail:007'),null);
  assert.equal(w.fetchDetail('007'),fresh);
  calls[3].resolve(detail(5));
  await fresh;
  assert.equal(w.readCache('detail:007').data.episodes[0].number,5);
}

async function warmup() {
  for (const mode of ['正常','首项','失败','隐藏','冷却','切页','后台','暂停','已有缓存']) {
    const {w,state,calls} = fixture();
    Object.assign(state,{route:'category',tab:'demo',category:page('当前')});
    if (mode === '首项') state.sub.demo = 0;
    if (mode === '已有缓存') w.writeCache('category:c23:1',page('已缓存'));
    w.document.hidden = mode === '后台';
    w.netCoolingDown = () => mode === '暂停';
    w.api = async (_,args) => {
      calls.push(args.id);
      if (mode === '失败') throw new Error('断开');
      if (mode === '隐藏') w.document.hidden = true;
      if (mode === '冷却') w.netCoolingDown = () => true;
      if (mode === '切页') w.routeToken++;
      return page(args.id);
    };
    await w.runCategoryWarmup();
    const expected = {正常:['c23','c21'],首项:['c1'],后台:[],暂停:[],已有缓存:['c21']};
    assert.deepEqual(calls,expected[mode] || ['c23'],mode);
    if (mode === '切页') assert.equal(w.readCache('category:c23:1'),null);
  }
}

const timer = setTimeout(() => assert.fail('回归超时，检查是否等候未完成的请求'),5000);
Promise.all([catalogs(),details(),warmup()]).then(() => {
  console.log('缓存首帧、静默刷新、分页竞争、续播缺集、换源隔离、46 分类相邻预热与中止检查通过');
}).catch(error => { console.error(error); process.exitCode = 1; }).finally(() => clearTimeout(timer));
