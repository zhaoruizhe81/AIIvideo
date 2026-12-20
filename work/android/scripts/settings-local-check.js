'use strict';
// node scripts/settings-local-check.js [转译后的资源目录]
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');

async function run() {
  const buttons = {}, calls = [], prompts = [], notices = [];
  const content = {querySelector:selector => buttons[selector] = {}};
  const state = {route:'settings', library:{source:'a', sourceName:'<本站>', progress:[], likes:[{id:1}], bookmarks:[]}};
  let words = [], confirm = true, loaded = true;
  const w = vm.createContext({
    state, content, scroll:{scrollTop:93}, routeToken:1, HG_SOURCE_KEY:'a', addEventListener:() => {},
    themeMode:() => 'system', appVersion:'1', updateCheck:{}, icon:() => '',
    esc:value => String(value).replace(/</g, '&lt;').replace(/>/g, '&gt;'),
    toast:(...args) => notices.push(args), searchWrites:Promise.resolve(),
    migrateSearchHistory:async () => {}, hideSearchHistory:() => {}, invalidateLibrary:() => {},
    refreshLibrary:async () => loaded,
    askConfirmation:async (...args) => { prompts.push(args); return confirm; },
    writeSearchHistory:async action => { calls.push(action); words = []; },
    api:async (action, args, timeout) => {
      calls.push(action);
      if (action === 'search-history') return words;
      assert.equal(action, 'import-data');
      assert.equal(timeout, 0);
      words = ['新词'];
      return {added:3, updated:2, skipped:1};
    }
  });
  w.window = w;
  for (const file of ['app-library.js', 'app-settings.js']) {
    vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file});
  }
  function disabled(tab) {
    const button = content.innerHTML.match(new RegExp(`data-clear="${tab}"[^>]*>`));
    assert(button, tab);
    return button[0].includes('disabled');
  }
  w.renderSettings();
  assert.doesNotMatch(content.innerHTML, /data-clear|data-factory-reset/);
  const reading = buttons['[data-local-data]'].onclick();
  assert.equal(w.localDataPageOpen(), true);
  assert.equal(state.route, 'settings');
  assert.equal(w.scroll.scrollTop, 0);
  assert(disabled('likes'));
  await w.clearLocalData('likes');
  await reading;
  assert.match(content.innerHTML, /&lt;本站&gt;/);
  assert.match(content.innerHTML, /全部来源.*明文 JSON.*16 MiB/);
  assert(!disabled('likes') && disabled('history') && disabled('search'));
  await w.clearLocalData('search');
  assert.equal(prompts.length, 0);

  loaded = false;
  await w.readLocalData();
  assert(disabled('likes'));
  await w.clearLocalData('likes');
  assert.equal(prompts.length, 0);
  loaded = true;
  words = null;
  await buttons['[data-local-retry]'].onclick();
  assert(disabled('search') && disabled('likes'));
  await w.transferLocalData('import-data');
  assert.match(content.innerHTML, /新增 3 · 更新 2 · 跳过 1/);
  assert(!disabled('search'));
  const clear = w.clearLocalData('search');
  w.HG_SOURCE_KEY = 'b';
  await clear;
  assert(!calls.includes('clear-search'));
  w.HG_SOURCE_KEY = 'a';
  await w.clearLocalData('search');
  assert.equal(calls.filter(action => action === 'clear-search').length, 1);
  assert(disabled('search'));
  assert.match(prompts.at(-1)[1], /<本站>/);
  assert.equal(prompts.at(-1)[3], true);
  confirm = false;
  await w.runFactoryReset();
  assert.equal(prompts.at(-1)[3], true);
  assert.equal(notices.length, 2);

  const late = w.readLocalData();
  assert.equal(w.closeLocalDataPage(), true);
  await late;
  assert.equal(w.scroll.scrollTop, 93);
  assert.equal(w.closeLocalDataPage(), false);
  assert.doesNotMatch(content.innerHTML, /data-clear/);
  state.route = 'home';
  confirm = true;
  await w.transferLocalData('import-data');
  assert.match(notices.at(-1)[0], /新增 3 · 更新 2 · 跳过 1/);
  console.log('通过 设置子页、来源与清空保护、备份恢复反馈、首启恢复');
}

run().catch(error => { console.error(error); process.exitCode = 1; });
