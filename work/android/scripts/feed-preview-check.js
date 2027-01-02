'use strict';

// 跨作品入口、原生回调与重建共用实际脚本。只替换页面节点和宿主命令。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const dir = process.argv[2] || path.join(__dirname, '../app/src/main/assets');
const data = new Map(), played = [], pending = [];
const state = {};
const w = vm.createContext({ state, console, HG_SOURCE_KEY: 'demo', asArray: a => a,
  localStorage: { getItem: k => data.get(k), setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k) },
  api: () => new Promise(resolve => pending.push(resolve)),
  goDetail(id) { state.route = 'detail'; state.detail = {id}; },
  toast(message) { throw Error(message); }
});
w.window = w;
for (const name of ['app-feed','app-feed-prefs','app-route','feed-episodes','feed-session','feed-player','app-playback']) {
  vm.runInContext(fs.readFileSync(path.join(dir, name + '.js'), 'utf8'), w, {filename: name});
}
w.captureScreen = () => ({route: state.route, scrollTop: 712});
w.restoreScreen = snapshot => { assert.equal(snapshot.scrollTop, 712); state.route = snapshot.route; };
w.HG_PLAYER.command = async cmd => { played.push(JSON.parse(decodeURIComponent(cmd.split('payload=')[1]))); };
w.feedPlayer = w.HGFeedPlayer.create({...w, content: {}});
const item = id => ({id, title: '作品' + id, episodeCount: 8});
const snapshotKey = 'hgfeed:returnContext';

async function check() {
  const items = ['001','1','abc-002','003','1'].map(item).concat({id:'004'});
  for (const kind of ['home','search','category','listing']) {
    state.route = kind;
    state[kind] = {items, featured: items};
    for (const id of ['001','1','abc-002','003']) {
      w.openFeedFrom(kind, id);
      const payload = played.at(-1);
      assert.equal(payload.feedList[payload.index].id, id);
      assert.deepEqual(payload.feedList.map(row => row.id), ['001','1','abc-002','003']);
      assert.equal(payload.feedList[0].episodeCount, 8);
      w.feedPlayer.close();
      assert.equal(state.route, kind);
    }
    const before = played.length;
    w.openFeedFrom(kind, '004');
    assert.equal(state.detail.id, '004');
    assert.equal(played.length, before);
  }

  const cards = Array.from({length:500}, (_, i) => ({...item('card-' + i), cover: 'cover-' + i}));
  for (let page = 1; page <= 25; page++) w.HGFeed.notePage(cards.slice(page * 20 - 20, page * 20), page);
  state.route = 'listing';
  state.listing = {items:cards, nextPage:26, kind:'newest'};
  w.openFeedFrom('listing','card-215');
  const generation = played.at(-1).feedGeneration;
  assert.equal(w.__hgFeedHidden('stale', ['card-208']), false);
  assert.equal(w.__hgFeedHidden(generation, ['card-208']), true);
  for (const row of cards) w.__hgFeedCoverData(row.id);
  pending.forEach(done => done('data:image/png;base64,AA=='));
  await new Promise(setImmediate);
  assert.equal(state.feedResources.covers.size, 12);
  assert.equal(w.__hgFeedCoverReady('card-0'), false);
  assert.equal(w.__hgFeedCoverReady('card-499'), true);
  assert.equal(w.hgFeedOpenDetail('other',1,200), false);
  assert.equal(w.hgFeedOpenDetail('card-215',1,12345,true,'expired'), false);
  assert.equal(w.hgFeedOpenDetail('card-215',1,12345,true,generation), true);
  const disk = data.get(snapshotKey);
  const saved = w.takeFeedReturnContext();
  assert.equal(saved.items.length, 500);
  assert.equal(w.resumeFeedFromSaved(saved), true);
  const restored = played.at(-1);
  assert.notEqual(restored.feedGeneration, generation);
  assert.equal(restored.id, 'card-215');
  assert.equal(restored.start, 12345);
  assert.equal(restored.previewPaused, true);
  assert.deepEqual(restored.hidden, ['card-208']);
  w.feedPlayer.close();
  assert.equal(state.route, 'listing');

  data.set(snapshotKey, disk);
  const slice = w.takeFeedReturnContext();
  assert.equal(slice.items.length, 32);
  assert.equal(slice.nextPage, 12);
  assert.equal(slice.replayAfter, 'card-238');
  assert.equal(w.resumeFeedFromSaved(slice), true);
  assert.equal(w.hgFeedOpenDetail('card-215',1,13579), true);
  assert.equal(JSON.parse(data.get(snapshotKey)).replayAfter, slice.replayAfter);
  const ctx = w.takeFeedReturnContext();
  const more = w.HGFeed.appendFeedItems(ctx, cards.slice(220,240),13);
  assert.deepEqual(Array.from(more, x => x.id), ['card-239']);
  assert.equal(ctx.replayAfter, undefined);
  for (const wrong of [{source:'other'}, {at: Date.now()-1800001}, {id:'card-99'}, {feedIndex:0}]) {
    data.set(snapshotKey, JSON.stringify({...slice,...wrong}));
    assert.equal(w.takeFeedReturnContext(), null);
  }
  assert.equal(w.HGFeedPrefs.save('demo', {dataSaver:true}), true);
  w.openFeedFrom('listing','card-0');
  for (const row of cards.slice(0,20)) w.__hgFeedCoverData(row.id);
  assert.equal(state.feedResources.covers.size, 3);
  assert.equal(played.at(-1).dataSaver, true);
  console.log('跨作品入口、500 条封面缓存、隐藏、详情续刷、快照截断回补与隔离通过');
}
check().catch(error => { console.error(error); process.exitCode = 1; });
