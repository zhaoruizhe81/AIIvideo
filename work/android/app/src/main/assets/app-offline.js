'use strict';

window.HGOffline = (() => {
  const list = () => bridgeCall('offline-list');
  const sameSource = source => source && source === window.HG_SOURCE_KEY && !window.HGSetup?.unconfigured;
  const switched = '内容源已切换，请重新选择剧集';

  function local(id, ep) {
    const item = window.HGDownloads?.lookup(id, ep);
    return item && sameSource(item.source) ? { url: 'offline:' + item.key, alts: [], at: Date.now() } : null;
  }

  // 清晰度探测与入队复用同一次解析。失败重试时强制刷新临时地址。
  async function resolve(source, id, episode, retry) {
    if (!sameSource(source)) throw new Error(switched);
    const player = window.HGFeedPlayer;
    if (retry) window.HGFeedEpisodes.urlForget(id, episode);
    const row = player.recallEpisode(player.episodeKey(id, episode)) || await player.resolveEpisode(api, id, episode);
    if (!sameSource(source)) throw new Error(switched);
    return row.url;
  }

  async function qualities(detail, episode, wifi = true) {
    const source = window.HG_SOURCE_KEY;
    try {
      const url = await resolve(source, String(detail.id), episode);
      const options = await bridgeCall('offline-qualities', {source, url, wifi});
      return sameSource(source) ? options : [];
    } catch (error) { return []; }
  }

  async function enqueue(source, detail, episode, wifi, height, retry) {
    const id = String(detail.id);
    const url = await resolve(source, id, episode, retry);
    return bridgeCall('offline-add', {source, id, title:detail.title || '', episode, wifi, height, url});
  }

  async function add(detail, episodes, wifi, height, onStep) {
    const source = window.HG_SOURCE_KEY;
    let failed = 0;
    for (let i = 0; i < episodes.length; i++) {
      try { await enqueue(source, detail, episodes[i], wifi, height, false); }
      catch (error) {
        if (!sameSource(source)) throw new Error(switched);
        if (error.message === '手机存储空间不足') throw new Error(error.message);
        failed++;
      }
      onStep?.(i + 1, episodes.length);
    }
    if (failed) throw new Error(`${failed} 集添加失败，请检查网络或内容源后重试`);
  }

  async function action(op, keys) {
    if (op === 'resume') {
      const {items} = await list();
      const remaining = new Set(keys);
      for (const item of items) {
        if (!remaining.has(item.key) || item.status !== 'failed' || !sameSource(item.source)) continue;
        try { await enqueue(item.source, item, item.episode, item.wifi, item.height, true); }
        catch (error) { throw new Error('重新获取下载地址失败，请检查内容源和网络'); }
        remaining.delete(item.key);
      }
      keys = Array.from(remaining);
    }
    if (keys.length) await bridgeCall('offline-action', {op, keys});
  }

  async function play(item) {
    if (item.status !== 'done') throw new Error('请等待下载完成');
    const {decode, cache} = window.HG_PLAYER.prefs();
    let rate = 1;
    try { rate = Number(localStorage.getItem('hgpref:feedrate')) || 1; } catch (error) {}
    const payload = {url:'offline:' + item.key, id:item.id, title:item.title, episode:item.episode,
      source:item.source, cover:'', start:!item.completed && item.position < item.duration ? item.position : 0,
      decode, cache, rate};
    const reply = await window.HG_PLAYER.command('native?payload=' + encodeURIComponent(JSON.stringify(payload)));
    if (reply?.fallback) throw new Error('本地视频打开失败，请检查下载文件');
  }

  return {list, local, add, action, play, qualities};
})();
