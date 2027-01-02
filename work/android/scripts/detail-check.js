'use strict';
// 使用真实导航、选集、原生播放入口和喜欢回调，只替换宿主、存储和网络。
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const tick = () => new Promise(resolve => setImmediate(resolve));
const id = '0007_番剧';
const detail = { id, title:'样片', episodes:[{number:'9'}, {episode:2}, {ep:40}, {number:2},
  {number:0}, {number:1.5}, {number:'7" onclick="x'}, null] };
const progress = (episode, updatedAt, completed = false, position = 15000) =>
  ({ id, episode, updatedAt, completed, position, duration:60000 });

function page(document) {
  const noop = () => {};
  const state = { route:'home', tab:'home', library:{progress:[], likes:[], bookmarks:[]}, feedContext:{items:[{id}]} };
  const content = document ? document.body : { firstElementChild:{}, querySelectorAll:() => [], querySelector:() => null };
  const calls = [], opened = [], notices = [];
  const w = vm.createContext({ state, content, scroll:{scrollTop:0}, console, URL,
    performance, setTimeout, clearTimeout,
    routeToken:0, detailCard:null, detailInflight:new Map(),
    listingObserver:null, categoryObserver:null, HG_SOURCE_KEY:'hgsrc:demo',
    HGCardTransition:{capture:() => null}, cover:{hydrate:noop}, document:document || {addEventListener:noop, querySelector:() => null},
    localStorage:{getItem:() => null, setItem:noop}, asArray:x => Array.isArray(x) ? x : [],
    esc:String, icon:() => '', rememberScreen:noop, subIndex:() => 0,
    setRoute:route => { state.route = route; }, sameSource:() => true, toast:text => notices.push(text),
    readCache:() => w.cache, writeCache:noop, rows:[], fresh:detail,
    HG_PLAYER:{ command:async cmd => opened.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1]))),
      last:async () => ({session:w.session}) },
    async api(action, args) {
      calls.push(action);
      if (action === 'detail') return w.fresh;
      if (action === 'episode-progress') { assert.equal(args.id, id); return w.rows; }
      if (action === 'episode') return {url:'https://example.org/media.mp4'};
      if (action === 'get-progress') return w.rows.find(row => row.episode === args.episode);
      if (action === 'progress') {
        w.saved = JSON.parse(decodeURIComponent(args.id.split('payload=')[1]));
        return new Promise(resolve => { w.finishWrite = resolve; });
      }
      if (action === 'like') return w.likeResult;
      if (action === 'like-state' || action === 'bookmark-state') return false;
      throw new Error(action);
    }
  });
  w.window = w;
  for (const file of ['feed-episodes.js','feed-session.js','feed-player.js','app-bookmarks.js','app-reconcile.js',
    'app-preload.js','app-banner.js','app-catalog.js','app-render.js','app-nav.js','app-detail.js']) {
    vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file});
  }
  w.updateCompact = noop;
  w.feedPlayer = w.HGFeedPlayer.create({...w, bridgeCall:w.api});
  return {w, state, content, calls, opened, notices};
}

async function incrementalProgress() {
  const {w, state, content} = page();
  Object.assign(state, { route:'detail', detail, detailProgress:new Map([[9, progress(9, 1)]]) });
  const node = () => ({ classList:{toggle(key, on) { this[key] = on; }, contains:name => name === 'detail-page'},
    getAttribute(key) { return this[key]; }, setAttribute(key, value) { this[key] = value; } });
  const buttons = [node(), node(), node()];
  const parts = {'.episode-grid':{children:buttons}, '.detail-play':node(), '[data-like]':node(),
    '[data-bookmark]':node(), '.detail-copy h1':node(), '.detail-copy p':node(), '.detail-description':node()};
  content.firstElementChild = {...node(), querySelector:key => parts[key]};
  w.renderDetail();
  Object.defineProperty(content, 'innerHTML', {set() { assert.fail('进度回包重建了整页'); }});
  w.cover.hydrate = () => assert.fail('进度回包重复加载封面');
  w.rows = [progress(2, 4, true)];
  await w.readDetailProgress(id);
  assert.equal(buttons[0].innerHTML, '9');
  assert.equal(buttons[0]['aria-current'], 'false');
  assert.match(buttons[1].innerHTML, /episode-done/);
  assert.equal(buttons[2].innerHTML, undefined);
  assert.equal(buttons[2]['aria-current'], 'true');
  assert.equal(parts['.detail-play'].textContent, '接着看第 40 集');
  state.liked = true;
  w.renderDetail();
  assert.equal(parts['[data-like]']['aria-pressed'], 'true');
}

