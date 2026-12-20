// node scripts/library-check.js [转译后的资源目录]
'use strict';
const assert = require('assert').strict;
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const root = path.resolve(process.argv[2] || path.join(__dirname, '../app/src/main/assets'));
const source = 'hgsrc:spider|test';
const items = [{id:'001', title:'甲', episode:2, position:6000, duration:30000}, {id:'1', title:'乙'}];

function page(tab, rows = items) {
  const state = {route:'library', libraryTab:tab, libraryQuery:'', libraryError:'',
    library:{source, sourceName:'<来源>', progress:items, likes:rows, bookmarks:rows}};
  const requests = [], backs = [], observed = [], frames = [];
  let click, onScroll, hydrations = 0;
  const scroll = {scrollTop:0, scrollHeight:3000, clientHeight:600,
    addEventListener(type, fn) { assert.equal(type, 'scroll'); assert(!onScroll); onScroll = fn; }};
  function group() {
    const list = {
      children:[],
      set innerHTML(html) { this.children = []; this.insertAdjacentHTML('beforeend', html); },
      removeChild(card) { this.children.splice(this.children.indexOf(card), 1); },
      insertAdjacentHTML(where, html) { assert.equal(where, 'beforeend'); this.insert(this.children.length, html); },
      insert(index, html) {
        for (const match of html.matchAll(/data-(history|open)-id="([^"]+)"[^>]*aria-label="([^"]*)"/g)) {
          const image = {};
          const dataset = {[match[1] + 'Id']:match[2]};
          if (match[1] === 'history') dataset.historyEpisode = '2';
          this.children.splice(index++, 0, {dataset, image, 'aria-label':match[3], writes:0,
            insertAdjacentHTML(where, added) { assert.equal(where, 'beforebegin'); list.insert(list.children.indexOf(this), added); },
            querySelector:s => s === 'img[data-cover]' ? image : {textContent:'甲'},
            getAttribute(name) { return this[name]; }, removeAttribute(name) { delete this[name]; },
            setAttribute(name, value) { this.writes++; this[name] = value; }});
        }
      }
    };
    const elements = {'.history-list, .library-bookmark-grid':list, '[data-lib="more"]':{dataset:{lib:'more'}}};
    return {querySelector:s => elements[s] || (elements[s] = {}), list};
  }
  const content = {
    set innerHTML(html) {
      this.html = html;
      const controls = {};
      for (const m of html.matchAll(/data-group="([^"]+)"/g)) controls[`[data-group="${m[1]}"]`] = group();
      this.firstElementChild = {classList:{toggle() {}}, querySelector:s => controls[s] || (controls[s] = {})};
    },
    querySelectorAll:() => cards().filter(card => card.dataset.libId != null),
    querySelector(selector) { return this.firstElementChild.querySelector(selector); }
  };
  const section = (name = state.libraryTab) => content.querySelector(`[data-group="${name}"]`);
  const cards = name => section(name).list.children;
  const w = vm.createContext({state, content, scroll, requestAnimationFrame:fn => frames.push(fn),
    routeToken:1, HG_SOURCE_KEY:source, cover:{hydrate() { hydrations++; }, observe(image) { observed.push(image); }},
    asArray:x => x || [], esc:x => String(x).replace(/</g, '&lt;').replace(/>/g, '&gt;'), icon:() => '',
    itemCard:item => `<button data-open-id="${item.id}" aria-label="查看${item.title}"></button>`, toast() {},
    addEventListener(type, fn, capture) { if (type === 'click' && capture) click = fn; },
    updateBackEnabled() { backs.push(w.libraryManaging()); },
    async askConfirmation(title, message, action, destructive) { assert.equal(destructive, true); return true; },
    async api(action, args) {
      if (action === 'library') throw new Error('重读失败');
      assert.equal(action, 'library-delete');
      requests.push(JSON.parse(JSON.stringify(args)));
      return args.ids.length;
    }
  });
  w.window = w;
  for (const file of ['app-bookmarks.js', 'app-library.js']) {
    vm.runInContext(fs.readFileSync(path.join(root, file), 'utf8'), w, {filename:file});
  }
  vm.runInContext(`bookmark.entries.set('001', {on:true}); like.entries.set('001', {on:true})`, w);
  function tap(action) {
    const button = typeof action === 'number' ? cards()[action] : typeof action === 'string' ? {dataset:{lib:action}} : action;
    let stopped = false;
    const done = click({target:{closest:() => button}, preventDefault() {}, stopImmediatePropagation() { stopped = true; }});
    assert.ok(stopped, '应拦截管理点击');
    return done;
  }
  w.renderLibrary();
  assert.match(content.html, /&lt;来源&gt;/);
  const first = cards()[0];
  tap('edit');
  assert.equal(w.libraryManaging(), true);
  assert.equal(cards()[0], first);
  assert.equal(first.dataset.libId, '001');
  assert.equal(first.dataset.openId || first.dataset.historyId, undefined);
  return {state, w, tap, requests, backs, content, cards, section, observed, hydrations:() => hydrations,
    nearEnd() { scroll.scrollTop = 2300; onScroll(); onScroll(); assert.equal(frames.length, 1); frames.shift()(); }};
}

