#!/usr/bin/env node
'use strict';
// node scripts/app-update-check.js [转译后的 app-update.js 路径]
const fs = require('fs');
const vm = require('vm');
const assert = require('assert').strict;
const source = fs.readFileSync(process.argv[2] || `${__dirname}/../app/src/main/assets/app-update.js`, 'utf8');
const available = {status: 'available', version: '2.2.1', size: 100};
const active = {...available, downloading: true, progress: 57};
const stopped = {...available, downloading: false};
const saved = JSON.stringify({phase: 'downloading', progress: 42, at: Date.now()});

function page(marker) {
  const values = new Map();
  if (marker) values.set('hgupd:phase', marker);
  const calls = [];
  const tail = {};
  let ready, timer;
  const sandbox = {
    localStorage: {
      getItem: key => values.get(key), setItem: (key, value) => values.set(key, value),
      removeItem: key => values.delete(key)
    },
    document: {
      getElementById: () => tail,
      addEventListener(type, fn) { if (type === 'DOMContentLoaded') ready = fn; }
    },
    toast() {},
    setTimeout(fn, ms) { timer = {fn, ms}; return timer; },
    clearTimeout(id) { if (id === timer) timer = null; }
  };
  sandbox.window = sandbox;
  vm.runInNewContext(source + '\nfunction updateTailMarkup() { return updateCheck.phase; }\nwindow.u = updateCheck;', sandbox);
  // 与 app.html 一致，先加载更新脚本，后注册桥。
  sandbox.api = (action, args, timeout) => new Promise((resolve, reject) =>
    calls.push({action, args, timeout, resolve, reject}));
  return {values, calls, tail, sandbox, ready, timer: () => timer};
}

async function recovery() {
  for (const marker of [saved, undefined, 'bad json']) {
    const {sandbox, calls, values, ready, timer} = page(marker);
    const restore = ready();
    assert.equal(calls[0].action, 'cached-update');
    assert.ok(calls[0].timeout > 0 && calls[0].timeout < 4000);
    calls[0].resolve(active);
    await restore;
    assert.equal(sandbox.u.phase, 'downloading');
    assert.equal(sandbox.u.progress, 57);
    assert.equal(sandbox.u.info.version, active.version);
    await sandbox.autoCheckUpdate();
    await sandbox.checkAppUpdate();
    await sandbox.downloadAppUpdate();
    assert.equal(calls.length, 1);
    assert.ok(timer().ms <= 5000);
    timer().fn();
    sandbox.hgUpdateProgress(62);
    calls[1].resolve(stopped);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(sandbox.u.progress, 62);
    // 旧页面收到下载异常，新页面仅能从下一次查询获知任务已结束。
    timer().fn();
    calls[2].resolve(stopped);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(sandbox.u.phase, 'available');
    assert.equal(values.has('hgupd:phase'), false);
    assert.equal(timer(), null);
  }

  const {sandbox, calls, values, ready} = page(saved);
  const restore = ready();
  calls[0].resolve(stopped);
  await restore;
  assert.equal(sandbox.u.phase, 'available');
  assert.equal(sandbox.u.progress, 0);
  assert.equal(values.has('hgupd:phase'), false);
  const download = sandbox.downloadAppUpdate();
  assert.equal(calls[1].action, 'download-update');
  sandbox.hgUpdateProgress(35);
  calls[1].reject(new Error('镜像均失败'));
  await download;
  assert.equal(sandbox.u.phase, 'available');
  assert.equal(sandbox.u.progress, 0);

  for (const result of [null, {status: 'none', downloading: false}]) {
    const p = page(saved);
    const pending = p.ready();
    if (result) p.calls[0].resolve(result);
    else p.calls[0].reject(new Error('查询超时'));
    await pending;
    assert.equal(p.sandbox.u.phase, 'error');
    assert.equal(p.values.has('hgupd:phase'), false);
    const manual = p.sandbox.checkAppUpdate();
    assert.equal(p.calls[1].action, 'check-update');
    p.calls[1].resolve(available);
    await manual;
    assert.equal(p.sandbox.u.phase, 'available');
  }
}