// 可选 DOM 回归，日常检查仍只依赖 Node。安装 jsdom 后用 DETAIL_DOM=1 启用。
async function catalogDom() {
  const {JSDOM} = require('jsdom');
  const document = new JSDOM('').window.document;
  const {w, state, content} = page(document);
  const batches = [];
  let hydrated = 0;
  Object.assign(w, {categoryTabs:() => ['甲','乙','丙'], categoryTitle:() => '分类', categoryLead:() => '',
    siteUi:() => ({categoryIds:{demo:['a','b','c']}}), scheduleCategoryWarmup:() => {}, scheduleBannerAuto:() => {},
    IntersectionObserver:class {observe() {} disconnect() {}},
    cover:{hydrate:() => hydrated++, hydrateList:images => batches.push(Array.from(images, image => image.dataset.cover)),
      get:async () => '', loadInto:() => {}}});
  const item = n => ({id:String(n), title:`作品${n}`, cover:`图${n}`});
  state.home = {featured:[item(0)], homepageRecommend:[item(1), item(2)]};
  state.banner = 0;
  w.renderHome();
  const home = content.firstElementChild, row = home.querySelector('.film-row'), image = row.querySelector('img');
  row.scrollLeft = 25;
  state.home.homepageRecommend[0].title = '校正';
  state.home.homepageRecommend[1].cover = '新图';
  w.renderHome();
  assert.equal(row.querySelector('img'), image);
  assert.equal(row.querySelector('.film-title').textContent, '校正');
  assert.deepEqual(batches.pop(), ['新图']);
  assert.equal(hydrated, 1);
  home.remove(); w.routeToken++;
  Object.assign(state, {route:'category', tab:'demo', categoryBanner:0});
  w.renderCategory();
  const tabs = content.querySelector('.segmented');
  state.category = { items:Array.from({length:300}, (_, i) => item(i)), nextPage:2 };
  w.renderCategory();
  assert.equal(content.querySelector('.segmented'), tabs);
  const grid = content.querySelector('.category-grid'), first = grid.firstElementChild;
  grid.querySelectorAll = () => assert.fail('翻页扫描了旧卡片');
  const api = w.api;
  w.api = async () => ({items:[item(0), item(300), item(300)], nextPage:3});
  await w.loadMoreCategory();
  assert.equal(grid.children.length, 301);
  assert.deepEqual(batches.pop(), ['图300']);
  w.api = async () => ({items:[item(300), item(301)], nextPage:null});
  await w.loadMoreCategory();
  assert.equal(grid.children.length, 302);
  assert.deepEqual(batches.pop(), ['图301']);
  assert.equal(grid.firstElementChild, first);
  assert.match(content.querySelector('.category-footer').textContent, /到底/);
  w.routeToken++; state.route = 'home'; content.innerHTML = ''; content.appendChild(home);
  w.renderHome();
  assert.equal(content.querySelector('.film-row img'), image);
  assert.equal(row.scrollLeft, 25);
  assert.equal(hydrated, 3);
  w.api = api;
  w.rows = [progress(2, 2)];
  await w.goDetail(id); await tick();
  const button = content.querySelector('[data-episode="2"]');
  assert.match(button.getAttribute('aria-label'), /25%/);
  w.rows = [progress(2, 3, true)];
  await w.readDetailProgress(id);
  assert.equal(content.querySelector('[data-episode="2"]'), button);
  assert.match(button.getAttribute('aria-label'), /已看完/);

  w.routeToken++; state.route = 'home';
  w.renderSkeleton();
  const waiting = content.querySelector('.source-loading');
  assert.equal(waiting.textContent, '正在加载片库');
  assert.equal(content.querySelector('.skeleton-home'), null);
  w.renderSkeleton();
  assert.equal(content.firstElementChild, waiting);
  w.routeToken++; state.route = 'listing';
  state.listing = {kind:'newest', items:[], refreshing:true};
  w.renderListing();
  assert(content.querySelector('.skeleton-home'));
  state.listing = {kind:'recommend', items:[item(1)], nextPage:2};
  w.renderListing();
  const listing = content.firstElementChild, card = listing.querySelector('.film-card');
  assert.equal(listing.querySelector('h1').textContent, '精选推荐');
  const sentinel = listing.querySelector('.listing-sentinel');
  assert(sentinel);
  state.listing.items[0].title = '修订列表';
  w.renderListing();
  assert.equal(listing.querySelector('.listing-sentinel'), sentinel);
  assert.equal(listing.querySelector('.film-card'), card);
  assert.equal(card.querySelector('.film-title').textContent, '修订列表');
  w.api = async () => { throw new Error('离线'); };
  await w.loadMoreListing();
  assert(listing.querySelector('[data-retry-listing]'));
  state.listing.error = false;
  w.reconcileCards = (added, done) => { added[0].title = '追加校正'; done(); };
  w.api = async () => ({items:[item(1), item(2)], nextPage:null});
  await w.loadMoreListing();
  assert.equal(listing.querySelector('.film-card'), card);
  assert.equal(listing.querySelector('.listing-grid').lastElementChild.querySelector('.film-title').textContent, '追加校正');
  assert.equal(listing.querySelector('p').textContent, '已显示 2 部作品');
  assert.match(listing.querySelector('.listing-footer').textContent, /到底/);
  state.listingReturn = {route:'tags'};
  state.listing = {kind:'tag-list', label:'##<标签>', items:[], nextPage:2};
  w.renderListing();
  assert.equal(listing.querySelector('h1').textContent, '#<标签>');
  assert.match(listing.querySelector('.listing-back').textContent, /返回全部类型/);
  assert(!listing.querySelector('.empty-state').hidden);
  assert(listing.querySelector('.listing-grid').hidden);
  await w.loadMoreListing();
  assert(listing.querySelector('.empty-state').hidden);
  assert(!listing.querySelector('.listing-grid').hidden);
  assert.equal(listing.querySelector('.listing-grid').children.length, 2);
  console.log('首页重挂、分类长列表、详情复用、列表校正、空态和分页重试检查通过');
}

