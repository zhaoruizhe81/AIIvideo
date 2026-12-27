'use strict';
// 只在 Node 沙箱内执行包内脚本。控制每个 load/error 的时机，替换最终解析结果，禁止真实请求。
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const tick = () => new Promise(resolve => setImmediate(resolve));
const playerFiles = ['feed-episodes.js','feed-session.js','feed-player.js'];
const scripts = ['hxm-exec.js','hxm.wasm.js','md5.js','hxm.js','http.js','agedm-play.js'].map(f => 'hxm/' + f);
const marker = 'agedm-wasm:age_fake', url = 'https://media.invalid/age';

function page(root, source) {
  const queue = [], requests = [], timers = new Map(), resolved = [];
  let now = 100000, serial = 0;
  const w = vm.createContext({URL, TextEncoder, TextDecoder, crypto:{}, HG_SOURCE_KEY:source,
    Date:{now:() => now}, performance:{now:() => now},
    setTimeout(fn, ms) { timers.set(++serial, {fn, at:now+ms}); return serial; },
    clearTimeout(key) { timers.delete(key); },
    document:{
      createElement(tag) {
        assert.equal(tag, 'script');
        return {remove() { const i = queue.indexOf(this); if (i >= 0) queue.splice(i, 1); }};
      },
      head:{appendChild(script) { requests.push(script.src); queue.push(script); }}
    },
    api:async () => ({source:marker}), localStorage:{getItem:() => null, setItem() {}}
  });
  w.window = w;
  function execute(file) { vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file}); }
  playerFiles.forEach(execute);
  execute('app-playback.js');
  assert.equal(w.HG_AGEDM_PLAY, undefined);
  assert.deepEqual(requests, []);
  async function advance(ms) {
    now += ms;
    for (const [key, timer] of timers) if (timer.at <= now) { timers.delete(key); timer.fn(); }
    await tick();
  }
  async function load(files, stubResolver = true) {
    for (const file of files) {
      assert.deepEqual(queue.map(script => script.src), [file]);
      execute(file);
      if (stubResolver && file === scripts.at(-1)) {
        const resolver = w.HG_AGEDM_PLAY;
        for (const method of ['resolve','resolveAny']) {
          assert.equal(typeof resolver[method], 'function');
          resolver[method] = async (input, step, left) => { resolved.push([method,input,left()]); return url; };
        }
      }
      queue[0].onload(); await tick();
    }
  }
  const start = (ep, info = {source:marker}) => w.HGFeedPlayer.resolveEpisode(async () => info, '007', ep);
  return {w, queue, requests, timers, resolved, advance, load, start};
}

