// node check.js 仅回放本地数据。示例不可上线，测试不会下载脚本、封面或视频。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const config = require('./demo.json');
const source = fs.readFileSync(__dirname + '/demo.js', 'utf8');

const film = {
  code: '007-A', name: '潮间带', section: 'nature',
  poster: 'https://example.org/posters/tide.jpg'
};
const fixtures = {
  'https://example.org/api/films.json': [film],
  'https://example.org/api/films/007-A.json': {
    ...film,
    parts: [
      { number: 1, key: 'ebb', stream: null },
      { number: 3, key: 'flood', stream: 'https://example.org/media/flood.mp4' }
    ]
  }
};

async function call(cap, args = {}) {
  const sandbox = { __spiderSite: null };
  vm.runInNewContext(source, sandbox, { filename: 'demo.js' });
  const site = sandbox.__spiderSite;
  assert.equal(site.id, 'demo');
  assert.equal(config.web.spider, site.id);
  const ctx = {
    net({ url }) {
      assert.ok(site.hosts.includes(new URL(url).hostname));
      if (url === 'https://example.org/api/films/missing.json') {
        return { ok: false, error: 'HTTP 404' };
      }
      assert.ok(fixtures[url], '缺少离线响应 ' + url);
      return { ok: true, status: 200, body: JSON.stringify(fixtures[url]) };
    }
  };
  for (const key of config.web.spiderArgs) args[key] = config.web[key];
  const fn = site[cap];
  return JSON.parse(JSON.stringify(await fn(ctx, args)));
}

async function check() {
  const home = await call('home');
  const card = { id: '007-A', title: '潮间带', cover: film.poster };
  assert.deepEqual(home, { items: [card], page: 1, hasMore: false });
  assert.ok(config.cover.allowedHosts.includes(new URL(card.cover).hostname));
  assert.deepEqual(await call('category', { slug: 'nature', page: 1 }), home);
  assert.deepEqual((await call('category', { slug: 'other', page: 1 })).items, []);
  assert.deepEqual(await call('search', { keyword: '潮', page: 1 }), home);
  assert.deepEqual((await call('search', { keyword: '山', page: 1 })).items, []);
  assert.deepEqual(await call('search', { keyword: '潮', page: 2 }),
    { items: [], page: 2, hasMore: false });

  const { id } = home.items[0];
  await assert.rejects(call('detail', { ref: 'missing' }), /读取失败 .*HTTP 404/);
  const detail = await call('detail', { ref: id });
  assert.deepEqual(detail, { ...card, episodeCount: 2, episodes: [
    { no: 1, ref: 'ebb' }, { no: 3, ref: 'flood' }
  ] });
  const [first, third] = detail.episodes;
  const play = (ref, ep) => call('play', { ref, ep, line: 'default' });
  const ready = await play(id + ':' + third.ref, third.no);
  assert.deepEqual(ready, { url: 'https://example.org/media/flood.mp4', episodeNumber: 3 });
  assert.ok(config.http.hosts.includes(new URL(ready.url).hostname));
  assert.deepEqual(await play(id + ':ep3', 3), ready);
  assert.deepEqual(await play(id, 3), ready);
  assert.deepEqual(await play(id + ':' + first.ref, first.no),
    { reason: 'no-source', note: '这一集暂未开放播放' });
  assert.deepEqual(await play(id + ':ep2', 2),
    { reason: 'missing-episode', note: '没有这一集' });
  console.log('离线通过：首页、分类、搜索、详情、播放。第 1 集未开放，第 2 集缺失，第 3 集返回示例地址。');
}

check().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
