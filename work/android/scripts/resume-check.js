'use strict';
// 用真实播放器入口检查读进度、异步返回和写进度的桥契约。
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const path = require('node:path');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
function loadPlayer(globals, extra = []) {
  const context = vm.isContext(globals) ? globals : vm.createContext(globals);
  for (const name of ['feed-episodes.js', 'feed-session.js', 'feed-player.js', ...extra]) {
    vm.runInContext(fs.readFileSync(path.join(root, name), 'utf8'), context, {filename:name});
  }
}
const tick = () => new Promise(resolve => setImmediate(resolve));

// 原生切集后，返回记录的集号可能与首播不同。用同一份假片单贯穿写回和再次起播。
async function checkNativeRoundTrip() {
  const id = '001_样片', source = 'hgsrc:roundtrip', title = '样片', cover = '图';
  const detail = {id, title, cover, episodes:[{number:9}, {ep:2}, {episode:40}, {number:2}]};
  const state = {detail}, opened = [], reads = [], writes = [], warm = [], commands = [];
  const rows = new Map(), back = {}, content = {querySelector:s => s === '[data-play-back]' ? back : null};
  let session, latest, delay;
  const window = {HG_SOURCE_KEY:source, HG_PLAYER:{
    prefs:() => ({decode:'sw', cache:3000}),
    command:async cmd => opened.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1]))),
    last:async () => { const result = {session}; session = null; return result; }
  }};
  loadPlayer({window, console, URL, performance, setTimeout, clearTimeout,
    document:{querySelector:() => null}, localStorage:{getItem:key => key === 'hgpref:feedrate' ? '1.5' : null, setItem() {}}});
  const player = window.HGFeedPlayer.create({state, content, asArray:x => x, esc:String,
    playerCommand:async cmd => { commands.push(cmd); return {value:0.6}; },
    renderDetail() { content.innerHTML = '选集'; }, updateBackEnabled() {},
    api:async (action, args) => ({url:`https://media.invalid/${args.episode}`}),
    async bridgeCall(action, args) {
      if (action === 'progress') {
        latest = JSON.parse(decodeURIComponent(args.id.split('payload=')[1]));
        writes.push(latest);
        rows.set(latest.episode, latest);
        return;
      }
      reads.push([action, args.id, args.episode]);
      if (delay) return delay;
      return action === 'get-latest-progress' ? latest : rows.get(args.episode);
    }
  });
  const record = {id, source, title, cover, duration:60001};
  const options = {decode:'sw', cache:3000, rate:1.5};
  async function returnFrom(mode, episode, position, finished) {
    session = {...record, mode, episode, position, finished};
    const pending = player.resume();
    player.cleanup();
    await pending;
    await player.resume();
  }
  await returnFrom('single', 2, 30007, false);
  await returnFrom('feed', 9, 60001, true);
  assert.deepEqual(writes, [{...record, episode:2, position:30007, completed:false},
    {...record, episode:9, position:60001, completed:true}]);
  player.open(id); player.open(id); await tick();
  assert.deepEqual(reads, [['get-latest-progress',id,undefined], ['get-progress',id,2]]);
  assert.equal(opened.length, 1);
  assert.deepEqual(opened[0], {...options, id, source, title, cover, eps:[9,2,40], index:1, episode:2,
    start:30007, url:'https://media.invalid/2', alts:[], at:opened[0].at});
  await returnFrom('feed', 40, 30123, false);
  player.open(id); await tick();
  assert.equal(opened[1].index, 2);
  assert.equal(opened[1].start, 30123);
  await returnFrom('feed', 40, 60001, true);
  player.open(id); await tick();
  assert.equal(opened[2].episode, 40);
  assert.equal(opened[2].start, 0);

  let finish;
  delay = new Promise(resolve => { finish = resolve; });
  player.open(id, 9); await tick();
  back.onclick();
  assert.equal(content.innerHTML, '选集');
  assert.deepEqual(commands, ['brightness', 'brightness?value=-1']);
  const items = [id,'002'].map(id => ({id, source, title, cover}));
  for (const key of ['Likes','Bookmarks','Covers']) window['__hgFeedWarm' + key] = (list, index) => warm.push([key,list,index]);
  const context = {items, listToken:'列表', hasMore:true};
  await player.openFeedList(context, 1);
  finish(rows.get(9)); await tick();
  assert.deepEqual(warm, ['Likes','Bookmarks','Covers'].map(key => [key,items,1]));
  assert.equal(state.feedContext, context);
  assert.equal(state.feedListMode, true);
  assert.equal(opened.length, 4);
  assert.deepEqual(opened[3], {...options, ...items[1], feedList:items.map(item => ({...item,episodeCount:0})),
    episode:1, index:1, listToken:'列表', hasMore:true, feedGeneration:state.feedResources.generation,
    nextPage:null, start:0, previewPaused:false, hidden:[], dataSaver:false});
  await returnFrom('feedList', 1, 24000, false);
  assert.equal(state.feedListMode, false);
  assert.equal(writes.length, 4);
}