async function checkAgePlayback(root) {
  const html = fs.readFileSync(path.join(root, 'app.html'), 'utf8');
  const startup = [...html.matchAll(/<script\b[^>]*\bsrc=["']([^"']+)["']/gi)].map(m => m[1]);
  assert.deepEqual(startup.filter(src => src.startsWith('feed-')), playerFiles);
  assert.deepEqual(startup.filter(src => src.includes('hxm/')), []);
  const csp = html.match(/<meta http-equiv="Content-Security-Policy"\s+content="([^"]+)"/)[1];
  assert.match(csp, /script-src 'self' 'unsafe-inline' 'unsafe-eval';/);
  assert.match(csp, /connect-src 'none'; media-src 'none';/);
  const bytes = files => files.reduce((sum, f) => sum + fs.statSync(path.join(root, f)).size, 0);
  // 干净源码树可以还没生成 site-web.js，禁止把缺项计为零字节。
  if (fs.existsSync(path.join(root,'site-web.js'))) {
    console.log(`启动外部脚本 ${startup.length} 个 ${bytes(startup)} 字节，播放模块 ${bytes(playerFiles)} 字节，AGE 按需 ${scripts.length} 个 ${bytes(scripts)} 字节`);
  }
  page(root, '');
  const plain = page(root, '普通');
  assert.equal((await plain.start(1, {url})).url, url);
  assert.deepEqual(plain.requests, []);

  const p = page(root, 'AGE');
  const first = p.start(1), poll = () => p.w.__hgNativeEpisode('007', 2);
  assert.equal(poll(), '');
  await p.advance(1700);
  await p.load(scripts);
  assert.equal((await first).url, url);
  assert.equal(poll().url, url);
  const lines = [{url:marker}];
  assert.equal((await p.start(3, {source:marker, lines})).url, url);
  assert.deepEqual(p.resolved, [['resolve','age_fake',13300], ['resolve','age_fake',13300], ['resolveAny',lines,15000]]);
  assert.deepEqual(p.requests, scripts);
  assert.equal(p.timers.size, 0);

  // 加载出错或未导出时，从失败的依赖重试。已有直链仍可用。
  const retry = page(root, 'AGE');
  const bad = assert.rejects(retry.start(1), /加载失败/);
  await tick(); await retry.load(scripts.slice(0, 2));
  retry.queue[0].onerror(); await bad;
  const fallback = retry.start(1, {source:marker, lines:[{url}]}); await tick();
  retry.queue[0].onload();
  assert.equal((await fallback).url, url);
  const good = retry.start(1); await tick(); await retry.load(scripts.slice(2));
  assert.equal((await good).url, url);
  assert.deepEqual(retry.requests, [...scripts.slice(0, 2), scripts[2], scripts[2], ...scripts.slice(2)]);
  assert.equal(retry.timers.size, 0);

  // 假桥截住真实 AGE 解析器的首次取页，核对扣掉脚本加载后的预算和重试入口。
  const ui = page(root, 'AGE'), opened = [], bridge = [], again = {}, back = {};
  const content = {querySelector:s => ({'[data-play-retry]':again, '[data-play-back]':back})[s]};
  ui.w.HG_BRIDGE = async (action,args,ms) => { bridge.push([action,args.priority,ms]); return {ok:false}; };
  ui.w.HG_PLAYER.command = async cmd => opened.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1])));
  const player = ui.w.HGFeedPlayer.create({state:{detail:{id:'007',episodes:[{number:1}]}}, content,
    api:ui.w.api, bridgeCall:async () => null, asArray:x => x, updateBackEnabled() {},
    renderDetail() { content.innerHTML = '选集'; }});
  player.open('007', 1); await tick();
  ui.queue[0].onerror(); await tick();
  assert.match(content.innerHTML, /重新尝试/);
  again.onclick(); await tick(); await ui.advance(2100); await ui.load(scripts, false);
  assert.deepEqual(bridge, [['http','playback',12900]]);
  assert.match(content.innerHTML, /重新尝试/);
  ui.w.HG_AGEDM_PLAY.resolve = async () => url;
  again.onclick(); await tick();
  assert.equal(opened[0].url, url);
  ui.w.__hgForgetEpisode('007', 1);
  let finish;
  ui.w.HG_AGEDM_PLAY.resolve = () => new Promise(resolve => { finish = resolve; });
  player.open('007', 1); await tick(); back.onclick(); finish(url); await tick();
  assert.equal(content.innerHTML, '选集');
  assert.equal(opened.length, 1);
  assert.deepEqual(ui.requests, [scripts[0], ...scripts]);
  assert.equal(ui.timers.size, 0);

  // 共用脚本的两集各有 15 秒。先超时的那集不得再启动解析，也不能中止另一集。
  const shared = page(root, 'AGE');
  const expired = assert.rejects(shared.start(1), /解析超时/);
  await shared.advance(4000);
  const later = shared.start(2); await tick();
  await shared.advance(11000); await expired;
  await shared.load(scripts);
  assert.equal((await later).url, url);
  assert.deepEqual(shared.resolved, [['resolve','age_fake',4000]]);
  assert.deepEqual(shared.requests, scripts);
  assert.equal(shared.timers.size, 0);

  const stalled = page(root, 'AGE');
  const timeout = assert.rejects(stalled.start(1), /解析超时/); await tick();
  const stale = stalled.queue[0];
  await stalled.advance(15000); await timeout;
  assert.equal(stale.onload, null);
  const restarted = stalled.start(1); await tick(); await stalled.load(scripts);
  assert.equal((await restarted).url, url);
  assert.deepEqual(stalled.requests, [scripts[0], ...scripts]);
  assert.equal(stalled.timers.size, 0);

  const switched = page(root, 'AGE');
  const discarded = assert.rejects(switched.start(1), /请求已失效/); await tick();
  switched.w.HG_SOURCE_KEY = '普通';
  switched.w.HGFeedPlayer.resetEpisodeUrls();
  await switched.load([scripts[0]]); await discarded;
  assert.deepEqual(switched.requests, [scripts[0]]);
  assert.equal(switched.timers.size, 0);
  console.log('无源、普通源和 AGE 启动均未加载 hxm，AGE 首播与邻集并发、顺序、重试及独立预算检查通过');
}

module.exports = checkAgePlayback;
if (require.main === module) {
  checkAgePlayback(process.argv[2] || path.join(__dirname, '../app/src/main/assets'))
    .catch(error => { console.error(error); process.exitCode = 1; });
}
