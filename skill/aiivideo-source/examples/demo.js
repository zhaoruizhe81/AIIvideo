// 仅供离线教学，不可上线。接口和媒体均为虚构地址，运行 node check.js 查看结果。
__spiderSite = {
  id: 'demo',
  name: '潮汐观察站（离线教学）',
  version: 1,
  requires: '>=1',
  hosts: ['example.org'],

  home(ctx, args) {
    return list(ctx, args, () => true);
  },

  category(ctx, args) {
    return list(ctx, args, film => film.section === args.slug);
  },

  search(ctx, args) {
    return list(ctx, args, film => film.name.includes(args.keyword));
  },

  async detail(ctx, args) {
    const film = await loadFilm(ctx, args.api, args.ref);
    const episodes = film.parts.map(part => ({ no: part.number, ref: part.key }));
    return Object.assign(card(film), { episodes, episodeCount: episodes.length });
  },

  async play(ctx, args) {
    // 每次调用都重新取详情。选集传 id:key，深链可能只传 id 或 id:epN。
    const ref = String(args.ref);
    const cut = ref.lastIndexOf(':');
    const id = cut < 0 ? ref : ref.slice(0, cut);
    const key = cut < 0 ? '' : ref.slice(cut + 1);
    const film = await loadFilm(ctx, args.api, id);
    const no = /^ep\d+$/.test(key) ? Number(key.slice(2)) : Number(args.ep) || 1;
    const part = film.parts.find(p => p.number === no);
    if (!part || (key && key !== part.key && key !== 'ep' + no)) {
      return { reason: 'missing-episode', note: '没有这一集' };
    }
    if (!/^https:\/\/example\.org\/media\/\S+$/.test(part.stream)) {
      return { reason: 'no-source', note: '这一集暂未开放播放' };
    }
    return { url: part.stream, episodeNumber: part.number };
  }
};

async function readJson(ctx, url) {
  const response = await ctx.net({ url });
  if (!response.ok || response.status !== 200 || !response.body) {
    throw new Error('读取失败 ' + url + ' ' + (response.error || '响应异常'));
  }
  return JSON.parse(response.body);
}

function card(film) {
  return { id: String(film.code), title: film.name, cover: film.poster };
}

// 虚构接口只返回一页完整目录，分类与搜索在本地筛选。
async function list(ctx, args, match) {
  const page = Number(args.page) || 1;
  if (page > 1) return { items: [], page, hasMore: false };
  const films = await readJson(ctx, args.api + '/films.json');
  return { items: films.filter(match).map(card), page, hasMore: false };
}

function loadFilm(ctx, api, id) {
  return readJson(ctx, api + '/films/' + encodeURIComponent(id) + '.json');
}
