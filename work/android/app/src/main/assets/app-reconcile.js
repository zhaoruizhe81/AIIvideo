'use strict';

// 首页和分类页可能为同一编号创建不同的卡片。按编号保存详情字段，每批卡片都能复用。
(() => {
  const TTL_MS = 7 * 24 * 3600 * 1000;
  const LIMIT = 400;
  const unsupported = new Set();
  let current = null;

  function loadStore() {
    const source = window.HG_SOURCE_KEY, scope = window.HG_CACHE_SCOPE, spider = spiderIdOf();
    if (current && current.source === source && current.scope === scope && current.spider === spider) return current;
    const key = 'hgreconcile:' + (spider || 'default') + ':' + cacheScope();
    const fixes = new Map();
    current = { source, scope, spider, key, fixes, restBroken: false };
    try {
      const raw = localStorage.getItem(key);
      if (!raw) return current;
      const box = JSON.parse(raw);
      if (!box?.savedAt || Date.now() - box.savedAt > TTL_MS) {
        localStorage.removeItem(key);
        return current;
      }
      // 沿用旧键。旧版没有 source，新版额外区分同一配置地址换过的源。
      if (box.source !== undefined && box.source !== source) return current;
      Object.keys(box.items || {}).forEach(id => {
        const fix = box.items[id];
        if (fix && (fix.title || fix.cover)) fixes.set(id, fix);
      });
    } catch (error) {
      console.warn('[reconcile] 校正缓存读取失败');
    }
    return current;
  }

  function saveStore(store) {
    try {
      const items = Object.create(null);
      [...store.fixes].slice(-LIMIT).forEach(([id, fix]) => { items[id] = fix; });
      localStorage.setItem(store.key, JSON.stringify({ source: store.source, savedAt: Date.now(), items }));
    } catch (error) {
      console.warn('[reconcile] 校正缓存写入失败，保留内存结果');
    }
  }

  function applyFixes(list, fixes) {
    let changed = false;
    for (const item of list) {
      const fix = fixes.get(String(item.id));
      if (!fix) continue;
      if (fix.title && fix.title !== item.title) { item.title = fix.title; changed = true; }
      if (fix.cover && fix.cover !== item.cover) { item.cover = fix.cover; changed = true; }
      if (fix.badge && !item.episodeLabel) { item.episodeLabel = fix.badge; changed = true; }
    }
    return changed;
  }

  // 探测和批量校正共用后台预算。只有明确缺少能力才记住，超时留给下一轮重试。
  async function requestFixes(store, ids, active) {
    const deadline = performance.now() + 2500;
    const { spider } = store;
    if (spider) {
      const key = JSON.stringify([store.source, store.key]);
      if (unsupported.has(key)) return;
      try {
        const info = await spiderMetaOf(spider, deadline, 'background');
        if (!active() || netCoolingDown() || document.hidden) return;
        if (info.caps.length && !info.caps.includes('reconcile')) return;
        const timeoutMs = remainingBudget(deadline);
        const payload = await bridgeCall('spider', {
          op: 'call', id: spider, cap: 'reconcile', args: { ids }, timeoutMs, priority: 'background'
        }, timeoutMs);
        return payload?.items;
      } catch (error) {
        const why = String(error?.message || error);
        if (active() && why.includes('没有实现')) unsupported.add(key);
        console.log('[reconcile] ' + spider + ' 本轮没校正：' + why);
        return;
      }
    }

    if (store.restBroken) return;
    try {
      const timeoutMs = remainingBudget(deadline);
      const id = '/api/reconcile?ids=' + encodeURIComponent(ids.join(','));
      const reply = await bridgeCall('detail', { id, timeoutMs, priority: 'background' }, timeoutMs);
      const result = typeof reply === 'string' ? JSON.parse(reply) : reply;
      return (result?.data || result)?.items;
    } catch (error) {
      // 只配置绝对路径、缺少 origin 的源拼不出校正地址，当前源内停止重试。
      const why = String(error?.message || error);
      if (active() && (why.includes('no scheme was found') || why.includes('Expected URL scheme'))) {
        store.restBroken = true;
      }
      console.warn('[reconcile] REST 本轮校正失败');
    }
  }

  window.reconcileCards = async function (items, onPatched) {
    const list = asArray(items).filter(item => item && item.id);
    if (!list.length) return;
    const store = loadStore(), token = routeToken;
    const active = () => current === store && token === routeToken && store.source === window.HG_SOURCE_KEY
      && store.scope === window.HG_CACHE_SCOPE && store.spider === spiderIdOf();
    if (applyFixes(list, store.fixes) && typeof onPatched === 'function') onPatched();

    const missing = [...new Set(list.map(item => item.id))].filter(id => !store.fixes.has(String(id))).slice(0, 30);
    if (!missing.length || !active() || netCoolingDown() || document.hidden) return;
    const fixed = asArray(await requestFixes(store, missing, active));
    if (!active() || !fixed.length) return;
    for (const entry of fixed) {
      if (entry && entry.id) store.fixes.set(String(entry.id), entry);
    }
    saveStore(store);
    applyFixes(list, store.fixes);
    if (typeof onPatched === 'function') onPatched();
  };
})();
