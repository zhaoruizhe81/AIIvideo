// node scripts/downloads-check.js [转译后的资源目录]，只替换宿主和 DOM。
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));
const html = read('app.html');
assert.match(html, /downloads\.css/);
assert.match(html, /id="downloads-overlay" hidden/);
assert.match(html, /app-offline\.js[\s\S]+app-downloads\.js[\s\S]+src="app\.js"/);

function panel() {
  const parts = {};
  return {
    contains:() => false,
    set innerHTML(text) {
      this.html = text;
      this.rows = Array.from(text.matchAll(/data-dl="row" value="([^"]+)"/g), ([, value]) => {
        const line = {};
        return {value, line, querySelector:() => line};
      });
    },
    querySelector(selector) { return parts[selector] || (parts[selector] = {}); },
    querySelectorAll(selector) { return selector === '.dl-row' ? this.rows : []; }
  };
}

async function run() {
  const event = {}, notices = [], calls = [], timers = new Set();
  const overlay = {hidden:true, contains:() => true, addEventListener:(type, fn) => { event[type] = fn; },
    set innerHTML(value) { this.firstElementChild = value ? panel() : null; },
    querySelector(selector) { return this.firstElementChild.querySelector(selector); }};
  const document = {getElementById:() => overlay, addEventListener:overlay.addEventListener};
  const detail = {id:'007', title:'<山脊>', episodes:[1,3,4,5,8,13]};
  const state = {route:'detail', detail};
  const sample = {source:'A', sourceName:'<甲>', id:'007', title:detail.title, cover:'https://invalid.example/a.jpg'};
  let rows = ['done','running','failed','waiting','paused'].map((status,i) => ({...sample, status,
    episode:[1,3,4,5,22][i], key:'k'+i, bytes:32, total:i===1 ? 80 : 0, error:'<失败>', wifi:true}));
  rows.push({...sample, source:'B', key:'other', episode:8, status:'done', position:32000, duration:65000});
  const list = async () => ({items:rows, free:4096});
  const offline = {list, qualities:async () => [{height:720,bytes:1024},{height:1080,bytes:2048}],
    add:async (data, eps, wifi, height, step) => { calls.push(['add', data.id, Array.from(eps), wifi, height]); step(1, eps.length); },
    action:async (op, keys) => { calls.push([op, Array.from(keys)]); }, play:async item => { calls.push(['play', item.key]); }};
  const content = {querySelector:() => null, querySelectorAll:() => []};
  const w = vm.createContext({document, state, content, routeToken:5, console, HGOffline:offline, HG_SOURCE_KEY:'A',
    confirmOverlay:{hidden:true}, unlockOverlay:{hidden:true}, icon:n => `<i>${n}</i>`, detailEpisodes:() => detail.episodes,
    addEventListener:overlay.addEventListener, updateBackEnabled() {}, toast:text => notices.push(text), askConfirmation:async () => false,
    setTimeout(fn) { timers.add(fn); return fn; }, clearTimeout(fn) { timers.delete(fn); }});
  w.window = w;
  const app = read('app.js');
  vm.runInContext(app.slice(app.indexOf('const esc ='), app.indexOf('const icon =')), w);
  for (const file of ['app-library.js', 'app-render.js', 'app-downloads.js']) vm.runInContext(read(file), w, {filename:file});
  const ui = w.HGDownloads;
  const markup = () => overlay.firstElementChild.html;
  const tap = (action, value, entry = false) => event.click({target:{closest:selector => {
    if (entry) return {dataset:{download:action}};
    return selector === '[data-dl]' ? {dataset:{dl:action},value:String(value)} : null;
  }}});
  await ui.refresh();
  assert.equal(ui.lookup('007',1).key,'k0');
  assert.equal(ui.lookup('7',1),null);
  assert.equal(ui.lookup('007',8),null);
  assert.equal(ui.lookup('007',3),null);
  const choices = w.detailChoices(false, detail.episodes, {episode:1});
  assert.match(choices,/data-download="choose"/);
  assert.match(choices,/第 1 集，已下载/);
  assert.match(w.detailEpisodeButton(1,true),/episode-downloaded/);
  assert.equal(ui.back(),false);
  tap('choose',null,true); await tick();
  assert.match(markup(),/下载选集/);
  assert.match(markup(),/&lt;山脊&gt;/);
  assert.match(markup(),/value="1"[^>]*disabled/);
  assert.match(markup(),/value="4"[^>]*下载失败[^>]*disabled/);
  assert.doesNotMatch(markup(),/<select/);
  tap('pick',8); await tick();
  event.change({target:{tagName:'SELECT',value:'1080'}});
  assert.match(markup(),/预计占用 2 KB/);
  tap('all'); tap('wifi');
  assert.match(markup(),/已选 2 集/);
  assert.match(markup(),/大小未知/);
  assert.doesNotMatch(markup(),/预计占用/);
  await tap('add');
  assert.deepEqual(calls.shift(),['add','007',[8,13],false,1080]);
  assert.match(markup(),/我的下载/);
  assert.doesNotMatch(markup(),/invalid.example|<甲>/);
  const line = key => overlay.firstElementChild.rows.find(row => row.value === key).line.innerHTML;
  assert.match(line('k1'),/40%/);
  assert.match(line('k2'),/&lt;失败&gt;/);
  assert.match(line('k3'),/等待 Wi-Fi/);
  assert.doesNotMatch(line('k3'),/%/);
  assert.match(line('other'),/看到 00:32/);
  const first = overlay.firstElementChild.rows[0];
  rows[1].bytes = 40; await ui.refresh();
  assert.equal(overlay.firstElementChild.rows[0],first);
  assert.match(line('k1'),/50%/);
  await tap('pause'); await tap('row','k2'); await tap('row','other');
  assert.deepEqual(calls.splice(0),[['pause',['k1','k3']],['resume',['k2']],['play','other']]);
  rows[1].status = rows[3].status = 'paused'; await ui.refresh();
  assert.match(markup(),/全部继续/);
  await tap('resume'); assert.deepEqual(calls.shift(),['resume',['k1','k3','k4']]);
  tap('edit'); tap('row','k1');
  assert.match(markup(),/选中整部/);
  tap('series');
  assert.match(markup(),/删除所选（5）/);
  assert.doesNotMatch(markup(),/value="other"[^>]*aria-pressed="true"/);
  tap('edit'); tap('edit'); tap('row','k1'); tap('row','other'); await tap('delete');
  assert.equal(calls.length,0);
  w.askConfirmation = async () => true;
  await tap('delete'); assert.deepEqual(calls.shift(),['delete',['k1','other']]);
  tap('edit'); assert(ui.back()); assert.match(markup(),/我的下载/);
  assert(ui.back()); assert.match(markup(),/下载选集/);
  event.keydown({key:'Escape',preventDefault(){},stopImmediatePropagation(){}});
  assert.equal(ui.visible(),false); assert.equal(state.route,'detail'); assert.equal(w.routeToken,5);
  let late;
  offline.qualities = () => new Promise(resolve => { late = resolve; });
  tap('choose',null,true); await tick(); tap('pick',8); ui.back(); late([{height:999}]); await tick();
  assert(overlay.hidden);
  offline.qualities = async () => [{height:0, bytes:512}];
  offline.add = async () => {
    rows.push({...sample,key:'added',episode:8,status:'queued',bytes:0});
    throw new Error('1 集添加失败');
  };
  tap('choose',null,true); await tick(); tap('all');
  assert.doesNotMatch(markup(),/<select/);
  await tap('add'); await tick();
  assert.equal(notices.pop(),'1 集添加失败');
  assert.match(markup(),/已选 1 集/);
  assert.match(markup(),/value="8"[^>]*disabled/);
  assert.match(markup(),/预计占用 512 B/);
  assert(ui.back());
  w.HGSetup = {unconfigured:true}; state.route='library'; w.routeToken++; w.renderLibrary();
  assert.match(content.innerHTML,/data-download="open"/);
  assert.equal(ui.lookup('007',1),null);
  rows[1].status='running'; await tap('open',null,true);
  assert.match(markup(),/我的下载/); assert.equal(timers.size,1);
  document.hidden=true; event.visibilitychange(); assert.equal(timers.size,0);
  document.hidden=false; event.visibilitychange(); await tick(); assert.equal(timers.size,1);
  event.blur(); await ui.refresh(); assert.equal(timers.size,0);
  event.focus(); await tick(); assert.equal(timers.size,1);
  assert(ui.back()); assert.equal(timers.size,0);
  offline.list = () => new Promise(resolve => { late = resolve; });
  const stale = ui.open();
  offline.list = list; rows=[]; await ui.refresh();
  late({items:[sample],free:0}); await stale;
  assert.match(markup(),/点击「下载」添加剧集/);
  assert.equal(ui.back(),true);
  console.log('下载入口、跨源隔离、选集与容量、任务控制、批量确认、返回和隐藏页停刷检查通过');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