async function check() {
  for (const [tab, kind] of [['history','progress'], ['likes','likes'], ['bookmarks','bookmarks']]) {
    const {state, w, tap, requests, backs, content} = page(tab);
    tap(0);
    if (tab === 'history') tap('all');
    await tap('delete');
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(requests, [{source, kind, ids:tab === 'history' ? ['001','1'] : ['001']}]);
    assert.deepEqual(backs, [true,false]);
    assert.equal(state.library[kind].length, tab === 'history' ? 0 : 1);
    assert.equal(vm.runInContext(`markState(bookmark,'001')`, w), tab !== 'bookmarks');
    assert.equal(vm.runInContext(`markState(like,'001')`, w), tab !== 'likes');
    assert.match(content.querySelector('.library-status').innerHTML, /重读失败/);
    assert.equal(content.querySelector('.library-edit').innerHTML, '');
  }
  for (const change of [p => { p.w.HG_SOURCE_KEY = 'other'; }, p => { p.state.libraryError = '错误'; },
    p => { p.state.libraryTab = 'likes'; p.w.renderLibrary(); }, p => { p.w.exitLibraryManagement(); }]) {
    const p = page('history');
    p.tap(0);
    const pending = p.tap('delete');
    change(p);
    await pending;
    p.w.renderLibrary();
    assert.equal(p.requests.length, 0);
    assert.equal(p.w.exitLibraryManagement(), false);
  }
  const rows = items.concat(Array.from({length:97}, (_, i) => ({id:'k'+i, title:'片名'+i})));
  {
    const {w, state, cards} = page('history');
    const [first, second] = cards();
    state.route = 'detail';
    w.exitLibraryManagement();
    state.route = 'library';
    w.routeToken++;
    w.renderLibrary();
    assert.equal(first.dataset.historyId, '001');
    assert.equal(first.dataset.libId, undefined);
    assert.match(first['aria-label'], /第 2 集/);
    state.library.progress = [{...items[0], position:12000}, items[1]];
    w.renderLibrary();
    assert.notEqual(cards()[0], first);
    assert.equal(cards()[1], second);
  }
  {
    const {w, state, tap, cards, content, observed, nearEnd, hydrations, requests} = page('likes', rows);
    const first = cards()[0], other = cards()[1], writes = other.writes;
    const size = cards().length;
    assert(size > 1 && size < rows.length / 2);
    tap(0);
    assert.equal(other.writes, writes);
    tap('all');
    assert.equal(content.querySelector('[data-lib="all"]').textContent, '取消全选');
    nearEnd();
    assert.equal(cards().length, size * 2);
    assert.equal(observed.length, size);
    assert.equal(cards()[size]['aria-pressed'], 'true');
    assert.equal(cards()[size].dataset.openId, undefined);
    w.exitLibraryManagement();
    assert.equal(first.dataset.openId, '001');
    assert.equal(first['aria-label'], '查看甲');
    assert.equal(first['aria-pressed'], undefined);
    const cached = content.firstElementChild;
    w.routeToken++;
    state.libraryLoading = true;
    w.renderLibrary();
    assert.equal(content.querySelector('.library-edit').innerHTML, '');
    state.libraryLoading = false;
    state.library = JSON.parse(JSON.stringify(state.library));
    w.renderLibrary();
    assert.match(content.querySelector('.library-edit').innerHTML, /管理/);
    assert.equal(content.firstElementChild, cached);
    assert.equal(cards()[0], first);
    assert.equal(cards()[0].image, first.image);
    assert.equal(hydrations(), 2);
    content.firstElementChild = null;
    w.renderLibrary();
    assert.equal(cards().length, size * 2);
    tap('edit'); tap('all'); await tap('delete');
    assert.deepEqual(requests[0].ids, rows.map(row => row.id));
  }
  {
    const {w, state, cards, section, tap} = page('bookmarks', rows);
    state.libraryQuery = ' 片名 ';
    w.renderLibrary();
    assert(!w.libraryManaging());
    assert.equal(cards('history').length, 0);
    assert.match(section('likes').querySelector('h2').textContent, /97/);
    const size = cards('likes').length;
    const more = section('bookmarks').querySelector('[data-lib="more"]');
    for (let i = 0; i < 10 && !more.hidden; i++) tap(more);
    assert.equal(cards().length, 97);
    assert.equal(cards('likes').length, size);
    assert(more.hidden);
    state.libraryQuery = '片名96'; w.renderLibrary();
    assert.equal(cards()[0].dataset.openId, 'k96');
  }
  console.log('通过 媒体库管理、删除、切源、长列表分批与全选、搜索分组、读取与返回复用');
}
check().catch(error => { console.error(error); process.exitCode = 1; });
