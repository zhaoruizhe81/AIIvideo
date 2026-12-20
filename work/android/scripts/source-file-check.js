'use strict';
// 直接运行页面脚本，替代原生文件选择器、二维码页面和确认框，检查桥参数与重启时机。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assets = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const calls = [], dialogs = [], notices = [];
const nodes = new Map();
let reveal;
function node(id) {
  if (!nodes.has(id)) nodes.set(id, {
    id, value: '', hidden: true, querySelector: node, querySelectorAll: () => [],
    addEventListener() {}, setAttribute() {}, insertAdjacentHTML() {}, scrollIntoView() {},
    showModal() { this.open = true; }, close() { this.open = false; },
    focus() { context.document.activeElement = this; },
  });
  return nodes.get(id);
}
const file = {name: '测试源', version: '1.0', author: '作者', origin: 'https://example.org',
  hosts: ['a.example.org', 'b.example.org'], spiderId: 'test', installed: true, token: 'preview-only'};
let selection = file, accept = false, saved = false, restarts = 0;
const context = vm.createContext({
  setTimeout(fn) { reveal = fn; return fn; }, clearTimeout(fn) { if (reveal === fn) reveal = undefined; },
  window: {}, document: {getElementById: node, addEventListener(type, cb) { this[type] = cb; },
    removeEventListener(type, cb) { if (this[type] === cb) delete this[type]; }, body: {classList: {toggle() {}}}},
  content: {}, contentReady: Promise.resolve(), routeToken: 1, state: {},
  esc: String, icon: String, asArray: value => value,
  toast: text => notices.push(text), restartAfterSource() { restarts++; },
  askConfirmation(...args) { assert.ok(!node('source-wait').open); dialogs.push(args); return accept; },
  async bridgeCall(action, args, timeout) {
    if (action === 'source' && args.id === 'get') return {ok: true, configured: false};
    calls.push([action, JSON.stringify(args), timeout]);
    if (action === 'source-file-open' || action === 'source-file-scan') return selection;
    if (action === 'source-file-show') return true;
    if (action === 'source' && args.id.startsWith('set?')) return args.id.endsWith('a.json') ? {ok:true} : {ok: false, error: 'MARKET_SOURCES'};
    if (action === 'source' && args.id.startsWith('fetch?')) return {ok: true, body: JSON.stringify({sources: [{name:'清单条目', url:'https://example.org/a.json'}]})};
    if (action === 'source-file-install') {
      assert.equal(node('source-wait').open, true);
      assert.equal(node('source-stage').textContent, '正在导入内容源');
      return {name: file.name};
    }
    if (action === 'source-file-cancel') return true;
    if (action === 'source-file-export') return saved;
    throw new Error('意外的桥调用 ' + action);
  },
});
for (const name of ['setup.js', 'app-api.js', 'source-market.js']) {
  vm.runInContext(fs.readFileSync(path.join(assets, name), 'utf8'), context, {filename: name});
}