// 真实页面入口、假源和假时钟。只模拟桥回包，所有网络调用都留在进程内。
async function checkPlaybackDeadline() {
  const id = 'fake', ep = 1, calls = [], timers = new Map(), opened = [];
  let now = 50000, next = 0, reply, finishLate;
  const window = { HG_SOURCE_KEY:'fake', HG_SITE:{spider:'fake'}, HGModel:{fromBridge:x => x} };
  const bridgeCall = window.HG_BRIDGE = async (action, args, ms) => {
    calls.push([args.cap || action, args.priority, ms]);
    assert.equal(args.timeoutMs, ms);
    return reply(action, args);
  };
  const state = {detail:{id, episodes:[{number:ep}]}};
  const context = vm.createContext({
    window, state, URL, asArray:x => Array.isArray(x) ? x : [], bridgeCall, contentReady:null,
    shape:{apiPathFor:() => '/api/fake', envelopeKey:() => '', adaptEpisode:x => x},
    performance:{now:() => now}, Date:{now:() => now}, console:{log(){}},
    setTimeout(fn, ms) { timers.set(++next, {fn, at:now+ms}); return next; },
    clearTimeout(key) { timers.delete(key); },
    localStorage:{getItem:() => null, setItem() {}}, document:{querySelector:() => null}
  });
  loadPlayer(context, ['app-data.js','app-api.js','app-playback.js','hxm/http.js','hxm/agedm-play.js']);
  async function advance(ms) {
    now += ms;
    for (const [key, {fn, at}] of timers) if (at <= now) { timers.delete(key); fn(); }
    await tick();
  }
  const retry = {}, content = {querySelector:s => s === '[data-play-retry]' ? retry : null};
  window.HG_PLAYER.command = async cmd => opened.push(cmd);
  const player = window.HGFeedPlayer.create({state, content, api:context.api, asArray:x => x, bridgeCall:async () => null});
  const poll = () => window.__hgNativeEpisode(id, ep);
  const key = window.HGFeedPlayer.episodeKey(id, ep);
  const marker = 'agedm-wasm:age_fake';
  reply = (action, args) => {
    if (args.cap === '__meta') { now += 2300; return {caps:['play','detail']}; }
    if (args.cap === 'play') { now += 9100; return {lines:[{url:marker},{url:marker}]}; }
    if (action === 'http' && calls.length === 3) return {ok:true, body:''};
    return new Promise(resolve => { finishLate = resolve; });
  };
  player.open(id, ep); await tick();
  assert.equal(poll(), '');
  await advance(700);
  assert.deepEqual(calls, [['__meta','playback',8000],['play','playback',12700],
    ['http','playback',3600],['http','playback',2900]]);
  await advance(2899);
  assert.equal(poll(), '');
  await advance(1);
  assert.match(content.innerHTML, /播放地址解析超时/);
  assert.equal(JSON.stringify(poll()), '{"error":"timeout"}');
  assert.equal(window.__hgNativeEpsBusy[key], undefined);
  assert.equal(context.catalogState().failures, 0);
  assert.equal(timers.size, 0);
  finishLate({ok:false, error:'假源迟到'}); await tick();
  assert.equal(calls.length, 4);
  assert.equal(opened.length, 0);
  assert.equal(window.HGFeedPlayer.recallEpisode(key), null);

  reply = () => { throw Error('Unexpected response code for CONNECT: 501'); };
  retry.onclick(); await tick();
  assert.match(content.innerHTML, /代理不支持 HTTPS/);
  assert.equal(poll().error, 'proxy');
  assert.equal(timers.size, 0);

  reply = () => ({__proxyStatus:501, state:'declined', lines:[{url:marker}]});
  const oldResolver = window.HG_AGEDM_PLAY;
  window.HG_AGEDM_PLAY = {resolveAny:async () => { throw Error('备用线路也失败'); }};
  retry.onclick(); await tick();
  assert.match(content.innerHTML, /代理不支持 HTTPS/);
  assert.equal(poll().error, 'proxy');
  window.HG_AGEDM_PLAY = oldResolver;
  reply = () => ({__proxyStatus:501, url:'https://fake.invalid/1.mp4'});
  retry.onclick(); await tick();
  assert.equal(opened.length, 1);
  assert.equal(poll().url, 'https://fake.invalid/1.mp4');
  assert.equal(window.__hgNativeEpsFailed[key], undefined);
  assert.deepEqual(calls.at(-1), ['play','playback',15000]);
  assert.equal(timers.size, 0);

  reply = () => { throw Error('请求超时'); };
  for (let i=0; i<2; i++) await assert.rejects(context.api('episode', {id, episode:ep}), /播放地址解析超时/);
  assert.equal(context.netCoolingDown(), false);
  for (let i=0; i<2; i++) await assert.rejects(context.api('detail', {id}), /超时/);
  assert.equal(context.netCoolingDown(), true);
  window.HG_SITE = {};
  reply = () => ({url:'https://fake.invalid/rest.mp4'});
  assert.equal((await context.api('episode', {id, episode:2})).url, 'https://fake.invalid/rest.mp4');
  assert.deepEqual(calls.at(-1), ['detail','playback',15000]);
  assert.equal(context.netCoolingDown(), true);

  // 桥返回成功也可能已过期，例如页面线程繁忙导致超时回调晚于桥回包。
  window.__hgForgetEpisode(id, ep);
  reply = () => { now += 15001; return {url:'https://fake.invalid/late.mp4'}; };
  assert.equal(poll(), ''); await tick();
  assert.equal(poll().error, 'timeout');
  assert.equal(window.HGFeedPlayer.recallEpisode(key), null);
  assert.equal(timers.size, 0);

  // 启动尚未就绪就排队的请求，到期之后不得补发。
  let ready;
  context.contentReady = new Promise(resolve => { ready = resolve; });
  const before = calls.length;
  window.__hgForgetEpisode(id, ep);
  assert.equal(poll(), '');
  await advance(15000);
  assert.equal(poll().error, 'timeout');
  ready(); await tick();
  assert.equal(calls.length, before);
  assert.equal(timers.size, 0);
}

