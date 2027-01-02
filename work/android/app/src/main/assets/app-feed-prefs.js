'use strict';

// 只保存当前源的三个选项。排序直接使用首页已读取的本机片单，不另存观看或标记记录。
(function () {
  const prefix = 'hgpref:feed:';
  const sourceKey = () => window.HGSetup?.unconfigured ? '' : (window.HG_SOURCE_KEY || '');
  const idOf = item => String(item?.id ?? '').trim();
  let filter;

  function options(value) {
    return {
      dataSaver: value?.dataSaver === true,
      homeSort: value?.homeSort === true,
      keywords: typeof value?.keywords === 'string' ? value.keywords.slice(0, 256) : ''
    };
  }

  function read() {
    const source = sourceKey();
    let saved;
    if (source) {
      try { saved = JSON.parse(localStorage.getItem(prefix + source) || '{}'); }
      catch (error) { console.log('[feed] 读取刷视频偏好失败'); }
    }
    return {source, ...options(saved)};
  }

  function save(source, patch) {
    if (!source || source !== sourceKey()) return false;
    try {
      localStorage.setItem(prefix + source, JSON.stringify(options({...read(), ...patch})));
      filter = null;
      return true;
    } catch (error) {
      console.log('[feed] 保存刷视频偏好失败');
      return false;
    }
  }

  // 续页逐项调用 allow，避免每部都同步读存储、重新拆词。
  function titleFilter(prefs) {
    const words = prefs.keywords.toLowerCase().split(/[,，、;；\r\n]/).map(word => word.trim()).filter(Boolean);
    return {
      source: prefs.source,
      allow(item) {
        if (!words.length || (item?.source && item.source !== prefs.source)) return true;
        const title = String(item?.title || '').toLowerCase();
        return !words.some(word => title.includes(word));
      }
    };
  }

  function allow(item) {
    if (filter?.source !== sourceKey()) filter = titleFilter(read());
    return filter.allow(item);
  }

  function sortHome(items, source) {
    const library = typeof state === 'undefined' ? null : state.library;
    if (!source || library?.source !== source) return;
    const ids = rows => new Set((Array.isArray(rows) ? rows : [])
      .filter(row => !row?.source || row.source === source).map(idOf));
    const watched = ids(library.progress), likes = ids(library.likes), bookmarks = ids(library.bookmarks);
    const ranked = items.map((item, index) => {
      const id = idOf(item);
      return {item, index, seen: watched.has(id), marks: Number(likes.has(id)) + Number(bookmarks.has(id))};
    });
    // 旧 WebView 的 sort 不保证稳定，同档按源原序排列。
    ranked.sort((a, b) => a.seen - b.seen || b.marks - a.marks || a.index - b.index);
    ranked.forEach((row, index) => { items[index] = row.item; });
  }

  function prepare(context, targetId) {
    const items = context?.items;
    if (!Array.isArray(items)) return context;
    const prefs = read();
    const target = String(targetId ?? '').trim();
    filter = titleFilter(prefs);
    const seen = new Set();
    let count = 0;
    for (const item of items) {
      const id = idOf(item);
      if (!id || seen.has(id) || (id !== target && !filter.allow(item))) continue;
      seen.add(id);
      items[count++] = item;
    }
    items.length = count;
    if (context.kind === 'home' && prefs.homeSort && items.every(item => !item.source || item.source === prefs.source)) {
      sortHome(items, prefs.source);
    }
    return context;
  }

  window.HGFeedPrefs = {read, save, prepare, allow, dataSaver: () => read().dataSaver};
})();