async function run() {
  const setup = context.window.HGSetup;
  await setup.ensure();
  assert.equal(setup.unconfigured, true);
  assert.equal(node('setup-overlay').hidden, true);
  setup.open();
  const button = node('setup-import-file');
  const pending = button.onclick();
  context.document.hidden = true;
  context.document.visibilitychange();
  assert.ok(!node('source-wait').open);
  context.document.hidden = false;
  context.document.visibilitychange();
  assert.ok(!node('source-wait').open);
  reveal();
  assert.equal(node('source-wait').open, true);
  assert.equal(node('setup-submit').disabled, true);
  await button.onclick();
  await pending;
  assert.equal(context.document.visibilitychange, undefined);
  assert.equal(reveal, undefined);
  assert.equal(node('source-wait').open, false);
  const open = ['source-file-open', '{}', 0];
  const token = JSON.stringify({token: file.token});
  assert.deepEqual(calls.splice(0), [open, ['source-file-cancel', token, 0]]);
  const preview = dialogs.pop()[1];
  for (const text of [file.name, file.version, file.author, file.origin, ...file.hosts, file.spiderId, '代码', '信任', '覆盖']) {
    assert.ok(preview.includes(text), text);
  }
  assert.ok(!preview.includes(file.token));
  assert.match(preview, /访问域名.*静态识别/);
  assert.match(preview, /声明.*可能不完整.*脚本动态.*绝对路径/);
  assert.equal(context.document.activeElement, button);
  assert.equal(node('setup-overlay').hidden, false);
  selection = false;
  await button.onclick();
  assert.deepEqual(calls.splice(0), [open]);
  assert.equal(dialogs.length, 0);
  selection = {...file, installed: false, spiderId: '', hosts: []};
  const stale = context.transferSourceFile('import');
  context.routeToken++;
  await stale;
  assert.deepEqual(calls.splice(0), [open, ['source-file-cancel', token, 0]]);
  assert.equal(dialogs.length, 0);

  const scan = ['source-file-scan', '{}', 0];
  const scanner = node('setup-scan');
  selection = false;
  const scanning = scanner.onclick();
  assert.equal(button.disabled, true);
  await button.onclick();
  await scanning;
  assert.deepEqual(calls.splice(0), [scan]);
  assert.equal(context.document.activeElement, scanner);
  selection = file;
  await scanner.onclick();
  assert.equal(dialogs.pop()[1], preview);
  assert.deepEqual(calls.splice(0), [scan, ['source-file-cancel', token, 0]]);
  const closing = scanner.onclick();
  setup.close();
  setup.open();
  await closing;
  assert.equal(dialogs.length, 0);
  assert.deepEqual(calls.splice(0), [scan, ['source-file-cancel', token, 0]]);

  const https = 'https://example.org/list.json?a=1&b=2';
  selection = {url: https};
  node('setup-input').value = '草稿';
  await scanner.onclick();
  assert.ok(dialogs.pop()[1].includes(https));
  assert.equal(node('setup-input').value, '草稿');
  assert.deepEqual(calls.splice(0), [scan]);
  accept = true;
  await scanner.onclick();
  dialogs.pop();
  assert.deepEqual(calls.splice(0), [scan, ...['set', 'fetch'].map(op =>
    ['source', JSON.stringify({id: op + '?url=' + encodeURIComponent(https)}), undefined])]);
  assert.equal(node('setup-input').value, https);
  assert.match(node('setup-market').innerHTML, /清单条目/);
  assert.equal(node('setup-market').hidden, false);
  assert.equal(scanner.disabled, false);
  assert.equal(restarts, 0);
  setup.close();
  const confirm = context.askConfirmation;
  context.askConfirmation = () => { context.state.route = 'other'; return true; };
  selection = file;
  await context.transferSourceFile('scan');
  assert.deepEqual(calls.splice(0), [scan, ['source-file-cancel', token, 0]]);
  context.askConfirmation = confirm;
  selection = {url: 'http://example.org/a.json'};
  await assert.rejects(context.transferSourceFile('scan'), /HTTPS/);
  assert.deepEqual(calls.splice(0), [scan]);
  accept = false;
  context.state.sources = [];
  context.renderSourceSettings();
  assert.match(context.content.innerHTML, /data-source-file="scan".*相册/);
  assert.doesNotMatch(context.content.innerHTML, /data-source-file="share/);
  const url = 'aiisource://local';
  context.state.sources = [{active: true, url, name: '本地'}];
  context.renderSourceSettings();
  const html = context.content.innerHTML;
  for (const key of ['use', 'note', 'forget']) assert.ok(html.includes(`data-source-${key}="${url}"`));
  assert.doesNotMatch(html, /data-source-refetch/);
  assert.match(html, /data-source-file="export"/);
  assert.match(html, /data-source-file="share"/);
  assert.doesNotMatch(html, /data-source-file="share-url"/);
  await context.transferSourceFile('share-url');
  await context.transferSourceFile('share');
  assert.match(dialogs.pop()[1], /敏感信息/);
  assert.equal(calls.length, 0);
  accept = true;
  const showing = context.transferSourceFile('share');
  await context.transferSourceFile('scan');
  assert.equal(await showing, false);
  dialogs.pop();
  context.state.sources = [{active: false, url}, {active: true, url: https}];
  context.renderSourceSettings();
  assert.match(context.content.innerHTML, /data-source-file="share-url"/);
  await context.transferSourceFile('share-url');
  assert.ok(dialogs.pop()[1].includes(https));
  assert.deepEqual(calls.splice(0), [['source-file-show', '{}', 0], ['source-file-show', JSON.stringify({url: https}), 0]]);
  assert.equal(restarts, 0);
  accept = false;
  setup.open();
  node('setup-input').value = url;
  await setup.submit();
  await context.transferSourceFile('export');
  assert.match(dialogs.pop()[1], /敏感信息/);
  assert.equal(calls.length, 0);
  accept = true;
  await context.transferSourceFile('export');
  assert.equal(notices.length, 0);
  saved = true;
  await context.transferSourceFile('export');
  assert.deepEqual(calls.splice(0), Array(2).fill(['source-file-export', '{}', 0]));
  assert.match(notices.pop(), /已导出/);
  assert.equal(restarts, 0);
  selection = {...file, installed: false, spiderId: '', hosts: []};
  await button.onclick();
  assert.deepEqual(calls.splice(0), [open, ['source-file-install', token, 0]]);
  const emptyPreview = dialogs.pop()[1];
  assert.doesNotMatch(emptyPreview, /覆盖/);
  assert.match(emptyPreview, /可能不完整/);
  assert.match(emptyPreview, /未识别到域名声明/);
  assert.equal(restarts, 1);
  assert.equal(button.disabled, true);
  await context.transferSourceFile('scan');
  assert.deepEqual(calls.splice(0), [scan, ['source-file-install', token, 0]]);
  assert.equal(restarts, 2);
  // 模拟重启后的设置页扫码，确认单源沿用原流程探测脚本并重启。
  setup.close();
  node('setup-submit').disabled = false;
  context.window.restartAfterSource = context.restartAfterSource;
  selection = {url: 'https://example.org/a.json'};
  const address = await context.transferSourceFile('scan');
  assert.equal(address, selection.url);
  await setup.submitScanned(address);
  assert.deepEqual(calls, [scan, ...['set', 'fetch'].map(op =>
    ['source', JSON.stringify({id: op + '?url=' + encodeURIComponent(address)}), undefined])]);
  assert.equal(restarts, 3);
  console.log('源文件导入导出、扫码预览、清单、切页取消与二维码分享检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