async function checkNativeEpisodeLines() {
  const id = '示例_A-1';
  const main = ep => `https://media.invalid/${ep}.mp4`;
  const backup = ep => `https://backup.invalid/${ep}.mp4`;
  const calls = [];
  const storage = new Map();
  const start = 1700000000000;
  let now = start;
  const invalid = ['https://', 'http:///path', 'https://?query', 'http://:80/path', 'http://#fragment', 'https://bad host/x'];
  const extras = Array.from({length:7}, (_, i) => backup(10 + i));
  let respond = episode => ({ url: main(episode), lines: [null, { url: main(episode) }, { source: backup(episode) },
    { url: backup(episode) }, { url: 'unsupported:example' }, ...invalid.concat(extras).map(url => ({url}))] });
  const api = async (action, {id, episode}) => {
    calls.push([action, id, episode]);
    return respond(episode);
  };
  function load() {
    const window = { HG_SOURCE_KEY: 'test-source' };
    const context = vm.createContext({ window, api, URL, performance, setTimeout, clearTimeout,
      document:{querySelector:() => null}, Date:{now:() => now}, localStorage: {
      getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value),
      removeItem: key => storage.delete(key)
    }});
    loadPlayer(context, ['app-playback.js']);
    return window;
  }
  const expected = (ep, at = start) => JSON.stringify({ url: main(ep), alts: [backup(ep), ...extras], at });
  const window = load();
  storage.set('hgpref:epurl', JSON.stringify({
    [window.HGFeedPlayer.episodeKey(id, 2)]: { url: main(2), at: now },
    [window.HGFeedPlayer.episodeKey(id, 3)]: { url: 'https:///bad', alts: [], at: now }
  }));
  assert.equal(window.__hgNativeEpisode(id, 2), '');
  assert.equal(window.__hgNativeEpisode(id, 2), '');
  assert.equal(window.__hgNativeEpisode(id, 3), '');
  await tick();
  assert.deepEqual(calls, [['episode', id, 2], ['episode', id, 3]]);
  assert.equal(JSON.stringify(window.__hgNativeEpisode(id, 2)), expected(2));
  assert.equal(JSON.stringify(window.__hgNativeEpisode(id, 3)), expected(3));
  now += 119999;
  const reloaded = load();
  assert.equal(JSON.stringify(reloaded.__hgNativeEpisode(id, 2)), expected(2));
  assert.equal(calls.length, 2);
  reloaded.HG_SOURCE_KEY = 'other-source';
  assert.equal(reloaded.__hgNativeEpisode(id, 2), '');
  await tick();
  assert.equal(calls.length, 3);
  const opened = [];
  window.HG_PLAYER.command = async cmd => opened.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1])));
  const player = window.HGFeedPlayer.create({state:{detail:{id, episodes:[{number:2},{number:3}]}},
    content:{}, asArray:x => x, api, bridgeCall:async () => null});
  player.open(id, 2); await tick();
  assert.equal(opened[0].at, start);
  assert.deepEqual(opened[0].alts, [backup(2), ...extras]);
  assert.equal(calls.length, 3);
  now++;
  player.open(id, 2); await tick();
  assert.equal(opened[1].at, now);
  assert.equal(JSON.stringify(load().__hgNativeEpisode(id, 2)), expected(2, now));
  assert.equal(window.__hgNativeEpisode(id, 3), '');
  await tick();
  assert.equal(calls.length, 5);
  const key = window.HGFeedPlayer.episodeKey(id, 2);
  const forget = () => window.__hgForgetEpisode(id, 2);
  storage.set('hgpref:nativefail', JSON.stringify({[id + ':2']:now, [id + ':3']:now}));
  forget();
  assert.equal(window.__hgNativeEps[key], undefined);
  assert.equal(JSON.parse(storage.get('hgpref:epurl'))[key], undefined);
  assert.deepEqual(JSON.parse(storage.get('hgpref:nativefail')), {[id + ':3']:now});
  assert.equal(window.__hgNativeEpisode(id, 3).at, now);
  respond = () => ({url:invalid[0], lines:invalid.map(url => ({url}))});
  assert.equal(window.__hgNativeEpisode(id, 2), '');
  await tick();
  assert.equal(window.__hgNativeEpsFailed[key].at, now);
  assert.equal(window.__hgNativeEpsFailed[key].timeout, false);
  assert.equal(window.__hgNativeEpisode(id, 2).error, 'failed');
  assert.equal(calls.length, 6);
  respond = () => ({lines:[]});
  assert.equal(window.__hgNativeEpisode(id, 4), '');
  await tick();
  assert.equal(window.__hgNativeEpisode(id, 4).error, 'failed');
  forget();
  assert.equal(window.__hgNativeEpsFailed[key], undefined);
  assert.equal(window.__hgNativeEpisode(id, 4).error, 'failed', '重试第 2 集不清除第 4 集的失败');
  assert.equal(calls.length, 7);

  const pending = [];
  respond = () => new Promise((resolve, reject) => pending.push({resolve, reject}));
  player.open(id, 2); await tick();
  assert.equal(window.__hgNativeEpisode(id, 2), '');
  assert.equal(pending.length, 1);
  forget();
  window.__hgNativeEpisode(id, 2);
  forget();
  window.__hgNativeEpisode(id, 2);
  pending[1].reject(new Error('旧请求失败')); await tick();
  assert.equal(window.__hgNativeEpsFailed[key], undefined);
  window.__hgNativeEpisode(id, 2);
  assert.equal(pending.length, 3);
  pending[2].resolve({url:invalid[1], lines:[{url:main(2)}, {source:backup(2)}]}); await tick();
  pending[0].resolve({url:main('old')}); await tick();
  assert.equal(opened.length, 2);
  for (const page of [window, load()]) {
    assert.equal(JSON.stringify(page.__hgNativeEpisode(id, 2)), JSON.stringify({url:main(2), alts:[backup(2)], at:now}));
  }
  forget();
  respond = () => ({source:'agedm-wasm:test', lines:[{url:main(2)}, {source:backup(2)}]});
  window.HG_AGEDM_PLAY = {resolveAny:async () => { throw new Error('解析失败'); }};
  player.open(id, 2); await tick();
  assert.equal(opened[2].url, main(2));
  assert.deepEqual(opened[2].alts, [backup(2)]);
  forget();
  window.HG_AGEDM_PLAY.resolveAny = async () => { now += 5000; return main('resolved'); };
  window.__hgNativeEpisode(id, 2); await tick();
  assert.equal(JSON.stringify(window.__hgNativeEpisode(id, 2)),
    JSON.stringify({url:main('resolved'), alts:[main(2), backup(2)], at:now}));
  assert.ok(storage.has('hgpref:epurl'));
  window.HGFeedPlayer.resetEpisodeUrls();
  assert.equal(storage.has('hgpref:epurl'), false);
  assert.equal(load().HGFeedPlayer.recallEpisode(key), null);
}

