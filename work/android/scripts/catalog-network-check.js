'use strict';
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
let now = 50000, calls = 0, online, respond;
const context = vm.createContext({
  contentReady: Promise.resolve(), performance: {now: () => now}, console: {log() {}},
  window: {HG_SOURCE_KEY: 'a', addEventListener(k, fn) { if (k === 'online') online = fn; }},
  shape: {apiPathFor: a => '/' + a, envelopeKey: () => '', adaptHome: x => x, adaptDetail: x => x},
  asArray: x => x, bridgeCall(a, b, ms) {
    if (a === 'library') return 42;
    calls++;
    assert.equal(b.timeoutMs, ms);
    return respond(b, ms);
  }
});
for (const file of ['app-data.js', 'app-api.js']) vm.runInContext(fs.readFileSync(path.join(dir, file), 'utf8'), context);
async function check() {
  const home = () => context.api('home');
  const fail = () => { throw Error('unexpected end of stream'); };
  respond = fail;
  await Promise.all([assert.rejects(home(), /stream/), assert.rejects(home(), /stream/)]);
  assert.equal(calls, 1);
  await assert.rejects(home(), /stream/);
  await assert.rejects(context.api('category'), /暂停/);
  assert.equal(calls, 2);
  assert.equal(await context.api('library'), 42);
  now += 14999;
  await assert.rejects(home(), /暂停/);
  now++;
  await Promise.all([assert.rejects(home(), /stream/), assert.rejects(context.api('search'), /暂停/)]);
  now += 29999;
  await assert.rejects(home(), /暂停/);
  online();
  await assert.rejects(home(), /stream/);
  now += 59999;
  await assert.rejects(home(), /暂停/);
  context.allowCatalogProbe();
  respond = () => ({ok:true});
  assert.equal((await home()).ok, true);
  respond = () => { throw Error('HTTP 404'); };
  for (let i=0;i<3;i++) await assert.rejects(home(), /404/);
  respond = fail;
  for (let i=0;i<2;i++) await assert.rejects(home(), /stream/);
  context.window.HG_SOURCE_KEY = 'b';
  context.window.HG_SITE = {spider:'demo'};
  context.window.HGModel = {fromBridge:x=>x};
  respond = (b, ms) => {
    if (b.cap === '__meta') { assert.equal(ms,8000); now += 2200; return {caps:['home']}; }
    assert.equal(ms,5800); return {ok:true};
  };
  assert.equal((await home()).ok,true);
  context.window.HG_SPIDER_META_RESET();
  respond = () => { now += 8100; return {caps:['home']}; };
  const before = calls;
  await assert.rejects(home(), /超时/);
  assert.equal(calls, before + 1);
  context.window.HG_SPIDER_META_RESET();
  const detail = priority => context.api('detail', {id:'007'}, undefined, priority);
  const seen = [];
  let finish;
  respond = (b, ms) => {
    seen.push([b.cap,b.priority,ms]);
    if (b.priority === 'background') return new Promise(resolve => { finish = resolve; });
    return {ok:true};
  };
  const prefetch = detail('background');
  await Promise.all([detail(),detail()]);
  finish({ok:true});
  await prefetch;
  assert.deepEqual(seen,[['detail','background',2500],['detail','interactive',10500]]);
  respond = fail;
  for (let i=0;i<3;i++) await assert.rejects(detail('background'), /stream/);
  assert.equal(context.netCoolingDown(),false);
  await assert.rejects(detail(), /stream/);
  await assert.rejects(detail('background'), /暂停/);
  now += 30001;
  await assert.rejects(detail('background'), /stream/);
  context.window.HG_SITE = {};
  respond = (b, ms) => ({ms,priority:b.priority});
  assert.equal((await detail()).ms,8000);
  assert.equal((await detail('background')).ms,2500);
  assert.equal((await detail()).priority,'interactive');
  const proxyFailure = 'Unexpected response code for CONNECT: 501';
  assert.match(context.window.hgProxyHint(proxyFailure), /不支持 HTTPS/);
  assert.match(context.window.hgProxyHint('Failed to authenticate with proxy'), /身份验证/);
  assert.equal(context.window.hgProxyHint('HTTP 501'), '');
  respond = () => { throw Error(proxyFailure); };
  for (let i=0;i<2;i++) await assert.rejects(detail(), /CONNECT/);
  assert.equal(context.netCoolingDown(),true);
  console.log('目录预算、并发合并、分级暂停、单次恢复、换源隔离和本地访问通过');
}
check().catch(e => { console.error(e); process.exitCode = 1; });
