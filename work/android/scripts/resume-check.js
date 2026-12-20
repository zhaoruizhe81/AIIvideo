'use strict';
// 用真实播放器入口检查读进度、异步返回和写进度的桥契约。
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const path = require('node:path');
const file = path.join(process.argv[2] || path.join(__dirname, '../app/src/main/assets'), 'feed-player.js');
const tick = () => new Promise(resolve => setImmediate(resolve));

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
    const context = vm.createContext({ window, api, URL, document:{querySelector:() => null}, Date:{now:() => now}, localStorage: {
      getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value),
      removeItem: key => storage.delete(key)
    }});
    for (const name of [file, path.join(path.dirname(file), 'app-playback.js')]) {
      vm.runInContext(fs.readFileSync(name, 'utf8'), context, { filename: name });
    }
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
  assert.equal(window.__hgNativeEpsFailed[key], now);
  assert.equal(window.__hgNativeEpisode(id, 2), '');
  assert.equal(calls.length, 6);
  forget();
  assert.equal(window.__hgNativeEpsFailed[key], undefined);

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
  vm.runInNewContext(fs.readFileSync(file, 'utf8'), {window, console, URL,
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
  await checkNativeEpisodeLines();
  console.log('本地续播、播放失败重试、返回取消、刷视频、字符串 ID、逐集备用线路、缓存过期和异步失效检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