async function checkPlaybackFailure(window, opened) {
  const id = '失败重试_A-2';
  const state = {detail:{id, episodes:[{number:1},{number:2}]}};
  const retry = {}, back = {}, requests = [], messages = [];
  const buttons = {'[data-play-retry]':retry, '[data-play-back]':back};
  const content = {querySelector:selector => buttons[selector] || null};
  const error = new Error('java.io.IOException: HTTP 404 https://private.invalid/play?token=secret-marker');
  const fail = async () => { throw error; };
  let respond = fail;
  const player = window.HGFeedPlayer.create({
    state, content, esc:String, asArray:x => x, bridgeCall:async () => null,
    toast:msg => messages.push(msg), updateBackEnabled:() => {},
    renderDetail:() => { content.innerHTML = '选集页'; },
    api:(action, args) => {
      requests.push([action, args.id, args.episode]);
      return respond();
    }
  });
  const before = opened.length;
  const request = ['episode', id, 2];
  player.open(id, 2); await tick();
  assert.deepEqual(requests, [request]);
  assert.equal(opened.length, before);
  for (const text of ['暂时无法播放', '重新尝试', '返回选集', 'data-play-retry', 'data-play-back']) {
    assert.ok(content.innerHTML.includes(text), `失败页缺少${text}`);
  }
  assert.doesNotMatch([content.innerHTML, ...messages].join('\n'), /https?|404|private\.invalid|token=|secret-marker|java\.io|IOException/i);
  assert.equal(typeof retry.onclick, 'function');
  assert.equal(typeof back.onclick, 'function');
  respond = async () => ({url:'https://media.invalid/episode-2.mp4'});
  retry.onclick(); retry.onclick?.(); await tick();
  assert.deepEqual(requests, [request, request]);
  assert.equal(opened.length, before + 1);
  assert.equal(opened[before].id, id);
  assert.equal(opened[before].episode, 2);

  respond = fail;
  player.open(id, 1); await tick();
  back.onclick(); await tick();
  assert.equal(state.route, 'detail');
  assert.equal(content.innerHTML, '选集页');

  // 等请求真正发出再返回，分别验证迟到的成功和失败都不会打断选集。
  for (const success of [true, false]) {
    window.__hgForgetEpisode(id, 1);
    let finish;
    respond = () => new Promise((resolve, reject) => {
      finish = () => success ? resolve({url:'https://media.invalid/late.mp4'}) : reject(error);
    });
    player.open(id, 1); await tick();
    assert.equal(typeof finish, 'function');
    player.close();
    finish(); await tick();
    assert.equal(state.route, 'detail');
    assert.equal(content.innerHTML, '选集页');
    assert.equal(opened.length, before + 1);
  }
}