async function races() {
  for (const [hook, value, phase, progress] of [
    ['hgUpdateProgress', 68, 'downloading', 68], ['hgUpdateProgress', 100, 'ready', 100],
    ['hgUpdateFailed', null, 'error', 0], ['hgUpdateInstallCancelled', null, 'idle', 0]
  ]) {
    const {sandbox, calls, ready} = page(saved);
    const restore = ready();
    sandbox[hook](value);
    calls[0].resolve(active);
    await restore;
    assert.equal(sandbox.u.phase, phase, hook);
    assert.equal(sandbox.u.progress, progress, hook);
  }
  const {sandbox, calls, ready} = page(saved);
  const restore = ready();
  const manual = sandbox.checkAppUpdate();
  calls[1].resolve(available);
  await manual;
  calls[0].resolve(active);
  await restore;
  assert.equal(sandbox.u.phase, 'available');
}

async function run() {
  await recovery();
  await races();
  const {sandbox, calls, tail, values, ready} = page();
  const startup = ready();
  calls.shift().resolve(stopped);
  await startup;
  assert.equal(sandbox.u.phase, 'idle');
  const auto = sandbox.autoCheckUpdate();
  const manual = sandbox.checkAppUpdate();
  sandbox.checkAppUpdate();
  assert.equal(calls.length, 2);
  for (const call of calls) {
    assert.equal(call.action, 'check-update');
    assert.ok(call.timeout === 0 || call.timeout > 45000);
  }
  calls[1].resolve(available);
  await manual;
  assert.equal(tail.innerHTML, 'available');
  const downloading = sandbox.downloadAppUpdate();
  sandbox.downloadAppUpdate();
  assert.equal(calls.length, 3);
  assert.equal(calls[2].timeout, 0);
  sandbox.hgUpdateProgress(37);
  calls[0].resolve(available);
  await auto;
  assert.equal(tail.innerHTML, 'downloading');
  assert.equal(sandbox.u.progress, 37);
  calls[2].reject(new Error('已有更新在下载中'));
  await new Promise(resolve => setImmediate(resolve));
  const busy = calls.pop();
  assert.equal(busy.action, 'cached-update');
  busy.resolve(active);
  await downloading;
  assert.equal(tail.innerHTML, 'downloading');
  assert.equal(sandbox.u.progress, 57);
  for (const hook of ['hgUpdateInstallError', 'hgUpdateInstallPermissionDenied', 'hgUpdateInstallCancelled']) {
    sandbox.hgUpdateProgress(100);
    assert.equal(tail.innerHTML, 'ready');
    sandbox[hook]();
    assert.ok(['available', 'error', 'idle'].includes(tail.innerHTML), hook);
    assert.equal(sandbox.u.progress, 0);
    assert.equal(values.has('hgupd:phase'), false);
  }
  const retry = sandbox.checkAppUpdate();
  calls[3].resolve({status: 'unpublished'});
  await retry;
  assert.equal(tail.innerHTML, 'available');
  sandbox.hgUpdateFailed();
  assert.equal(tail.innerHTML, 'error');
  const cached = sandbox.checkAppUpdate();
  calls[4].resolve({status: 'unpublished', available_manifest: available});
  await cached;
  assert.equal(tail.innerHTML, 'available');
  const pending = sandbox.downloadAppUpdate();
  sandbox.hgUpdateProgress(100);
  sandbox.hgUpdateInstallCancelled();
  calls[5].reject(new Error('已有更新在下载中'));
  await pending;
  assert.equal(tail.innerHTML, 'available');
  console.log('更新状态回归通过（重载、进程丢失、停更、查询竞争、重复下载与安装回调）');
}
process.exitCode = 1;
run().then(() => { process.exitCode = 0; }, error => console.error(error));
