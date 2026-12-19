#!/usr/bin/env node
'use strict';
// node scripts/app-update-check.js [转译后的 app-update.js 路径]
const fs = require('fs');
const vm = require('vm');
const assert = require('assert').strict;
const source = fs.readFileSync(process.argv[2] || `${__dirname}/../app/src/main/assets/app-update.js`, 'utf8');
const values = new Map();
const calls = [];
const tail = {};
const sandbox = {
  localStorage: {
    getItem: key => values.get(key), setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key)
  },
  document: { getElementById: () => tail }, toast() {}, setTimeout() {}, clearTimeout() {},
  api: (action, args, timeout) => new Promise((resolve, reject) => calls.push({action, args, timeout, resolve, reject}))
};
sandbox.window = sandbox;
vm.runInNewContext(source + '\nfunction updateTailMarkup() { return updateCheck.phase; }\nwindow.u = updateCheck;', sandbox);

async function run() {
  const available = {status: 'available', version: '2.2.1', size: 100};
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
  await downloading;
  assert.equal(tail.innerHTML, 'downloading');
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
  console.log('更新状态回归通过');
}
process.exitCode = 1;
run().then(() => { process.exitCode = 0; }, error => console.error(error));
