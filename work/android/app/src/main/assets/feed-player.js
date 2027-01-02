'use strict';

(function () {
  const SPEEDS = [0.75, 1, 1.25, 1.5, 2];
  const SPEED_KEY = 'hgpref:feedrate';
  const { episodeKey, episodeAlternates, recallEpisode, resolveEpisode, resetEpisodeUrls,
    urlForget, RESOLVE_TIMEOUT } = window.HGFeedEpisodes;

  // 与原生 eps/index 保持相同顺序。源可能跳号、倒序，甚至返回重复集号。
  function episodeNumbers(rows) {
    return Array.from(new Set(rows.map(row => Number(row?.number ?? row?.episode ?? row?.ep))
      .filter(n => Number.isInteger(n) && n > 0 && n <= 2147483647)));
  }

  function episodeTarget(episodes, episode, completed) {
    const index = episodes.indexOf(Number(episode));
    if (index < 0) return { episode: episodes[0], action: '播放' };
    if (!completed) return { episode: episodes[index], action: '续播' };
    if (index + 1 < episodes.length) return { episode: episodes[index + 1], action: '接着看' };
    return { episode: episodes[index], action: '重播' };
  }

  function createFeedPlayer(deps) {
    const { state, content, api, asArray, toast } = deps;
    const { begin, recall, close, cleanup, resume } = window.HGFeedSession.create(deps);

    function selectedRate() {
      try {
        const rate = Number(localStorage.getItem(SPEED_KEY));
        return SPEEDS.includes(rate) ? rate : 1;
      } catch (error) { return 1; }
    }

    async function resolveUrl(videoId, ep, onStep) {
      return window.HGOffline?.local(videoId, ep) || recallEpisode(episodeKey(videoId, ep)) || resolveEpisode(api, videoId, ep, onStep);
    }

    function showFailure(attempt, error, retry, backLabel, episode) {
      if (!attempt.alive()) return;
      // 服务端错误可能带完整请求、凭据和脚本信息，界面只显示本地文案。
      const message = String(error?.message || '');
      const status = /HTTP\s+(\d{3})\b/i.exec(message)?.[1];
      const reason = window.hgProxyHint?.(message) || (message === RESOLVE_TIMEOUT ? '播放地址解析超时，请重试或选择其他剧集。'
        : status === '404' || status === '410' ? '当前内容源的播放地址已失效。请稍后重试，或换个内容源。'
        : status === '429' ? '请求过于频繁，请稍后再试。'
        : /timeout|timed out|超时|UnknownHost|网络不可用|连接失败/i.test(message) ? '连接失败，请检查网络后重试。'
        : status?.startsWith('5') ? '播放服务暂时没有响应，请稍后重试。'
        : '未能打开视频，请重试或选择其他剧集。');
      const current = attempt.alive;
      content.innerHTML = `<section class="feed-boot play-failure" role="alert">
        <h2>${episode > 0 ? `第 ${Number(episode)} 集` : ''}暂时无法播放</h2><p>${reason}</p>
        <button type="button" data-play-retry>重新尝试</button>
        <button type="button" data-play-back>${backLabel}</button>
        ${deps.goSourceSettings ? '<button type="button" data-play-source>更换内容源</button>' : ''}</section>`;
      const again = content.querySelector?.('[data-play-retry]');
      const back = content.querySelector?.('[data-play-back]');
      const source = content.querySelector?.('[data-play-source]');
      if (again) again.onclick = () => { if (current() && !attempt.opening) retry(); };
      if (back) back.onclick = () => { if (current()) close(); };
      if (source) source.onclick = () => { if (current()) { close(); deps.goSourceSettings(); } };
    }

    async function openAt(attempt, id, episode, previewStart) {
      const { alive } = attempt;
      const fail = (error, target = episode) => {
        showFailure(attempt, error, () => { urlForget(id, target); open(id, target, previewStart); }, state.detail ? '返回选集' : '返回', target);
      };
      content.innerHTML = '<div class="feed-boot play-pending"><span role="status">正在准备播放…</span><button type="button" data-play-back>取消</button></div>';
      const cancel = content.querySelector?.('[data-play-back]');
      if (cancel) cancel.onclick = () => { if (alive()) close(); };
      const progress = content.querySelector?.('.play-pending span');
      const boot = text => {
        if (!alive() || !progress) return;
        const count = /(\d{1,3}\/\d{1,3})\b/.exec(String(text));
        if (count) progress.textContent = '正在尝试线路 ' + count[1];
      };

      let detail = (state.detail && String(state.detail.id) === id && asArray(state.detail.episodes).length)
        ? state.detail : null;
      if (!detail) {
        try { detail = await api('detail', { id }); }
        catch (error) { fail(error); return; }
      }
      if (!alive()) return;
      const episodes = episodeNumbers(asArray(detail.episodes));
      if (!episodes.length) { fail(); return; }

      let memory = await recall(id, episode);
      if (!alive()) return;
      const ep = episodeTarget(episodes, episode || memory?.ep, !episode && memory?.completed).episode;
      if (!episode && memory && memory.ep !== ep) {
        memory = await recall(id, ep);
        if (!alive()) return;
      }
      const index = episodes.indexOf(ep);
      const start = ep === 1 && episode === 1 && Number.isSafeInteger(previewStart) && previewStart > 0 ? previewStart
        : (memory && memory.ep === ep && !memory.completed && memory.position > 5000 && memory.position < memory.duration)
        ? Math.round(memory.position) : 0;

      let resolved;
      try { resolved = await resolveUrl(id, ep, boot); }
      catch (error) { fail(error, ep); return; }
      if (!alive()) return;
      const { url, alts, at } = resolved;

      if (!window.HG_PLAYER) { fail(null, ep); return; }
      // 备选线路：适配器排好序的 lines（第一条就是 url 本身，去掉）。
      // 内置播放器在 EncounteredError 时按这个列表换线重试 —— 这条兜底
      // 不依赖任何探测/缓存判断，是整条链路上唯一永远成立的机制。
      // 其他集由原生按需取回主地址和备选线路。
      const payload = {
        url,
        alts,
        at,
        eps: episodes,
        index,
        id,
        episode: ep,
        title: detail.title || '',
        cover: detail.cover || '',
        source: window.HG_SOURCE_KEY || '',
        start,
        ...playerPrefs()
      };
      try {
        const reply = await window.HG_PLAYER.command('native?payload=' + encodeURIComponent(JSON.stringify(payload)));
        if (!alive()) return;
        if (reply && reply.fallback) fail(null, ep);
      } catch (error) {
        fail(error, ep);
      }
    }

    async function open(videoId, episode, previewStart) {
      const id = videoId ?? state.detail?.id ?? state.sourceItem?.id;
      if (id == null) { toast('缺少剧集信息', true); return; }
      const attempt = begin(String(id));
      if (!attempt) return;
      try {
        await openAt(attempt, String(id), Number(episode) > 0 ? Number(episode) : 0, previewStart);
      } catch (error) {
        showFailure(attempt, error, () => open(id, episode, previewStart), '返回选集', episode);
      } finally { attempt.finish(); }
    }

    /**
     * 刷视频模式拉起：把一整个「feed 上下文」（跨视频条目序列）交给原生竖滑。
     *
     * 与 openAt 的区别：
     *   · openAt 是**一部剧内**竖滑切集（payload.eps = 该剧集号）。
     *   · 这里是**跨视频**竖滑（payload.feedList = 多部剧，每部只播第 1 集）。
     * 首条地址由原生通过 __hgNativeEpisode(id,1) 获取。续刷可复用 listToken，
     * 每次拉起都生成独立的 feedGeneration，隔离迟到的续页和详情回调。
     *
     * @param feedContext app-feed.js 的 buildFeedContext 产物（items/listToken/hasMore）
     * @param startIndex  用户点的是第几条（原生从这条起）
     */
    async function openFeedList(feedContext, startIndex) {
      if (!feedContext || !Array.isArray(feedContext.items) || !feedContext.items.length) {
        toast('没有可播放的内容', true);
        return;
      }
      if (!window.HG_PLAYER) { toast('这个版本没有带内置播放器', true); return; }
      const index = Math.max(0, Math.min(Math.trunc(Number(startIndex) || 0), feedContext.items.length - 1));
      const attempt = begin(String(feedContext.items[index].id), feedContext, index);
      if (!attempt) return;
      const retry = () => openFeedList(feedContext, index);
      try {
        content.innerHTML = '<div class="feed-boot">正在打开播放器…</div>';
        const payload = listPayload(feedContext, index);
        const reply = await window.HG_PLAYER.command('native?payload=' + encodeURIComponent(JSON.stringify(payload)));
        if (reply?.fallback) showFailure(attempt, null, retry, '返回');
      } catch (error) {
        showFailure(attempt, error, retry, '返回');
      } finally { attempt.finish(); }
    }

    function listPayload(feedContext, index) {
      const first = feedContext.items[index];
      return {
        feedList: feedContext.items.map(entry => ({
          id: entry.id, cover: entry.cover, title: entry.title, source: entry.source || '',
          episodeCount: Number(entry.episodeCount) || 0
        })),
        index,
        listToken: feedContext.listToken,
        feedGeneration: state.feedResources.generation,
        nextPage: feedContext.nextPage ?? null,
        start: Math.max(0, Number(feedContext.position) || 0),
        previewPaused: Boolean(feedContext.paused),
        hidden: Array.isArray(feedContext.hidden) ? feedContext.hidden : [],
        dataSaver: Boolean(window.HGFeedPrefs?.dataSaver()),
        hasMore: Boolean(feedContext.hasMore),
        // 起点条目的 id/集号：原生据此先把第 index 条播起来；没有 url 也行（现取）。
        id: first.id,
        episode: 1,
        title: first.title,
        cover: first.cover,
        source: window.HG_SOURCE_KEY || first.source || '',
        ...playerPrefs()
      };
    }

    function playerPrefs() {
      const prefs = window.HG_PLAYER?.prefs?.() || {};
      return {
        decode: prefs.decode === 'sw' ? 'sw' : 'auto',
        cache: Number(prefs.cache) || 1500,
        rate: selectedRate()
      };
    }

    return { open, openFeedList, close, cleanup, resume };
  }

  window.HGFeedPlayer = { create: createFeedPlayer, episodeKey, episodeAlternates, episodeNumbers, episodeTarget, recallEpisode, resolveEpisode, resetEpisodeUrls };
})();