async function run() {
  const calls = [], opened = [];
  let session, progress, failure;
  const id = '番剧_A-1';
  const window = { HG_SOURCE_KEY:'hgsrc:test', HG_PLAYER:{
    last:async () => ({session}),
    command:async cmd => opened.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1])))
  }};
  loadPlayer({window, console, URL, performance, setTimeout, clearTimeout,
    document:{querySelector:() => null}, localStorage:{getItem:key => {
      assert.notEqual(key, 'hgpref:progress'); return null;
    }, setItem:() => {}}
  });
  const key = window.HGFeedPlayer.episodeKey(id, 1);
  window.HG_SOURCE_KEY = 'hgsrc:other';
  assert.notEqual(key, window.HGFeedPlayer.episodeKey(id, 1));
  const player = window.HGFeedPlayer.create({
    state:{detail:{id, episodes:[{number:1},{number:2}]}}, content:{}, esc:String, asArray:x => x,
    toast:msg => { failure = msg; }, api:async () => ({url:'https://example.org/test.mp4'}),
    bridgeCall:async (action,args) => { calls.push([action,args]); return progress; }
  });
  progress = {episode:2,position:17000,duration:60000};
  player.open(id); await tick();
  assert.equal(failure, undefined);
  assert.equal(calls[0][0], 'get-latest-progress');
  assert.equal(opened[0].episode, 2);
  assert.equal(opened[0].start, 17000);
  progress = null;
  player.open(id, 1); await tick();
  assert.equal(calls[1][0], 'get-progress');
  assert.equal(calls[1][1].episode, 1);
  assert.equal(opened[1].start, 0);
  player.open(id); player.cleanup(); await tick();
  assert.equal(opened.length, 2);
  session = {id, episode:2, position:8300, duration:60000, mode:'feedList'};
  await player.resume();
  assert.equal(calls.length, 3);
  session.mode = 'feed';
  await player.resume();
  assert.equal(calls[3][0], 'progress');
  const saved = JSON.parse(decodeURIComponent(calls[3][1].id.split('payload=')[1]));
  assert.equal(saved.id, id);
  assert.equal(saved.position, 8300);
  const epKey = window.HGFeedPlayer.episodeKey(id, 2);
  session = {id, episode:2, mode:'single', error:'已断流', source:'hgsrc:elsewhere'};
  await player.resume();
  assert.ok(window.HGFeedPlayer.recallEpisode(epKey));
  session.source = window.HG_SOURCE_KEY;
  await player.resume();
  assert.equal(window.HGFeedPlayer.recallEpisode(epKey), null);
  const otherKey = window.HGFeedPlayer.episodeKey(id, 1);
  assert.ok(window.HGFeedPlayer.recallEpisode(otherKey));
  window.HGFeedPlayer.resetEpisodeUrls();
  assert.equal(window.HGFeedPlayer.recallEpisode(otherKey), null);
  await checkPlaybackFailure(window, opened);
  await checkNativeRoundTrip();
  await checkNativeEpisodeLines();
  await checkPlaybackDeadline();
  await require('./age-playback-check.js')(root);
  console.log('本地续播、播放失败重试、返回取消、刷视频、逐集缓存、播放总时限、AGE 二阶段及目录隔离检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
