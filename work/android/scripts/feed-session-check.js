#!/usr/bin/env node
'use strict';

// 按页面顺序装入实际模块，仅拦截出站调用，控制原生响应和分页的先后次序。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = process.argv[2] || path.resolve(__dirname, '../app/src/main/assets');
const read = file => fs.readFileSync(path.join(dir, file), 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));
const item = id => ({ id, cover: `https://example.org/${id}.jpg`, episodeCount: 1 });

async function check() {
  const state = { route: 'category', tab: 'cat', category: { items: [item('001')], nextPage: 2 } };
  const calls = { category: [], cover: [], detail: [], native: [] };
  const api = (type, args) => new Promise((resolve, reject) => calls[type].push({ args, resolve, reject }));
  const content = {};
  const warm = [];
  const w = vm.createContext({ console, state, api, asArray: value => Array.isArray(value) ? value : [],
    __hgFeedWarmLikes: (_, i) => warm.push('like' + i),
    __hgFeedWarmBookmarks: (_, i) => warm.push('bookmark' + i) });
  w.window = w;
  for (const [, file] of read('app.html').matchAll(/<script src="(feed-[\w-]+|app-feed|app-playback)\.js"/g)) {
    vm.runInContext(read(file + '.js'), w, { filename: file + '.js' });
  }
  w.HG_PLAYER.command = command => api('native', JSON.parse(decodeURIComponent(command.split('payload=')[1])));
  const player = w.HGFeedPlayer.create({ state, api, content, asArray: w.asArray });
  const context = w.HGFeed.buildFeedContext('category', state);
  const token = context.listToken;
  const single = player.open('009');
  await player.openFeedList(context, 0);
  assert.equal(calls.native.length, 0);
  assert.equal(state.feedReturnId, '009');
  player.cleanup();
  const first = player.openFeedList(context, 0);
  assert.equal(calls.native[0].args.id, '001');
  assert.deepEqual(warm, ['like0', 'bookmark0']);
  calls.detail[0].reject(new Error('旧详情失败'));
  await single;
  await player.open('010');
  assert.equal(calls.detail.length, 1, '旧请求结束不得解除当前打开锁');
  assert.match(content.innerHTML, /正在打开播放器/);
  w.__hgNativeFeedMore('other', 0);
  assert.equal(calls.category.length, 0);
  w.__hgNativeFeedMore(token, 0);
  w.__hgNativeFeedMore(token, 0);
  assert.equal(calls.category.length, 1);
  assert.equal(w.__hgFeedCoverData('001'), '');
  assert.equal(calls.cover.length, 1, '封面预热和原生轮询共用请求');

  // 从详情续刷时甚至可以重用同一个上下文对象，旧回包仍须失效。
  player.cleanup();
  const second = player.openFeedList(context, 0);
  w.__hgNativeFeedMore(token, 0);
  assert.equal(calls.category.length, 2);
  calls.native[0].resolve({ fallback: true });
  calls.category[0].resolve({ items: [item('002')], nextPage: 3 });
  calls.cover[0].resolve('data:image/png;base64,AAAA');
  await first;
  await flush();
  assert.match(content.innerHTML, /正在打开播放器/);
  assert.equal(context.items.length, 1);
  assert.equal(context.nextPage, 2);
  assert.equal(w.__hgNativeFeedQueue?.[token], undefined);
  assert.equal(w.__hgFeedCoverReady('001'), false);
  w.__hgNativeFeedMore(token, 0);
  assert.equal(calls.category.length, 2, '旧分页完成不得解除当前分页锁');
  calls.native[1].resolve({});
  calls.category[1].resolve({ items: [item('001'), item('003')], nextPage: null });
  calls.cover[1].resolve('data:image/png;base64,BBBB');
  await second;
  await flush();
  const page = w.__hgNativeFeedQueue[token];
  assert.deepEqual(Array.from(page.items, row => row.id), ['003']);
  assert.equal(page.hasMore, false);
  assert.equal(w.__hgFeedCoverData('001'), 'data:image/png;base64,BBBB');
  assert.equal(w.__hgFeedCoverReady('001'), true);
  assert.equal(calls.cover.length, 2);
  player.cleanup();
  player.cleanup();
  assert.equal(w.__hgNativeFeedQueue[token], undefined);
  assert.equal(state.feedResources, null);
  assert.equal(state.feedContext, null);
  assert.equal(state.feedListMode, false);
  assert.equal(state.feedReturnId, '001');
  assert.equal(w.__hgFeedCoverData('001'), '');
  assert.equal(calls.cover.length, 2);
  console.log('播放会话通过：打开互斥、旧回包隔离、续页与封面去重、同令牌续刷、重复清理');
}

const watchdog = setTimeout(() => { throw new Error('播放会话测试超时，有请求未收尾'); }, 5000);
check().catch(error => { console.error(error); process.exitCode = 1; }).finally(() => clearTimeout(watchdog));
