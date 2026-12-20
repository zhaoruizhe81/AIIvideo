'use strict';
// 用真实播放器入口检查读进度、异步返回和写进度的桥契约。
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const path = require('node:path');
const file = path.join(process.argv[2] || path.join(__dirname, '../app/src/main/assets'), 'feed-player.js');
const tick = () => new Promise(resolve => setImmediate(resolve));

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
  vm.runInNewContext(fs.readFileSync(file, 'utf8'), {window, console,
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
  await checkPlaybackFailure(window, opened);
  console.log('本地续播、清空后重播、播放失败提示、同集重试、返回取消、刷视频和字符串 ID 检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
