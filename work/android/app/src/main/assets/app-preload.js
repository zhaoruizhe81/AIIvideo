'use strict';

// 停留 2.5 秒后只预取当前分类左右两页。两次请求间隔 400 毫秒，给点击让出 Spider 通道。
(() => {
  let scheduled = null;
  let warming = null;

  function categoryTarget() {
    const token = routeToken, source = window.HG_SOURCE_KEY, scope = window.HG_CACHE_SCOPE;
    const tab = state.tab, sub = subIndex(tab);
    const current = () => token === routeToken && source === window.HG_SOURCE_KEY && scope === window.HG_CACHE_SCOPE
      && state.route === 'category' && state.tab === tab && subIndex(tab) === sub;
    return { tab, sub, current };
  }

  function cancelCategoryWarmup() {
    if (scheduled) clearTimeout(scheduled.timer);
    scheduled = null;
    // 取消间隔定时器时也要唤醒等待方，让旧任务退出。已发出的请求由任务身份隔离。
    if (warming?.resume) {
      clearTimeout(warming.timer);
      warming.resume();
    }
    warming = null;
  }

  function scheduleCategoryWarmup() {
    if (warming && !warming.current()) cancelCategoryWarmup();
    if (scheduled) clearTimeout(scheduled.timer);
    const task = categoryTarget();
    scheduled = task;
    task.timer = setTimeout(() => {
      if (scheduled !== task) return;
      scheduled = null;
      if (task.current()) return runCategoryWarmup();
    }, 2500);
  }

  async function runCategoryWarmup() {
    if (warming?.current()) return;
    if (warming) cancelCategoryWarmup();
    const task = categoryTarget();
    const active = () => warming === task && task.current() && state.category && !document.hidden && !netCoolingDown();
    warming = task;
    try {
      if (!active()) return;
      const { tab, sub } = task;
      const ids = (siteUi().categoryIds || {})[tab] || [];
      let requested = false;
      for (const id of new Set([ids[sub + 1], ids[sub - 1]])) {
        if (id == null || id === ids[sub]) continue;
        const key = `category:${id}:1`;
        const cached = readCache(key);
        if (cached?.data && catalogCacheFresh(cached.at)) continue;
        if (requested) {
          await new Promise(resolve => {
            task.resume = resolve;
            task.timer = setTimeout(resolve, 400);
          });
          task.resume = null;
          if (!active()) return;
        }
        requested = true;
        const data = await api('category', { id, page: 1 }, undefined, 'background');
        if (!active() || !asArray(data?.items).length) return;
        writeCache(key, data);
      }
    } catch (error) {
      console.warn('[category] 预热停止');
    } finally {
      if (warming === task) warming = null;
    }
  }

  window.scheduleCategoryWarmup = scheduleCategoryWarmup;
  window.runCategoryWarmup = runCategoryWarmup;
  window.cancelCategoryWarmup = cancelCategoryWarmup;
})();
