'use strict';

(function () {
  let generation = 0;
  function create({ state, bridgeCall, playerCommand, renderDetail, goHome, updateBackEnabled }) {
    let active = null;
    let brightnessRead = null;

    function primeBrightness() {
      if (!playerCommand || brightnessRead) return;
      const read = playerCommand('brightness');
      brightnessRead = read;
      read.then(result => {
        if (brightnessRead === read && !(Number(result?.value) >= 0)) brightnessRead = null;
      }).catch(() => { if (brightnessRead === read) brightnessRead = null; });
    }

    function cleanup() {
      active = null;
      const context = state.feedContext;
      if (context && window.__hgNativeFeedQueue) delete window.__hgNativeFeedQueue[context.listToken];
      // 详情返回使用单独的 feedReturnId 和 feedReturnContext，不能随会话一起清掉。
      state.feedListMode = false;
      state.feedContext = null;
      state.feedResources = null;
      state.feedIndex = 0;
    }

    function begin(id, context = null, index = 0) {
      if (active?.opening) return null;
      cleanup();
      const attempt = {
        opening: true,
        alive: () => active === attempt && state.route === 'feed',
        finish: () => { attempt.opening = false; }
      };
      active = attempt;
      state.route = 'feed';
      state.feedReturnId = id;
      state.feedContext = context;
      state.feedListMode = Boolean(context);
      state.feedIndex = index;
      // 续刷可复用 listToken，每次打开独享续页请求和头像缓存。
      if (context) {
        state.feedResources = { generation: String(++generation), loading: false, covers: new Map() };
        for (const warm of [window.__hgFeedWarmLikes, window.__hgFeedWarmBookmarks, window.__hgFeedWarmCovers]) {
          try { warm?.(context.items, index); }
          catch (error) { console.warn('[feed] 预热失败', error); }
        }
      }
      primeBrightness();
      return attempt;
    }

    function close() {
      const context = state.feedContext;
      cleanup();
      brightnessRead = null;
      playerCommand?.('brightness?value=-1').catch(() => {});
      if (state.route !== 'feed') return false;
      if (context) {
        if (context.origin && window.restoreScreen) window.restoreScreen(context.origin);
        else goHome();
        return true;
      }
      state.route = 'detail';
      if (state.detail) {
        if (!window.restorePlayerDetail?.(state.feedReturnId)) renderDetail();
      } else goHome();
      updateBackEnabled();
      return true;
    }

    async function recall(id, episode) {
      try {
        const entry = episode > 0
          ? await bridgeCall('get-progress', { id, episode })
          : await bridgeCall('get-latest-progress', { id });
        if (!entry) return null;
        return { ep: Number(entry.episode), completed: entry.completed, position: Number(entry.position), duration: Number(entry.duration) };
      } catch (error) {
        console.warn('[feed] 读取本地进度失败');
        return null;
      }
    }

    // hgResume 会立即清理页面。按原生实际退出的集号写回，详情页等这个 Promise 完成再读。
    async function checkNativeReturn() {
      if (!window.HG_PLAYER) return;
      let result = null;
      try { result = await window.HG_PLAYER.last(); } catch (error) { return; }
      const session = result && result.session;
      if (!session || !session.id || session.mode === 'feedList') return;
      const id = String(session.id);
      const ep = Number(session.episode) || 1;
      if (session.mode === 'single' && session.error && (!session.source || session.source === window.HG_SOURCE_KEY)) {
        window.HGFeedEpisodes.urlForget(id, ep);
      }
      if (!bridgeCall || !(Number(session.duration) > 0)) return;
      const payload = {
        id, episode: ep, completed: Boolean(session.finished || session.completed),
        position: Math.max(0, Math.round(Number(session.position) || 0)),
        duration: Math.round(Number(session.duration)),
        title: session.title || '', cover: session.cover || '', source: session.source || ''
      };
      await bridgeCall('progress', { id: 'set?payload=' + encodeURIComponent(JSON.stringify(payload)) })
        .catch(error => console.warn('[feed] 写回进度失败', error));
    }

    return { begin, recall, cleanup, close, resume: checkNativeReturn };
  }

  window.HGFeedSession = { create };
})();