async function previewProgress() {
  const {w, state, content, opened, calls} = page();
  w.FEED_RETURN_TTL = 30 * 60 * 1000;
  w.fresh = {...detail, episodes:[{number:1},{number:2}]};
  w.rows = [progress(2, 5)];
  const saved = state.feedReturnContext = {id, source:w.HG_SOURCE_KEY, episode:1, position:12345, at:Date.now()};
  await w.goDetail(id); await tick();
  assert.match(content.innerHTML, /续播第 2 集/);
  assert.match(content.innerHTML, /从预览处继续第 1 集 · 0:12/);
  saved.source = 'other';
  assert.equal(w.detailPreviewPoint([1,2]), 0);
  saved.source = w.HG_SOURCE_KEY;
  saved.at -= w.FEED_RETURN_TTL + 1;
  w.playDetailPreview(); await tick();
  assert.equal(opened.length, 0);
  saved.at = Date.now();
  w.playDetailPreview(); await tick();
  assert.equal(opened[0].episode, 1);
  assert.equal(opened[0].start, 12345);
  assert(!calls.includes('progress'));
}

async function run() {
  await previewProgress();
  await incrementalProgress();
  if (process.env.DETAIL_DOM === '1') await catalogDom();
  const {w, state, content, calls, opened} = page();
  w.rows = [progress(9, 1, true), progress(2, 5), progress(40, 6, false, 1000)];
  await w.goDetail(id); await tick();
  assert.match(content.innerHTML, /续播第 2 集/);
  assert.match(content.innerHTML, /data-episode="2" class="active"[^>]*已看 25%/);
  assert.match(content.innerHTML, /episode-done/);
  assert.equal(content.innerHTML.match(/data-episode=/g).length, 3);
  w.scroll.scrollTop = 357;
  w.playDetailDefault(); await tick();
  assert.deepEqual(opened[0].eps, [9,2,40]);
  assert.equal(opened[0].index, 1);
  assert.equal(opened[0].start, 15000);
  w.session = {...progress(2, 7), finished:true};
  const pending = w.feedPlayer.resume();
  w.feedPlayer.cleanup(); w.scroll.scrollTop = 0;
  assert(w.restorePlayerDetail(id, pending)); await tick();
  assert.equal(w.scroll.scrollTop, 357);
  assert.equal(w.saved.completed, true);
  assert.equal(calls.filter(action => action === 'episode-progress').length, 1);
  w.rows = [w.saved]; w.finishWrite(); await tick();
  assert.equal(calls.filter(action => action === 'detail').length, 1);
  assert.match(content.innerHTML, /接着看第 40 集/);
  assert.equal(w.scroll.scrollTop, 357);
  w.fresh = Promise.reject(new Error('离线'));
  await w.goDetail(id);
  assert.match(content.innerHTML, /接着看第 40 集/);
  assert.equal(state.detail, detail);

  const featured = page();
  featured.w.rows = [];
  await featured.w.playFeatured(id); await tick();
  assert.equal(featured.opened[0].episode, 9);
  assert.equal(featured.w.friendlyError(new Error('找不到 spider：sample')).source, true);
  for (const [episode, completed, expected] of [[9,true,2], [40,true,40], [2,false,2], [3,false,null]]) {
    const p = page();
    p.w.rows = [progress(episode, 1, completed, 57000)];
    p.state.library.progress = [{...progress(9, 3), id:'another'}, ...p.w.rows];
    assert.match(p.w.continueWatchingMarkup(), /data-continue-id="0007_番剧"/);
    await p.w.resumeFromHome(id); await tick();
    assert.equal(p.opened[0]?.episode ?? null, expected);
    if (expected === 40) assert.equal(p.opened[0].start, 0);
    if (!completed && expected) assert.equal(p.opened[0].start, 57000);
    if (!expected) assert.equal(p.state.route, 'detail');
  }
  const p = page();
  p.w.cache = {data:detail};
  p.w.fresh = {...detail, episodes:[{number:2},{number:7},{number:8}]};
  let resolveRows;
  p.w.rows = new Promise(resolve => { resolveRows = resolve; });
  await p.w.goDetail(id);
  assert.match(p.content.innerHTML, /data-episode="7"/);
  p.w.routeToken++; p.state.route = 'library'; p.content.innerHTML = '片单';
  resolveRows([progress(2, 1)]); await tick();
  assert.equal(p.content.innerHTML, '片单');

  p.state.route = 'feed';
  p.w.__hgFeedWarmLikes([{id}], 0);
  p.w.__hgFeedWarmBookmarks([{id}], 0); await tick();
  assert(p.w.__hgFeedLikeReady(id));
  assert(p.w.__hgFeedBookmarkReady(id));
  p.w.likeResult = Promise.reject(new Error('写入失败'));
  assert(p.w.__hgFeedToggleLike(id));
  assert(!p.w.__hgFeedLikeReady(id));
  assert(p.w.__hgFeedLikeState(id));
  assert(!p.w.__hgFeedBookmarkState(id)); await tick();
  assert(p.w.__hgFeedLikeReady(id));
  assert(!p.w.__hgFeedLikeState(id));
  console.log('详情选集、首页续播、完播重播、返回写回、异步刷新及原生喜欢检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
