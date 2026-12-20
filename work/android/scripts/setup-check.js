'use strict';
// 验证无源启动、手动引导、导入互斥、清单切换和键盘提交。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assets = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const script = fs.readFileSync(path.join(assets, 'setup.js'), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

function fixture(configured) {
  const nodes = {}, calls = [], backStates = [];
  const node = id => nodes[id] || (nodes[id] = {
    id, hidden: ['setup-overlay', 'setup-error', 'confirm-overlay'].includes(id), value: '',
    setAttribute() {}, insertAdjacentHTML() {}, scrollIntoView() {},
    showModal() { assert.ok(!this.open); this.open = true; }, close() { this.open = false; },
    focus() { document.activeElement = this; },
    addEventListener(type, fn) { this['on' + type] = fn; },
    querySelector: node, querySelectorAll: () => [],
  });
  const document = {getElementById: node, addEventListener(type, fn) { this['on' + type] = fn; }, body: {classList: {toggle() {}}}};
  const market = node('setup-market');
  const check = node('check');
  market.querySelectorAll = () => [check];
  market.querySelector = selector => selector === 'input:checked' && !check.checked ? null : check;
  const context = {
    window: {}, document, console, esc: String,
    updateBackEnabled() { backStates.push(!node('setup-overlay').hidden); },
    async bridgeCall(action, args) {
      calls.push(args.id);
      if (args.id === 'get') return {ok: true, configured, identity: 'src-a', url: configured ? 'https://example.org/a.json' : ''};
      if (args.id === 'web') return {ok: true, web: {}};
      if (args.id.startsWith('set?')) return {ok: false, error: 'MARKET_SOURCES'};
      return {ok: true, body: JSON.stringify({sources: [null, {url: 'https://example.org/a.json'}]})};
    },
  };
  vm.runInNewContext(script, context);
  return {context, calls, node, backStates, setup: context.window.HGSetup};
}

async function run() {
  const existing = fixture(true);
  await Promise.all([existing.setup.ensure(), existing.setup.ensure()]);
  assert.deepEqual(existing.calls, ['get', 'web']);
  assert.equal(existing.setup.unconfigured, false);
  assert.equal(existing.context.window.HG_CACHE_SCOPE, 'https://example.org/a.json');
  assert.equal(existing.node('setup-overlay').hidden, true);
  assert.equal(existing.context.window.HG_SOURCE_KEY, 'src-a');

  const {setup, context, calls, node, backStates} = fixture(false);
  const entry = node('entry');
  entry.focus();
  let ready = false;
  setup.ensure().then(() => { ready = true; });
  await tick();
  assert.equal(ready, true);
  assert.equal(setup.unconfigured, true);
  assert.equal(node('setup-overlay').hidden, true);
  assert.equal(context.document.activeElement, entry);
  assert.deepEqual(backStates, []);
  setup.open();
  assert.equal(node('setup-overlay').hidden, false);
  node('setup-back').onclick();
  assert.equal(node('setup-overlay').hidden, true);
  assert.equal(context.document.activeElement, entry);
  assert.deepEqual(backStates, [true, false]);
  const wait = node('source-wait'), stage = node('source-stage');
  const first = setup.showWait('正在导入');
  assert.equal(wait.open, true);
  assert.equal(setup.minimizeWait(), true);
  assert.equal(setup.minimizeWait(), false);
  first.update('正在安装');
  assert.equal(wait.open, false);
  assert.equal(setup.resumeWait(), true);
  assert.equal(stage.textContent, '正在安装');
  const second = setup.showWait('正在打开片库');
  first.finish();
  first.update('过期');
  assert.equal(stage.textContent, '正在打开片库');
  assert.equal(wait.open, true);
  second.finish();
  assert.equal(setup.resumeWait(), false);
  setup.open();
  const escape = () => context.document.onkeydown({key: 'Escape', preventDefault() {}});
  const confirm = node('confirm-overlay');
  confirm.hidden = false;
  node('confirm-cancel').click = () => { confirm.hidden = true; };
  escape();
  assert.equal(confirm.hidden, true);
  assert.equal(node('setup-overlay').hidden, false);
  escape();
  assert.equal(node('setup-overlay').hidden, true);
  assert.equal(setup.unconfigured, true);
  setup.open();
  const input = node('setup-input'), restore = node('setup-restore');
  assert.equal(context.document.activeElement.id, 'setup-title');
  await setup.submit();
  assert.equal(context.document.activeElement, input);
  assert.equal(node('setup-error').hidden, false);

  input.value = 'https://example.org/list.json';
  let finish;
  const imports = [];
  context.transferLocalData = action => new Promise(resolve => { imports.push(action); finish = resolve; });
  const pending = restore.onclick();
  await restore.onclick();
  await setup.submit();
  assert.deepEqual(imports, ['import-data']);
  assert.deepEqual(calls, ['get']);
  assert.equal(input.disabled, true);
  finish(false);
  await pending;
  assert.equal(context.document.activeElement, restore);
  assert.equal(input.disabled, false);
  context.transferLocalData = async () => { throw new Error('读取失败'); };
  await restore.onclick();
  assert.match(node('setup-error').textContent, /读取失败/);
  context.transferLocalData = async () => true;
  await restore.onclick();
  assert.equal(node('setup-overlay').hidden, false);
  assert.equal(setup.unconfigured, true);
  assert.equal(input.value, 'https://example.org/list.json');

  const enter = {key: 'Enter', preventDefault() {}};
  input.onkeydown({...enter, isComposing: true});
  assert.deepEqual(calls, ['get']);
  input.onkeydown(enter);
  input.onkeydown(enter);
  assert.equal(wait.open, true);
  assert.equal(stage.textContent, '正在读取内容源');
  assert.equal(restore.disabled, true);
  await tick();
  assert.equal(wait.open, false);
  assert.equal(calls.filter(id => id.startsWith('set?')).length, 1);
  assert.equal(context.document.activeElement, node('check'));
  const apply = node('setup-market-apply');
  assert.equal(apply.disabled, true);
  node('check').checked = true;
  node('check').onchange();
  assert.equal(apply.disabled, false);
  context.bridgeCall = async () => { throw new Error('连接超时'); };
  const adding = apply.onclick();
  assert.match(stage.textContent, /正在添加内容源 1\/1/);
  await adding;
  assert.equal(wait.open, false);
  assert.match(node('setup-error').textContent, /连接超时/);
  assert.equal(context.document.activeElement, apply);
  assert.equal(restore.disabled, false);
  input.oninput();
  assert.equal(node('setup-market').hidden, true);
  assert.equal(apply.onclick, null);
  console.log('无源启动与添加源引导检查通过');
}

run().catch(error => { console.error(error); process.exitCode = 1; });
