/*
 * AIIvideo —— 封面模块
 *
 * 从 app.js 抽出来的一整块封面职责：URL 归一 → 拉取解密 → 解码上屏 → 失败重试 → 主色提取。
 * 独立成文件是因为这四件事互相咬得很紧（都围着 <img data-cover> 转），
 * 而对外只依赖 api / content / scroll 三样。
 *
 * 用法（app.html 里 hot 顺序：本文件排在 app.js 之前）：
 *   const cover = window.HGCover.create({ api, content, scroll });
 *
 * ── 为什么封面要绕一圈 ─────────────────────────────────────────────────
 * 站点返回的封面地址指向的是**密文图**，不是能直接塞 <img src> 的 URL：
 *   Java 的 SiteRepository.coverData() 抓到图 → AES/CBC/NoPadding 解密
 *   → repairCoverHeader() 修复 JPEG 头（加密时把 'J' 0x4A 异或成了 'D' 0x44）
 *   → 以 data:image/jpeg;base64 回传。
 * 所以这里拿到的 `data` 是 data URL，不是 http 地址。直接把原始地址丢给
 * <img src> 会渲染出一片花屏噪声。
 */
(() => {
  'use strict';

  // 封面 CDN 从 site-web.js 读，不再硬编码在这儿。
  //
  // 这个值原来在代码里写死，同时 site-default.json 的 cover.allowedHosts 里也有一份
  // —— Java 的 SiteProfile.coverUrl() 会拿那份逐个比对 host，不在列表里直接拒收。
  // 两边必须一致，而只改一边的后果是：JS 拼出一个 Java 拒收的地址，封面静默全挂
  // （降级成占位字、不报错，很难第一时间发现）。build.sh 里有一道校验会比对这两个值。
  // 实时读，不在模块加载时捕获 —— 用户换源之后封面 CDN 可能也换了，
  // 而 setup.js 是在启动时把当前生效的 web 块写回 window.HG_SITE 的。
  function imgOrigin() {
    const configured = typeof window !== 'undefined' && window.HG_SITE && window.HG_SITE.coverOrigin;
    return configured || 'https://pic.drleao.cn';
  }

  // 相对路径补成绝对 https，并剥掉没有意义的 auth_key —— 封面走 Java 解密，
  // 鉴权由 Java 侧负责，留在 URL 上只会让同一张图算出不同的 key。
  function resolveUrl(raw) {
    const value = String(raw == null ? '' : raw).trim();
    if (!value) return '';
    let url = value;
    if (/^\/\//.test(url)) url = 'https:' + url;
    else if (!/^https?:\/\//i.test(url)) url = imgOrigin() + (url[0] === '/' ? url : '/' + url);
    try {
      const parsed = new URL(url);
      const names = [...parsed.searchParams.keys()];
      if (names.length && names.every(name => name === 'auth_key')) parsed.search = '';
      url = parsed.toString();
    } catch (error) {}
    return url;
  }

  // 从图上提两个主题色，给 hero 的首屏做同色渐变用。
  // 只做小图重采样（48×48），跳过过暗过亮的像素，按饱和度加权。
  function paletteFromImage(image) {
    const canvas = document.createElement('canvas'); canvas.width = canvas.height = 48;
    const context = canvas.getContext('2d', { willReadFrequently: true });
    context.drawImage(image, 0, 0, 48, 48);
    const pixels = context.getImageData(0, 0, 48, 48).data;
    let red = 0, green = 0, blue = 0, weightSum = 0;
    for (let index = 0; index < pixels.length; index += 16) {
      const r = pixels[index], g = pixels[index + 1], b = pixels[index + 2];
      const brightness = (r + g + b) / 3;
      if (brightness < 28 || brightness > 225) continue;
      const weight = 0.6 + (Math.max(r, g, b) - Math.min(r, g, b)) / 255;
      red += r * weight; green += g * weight; blue += b * weight; weightSum += weight;
    }
    if (!weightSum) throw new Error('未找到可用颜色');
    const r = red / weightSum / 255, g = green / weightSum / 255, b = blue / weightSum / 255;
    const max = Math.max(r, g, b), min = Math.min(r, g, b), difference = max - min;
    let hue = 28;
    if (difference) {
      hue = max === r ? ((g - b) / difference) % 6 : max === g ? (b - r) / difference + 2 : (r - g) / difference + 4;
      hue = (hue * 60 + 360) % 360;
    }
    const saturation = Math.round(Math.max(17, Math.min(32, difference / Math.max(max, .01) * 75)));
    return { light: `hsl(${Math.round(hue)} ${saturation}% 62%)`, dark: `hsl(${Math.round(hue)} ${Math.min(34, saturation + 2)}% 25%)` };
  }

  function create(deps) {
    const { api, content, scroll } = deps;

    // 同一张封面可能同时出现在 hero、卡片、榜单里，用路径当 key 去重，
    // 避免同一张图并发拉好几次。上限 80，超了丢最早的。
    const coverRequests = new Map();
    // 原生有两个封面线程，额外两席允许取图与解码重叠。轮播预取也占用同一预算。
    const limit = 4;
    let active = 0;
    const pending = new Map();
    const preloads = new Map();
    let preloadTimer = null;
    const jobs = new Map();
    const history = new WeakMap();
    const visibleFailures = new Set();
    let retryTimer = null, nextSlot = 0, recovery = 0;
    let offline = window.navigator?.onLine === false;

    function paused() { return offline || document.hidden; }

    // 在本机记录实际显示的占位图数量。首批之后每满 10 个再写一条日志。
    const trackFn = typeof deps.track === 'function' ? deps.track : null;
    let placeholderBuf = {};
    let placeholderTimer = null;
    let placeholderReported = 0;

    function placeholderReason(message) {
      const text = String(message || '');
      if (/无法解码/.test(text)) return 'decode';
      if (/刚刚失败过|冻结/.test(text)) return 'frozen';
      if (/无效封面/.test(text)) return 'config';
      if (/解密|不是图片/.test(text)) return 'decrypt';
      return 'network';
    }

    function notePlaceholder(message) {
      if (!trackFn) return;
      const reason = placeholderReason(message);
      placeholderBuf[reason] = (placeholderBuf[reason] || 0) + 1;
      if (placeholderTimer) return;
      placeholderTimer = setTimeout(() => {
        placeholderTimer = null;
        const reasons = placeholderBuf;
        placeholderBuf = {};
        let count = 0;
        for (const key in reasons) count += reasons[key];
        const previous = placeholderReported;
        placeholderReported += count;
        // 首批（之前一个都没报过）必报；之后跨过 10 的倍数再报。
        if (previous === 0 || Math.floor(placeholderReported / 10) > Math.floor(previous / 10)) {
          try { trackFn('cover', 'cover_placeholder', { count: count, reasons: reasons }); } catch (ignored) {}
        }
      }, 15000);
    }

    function coverKey(url) {
      // host 要进 key：同族加密图床的二级域在源之间轮换（c5e396f 的背景），
      // 不同主机挂同一路径不是同一张图，只按 path 去重会把 A 源的字节灌给 B 源。
      try { const parsed = new URL(url); return parsed.host + parsed.pathname; }
      catch { return String(url).split('?')[0]; }
    }

    function requestCover(url) {
      const key = coverKey(url);
      if (coverRequests.has(key)) return coverRequests.get(key);
      const request = api('cover', { url }).catch(error => {
        if (coverRequests.get(key) === request) coverRequests.delete(key);
        throw error;
      });
      // 可见图片抢先命中尚在排队的轮播预取时，直接交付同一份结果。
      const waiting = preloads.get(key);
      if (waiting) {
        preloads.delete(key);
        request.then(waiting.resolve, waiting.reject);
      }
      coverRequests.set(key, request);
      if (coverRequests.size > 80) coverRequests.delete(coverRequests.keys().next().value);
      return request;
    }

    function get(url) {
      const key = coverKey(url);
      if (coverRequests.has(key)) return coverRequests.get(key);
      if (offline) return Promise.reject(new Error('网络已断开'));
      if (preloads.has(key)) return preloads.get(key).promise;
      const task = { url };
      task.promise = new Promise((resolve, reject) => { task.resolve = resolve; task.reject = reject; });
      preloads.set(key, task);
      // 轮播会在 hydrate 之前提交整批 URL。等观察器优先派发首屏，独立调用也有时限。
      if (preloadTimer === null) preloadTimer = setTimeout(flushPreloads, 64);
      return task.promise;
    }

    function flushPreloads() {
      if (preloadTimer === null) return;
      clearTimeout(preloadTimer);
      preloadTimer = null;
      pump();
    }

    function release() {
      active--;
      pump();
      if (visibleFailures.size && active < limit) retry();
    }

    function pump() {
      while (active < limit && (pending.size || (preloadTimer === null && preloads.size))) {
        if (pending.size) {
          const job = pending.values().next().value;
          pending.delete(job.image);
          if (!current(job)) { cancel(job.image); continue; }
          if (paused() && !coverRequests.has(coverKey(job.url))) {
            cancel(job.image);
            defer(job.image);
            continue;
          }
          active++;
          render(job).then(release, error => { console.warn('封面渲染异常', error); release(); });
        } else {
          const [key, task] = preloads.entries().next().value;
          preloads.delete(key);
          if (offline) { task.reject(new Error('网络已断开')); continue; }
          active++;
          requestCover(task.url).then(task.resolve, task.reject).then(release);
        }
      }
    }

    function applyPalette(image) {
      const slide = image.closest('.hero-slide') || image.closest('.hero');
      if (!slide) return;
      const key = (image.dataset.cover || '').split('?')[0];
      let cache = {};
      try { cache = JSON.parse(localStorage.getItem('banner-palettes') || '{}'); } catch { }
      let colors = cache[key];
      if (!colors) {
        try { colors = paletteFromImage(image); cache[key] = colors; localStorage.setItem('banner-palettes', JSON.stringify(cache)); }
        catch { colors = { light: '#B5A08B', dark: '#49332F' }; }
      }
      slide.style.setProperty('--hero-tint-light', colors.light);
      slide.style.setProperty('--hero-tint-dark', colors.dark);
    }

    function current(job) {
      const { image, url } = job;
      return jobs.get(image) === job && image.isConnected && image.dataset.cover === url;
    }

    function cancel(image) {
      visibleFailures.delete(image);
      retryObserver.unobserve(image);
      const job = jobs.get(image);
      if (!job) return;
      jobs.delete(image);
      pending.delete(image);
      delete image.dataset.loading;
      if (job.stop) job.stop();
      job.finish();
    }

    function loadInto(image) {
      return enqueue(image, false);
    }

    function enqueue(image, retrying) {
      const url = image.dataset.cover;
      const previous = jobs.get(image);
      if (previous && current(previous)) return previous.done;
      if (previous) cancel(image);
      if (!image.isConnected || image.naturalWidth > 0) return Promise.resolve();
      if (!url) {
        image.closest('.poster')?.classList.remove('loading');
        image.closest('.poster')?.classList.add('fallback');
        observer.unobserve(image);
        return Promise.resolve();
      }
      const failure = history.get(image);
      if (failure && failure.url !== url) {
        history.delete(image);
        delete image.dataset.retryAfter;
        visibleFailures.delete(image);
        retryObserver.unobserve(image);
      } else if (failure && !retrying) {
        retryObserver.observe(image);
        return Promise.resolve();
      }
      observer.observe(image);
      image.dataset.loading = '1';
      const job = { image, url, retrying, recovery };
      job.done = new Promise(resolve => { job.finish = resolve; });
      jobs.set(image, job);
      pending.set(image, job);
      pump();
      return job.done;
    }

    function decode(job, data) {
      const image = job.image;
      image.decoding = 'async';
      return new Promise((resolve, reject) => {
        let decodeTimer;
        function finish(ok) {
          if (!job.stop) return;
          clearTimeout(decodeTimer);
          job.stop = image.onload = image.onerror = null;
          if (ok) resolve();
          else reject(new Error('图片无法解码'));
        }
        job.stop = () => { finish(false); image.removeAttribute('src'); };
        // 直连可能始终没有 load/error，不能一直占住并发席位。
        if (/^https?:/i.test(data)) decodeTimer = setTimeout(() => finish(false), 8000);
        image.onerror = () => finish(false);
        image.onload = () => {
          if (!job.stop) return;
          clearTimeout(decodeTimer);
          image.onload = null;
          if (!image.decode) return finish(true);
          // 已触发 load 的图片可以直接显示。解码挂起时限时释放，取消则由 stop 立即释放。
          const fallback = () => finish(image.naturalWidth > 0);
          decodeTimer = setTimeout(fallback, 2000);
          try { image.decode().then(() => finish(true), fallback); }
          catch { fallback(); }
        };
        image.src = data;
        if (image.complete && image.naturalWidth > 0 && image.onload) image.onload();
      });
    }

    async function render(job) {
      const { image, url } = job;
      const poster = image.closest('.poster');
      let badBytes = false;
      try {
        let data = '';
        job.request = requestCover(url);
        try { data = await job.request; }
        catch { data = ''; }
        // 取字节失败时，最后一条路是把原址直接交给 <img>。
        //
        // <img> 不是 XHR，加载图片不受 CORS 约束 —— MissAV 的封面域 fourhoi.com
        // 只有这条路能通：Java 侧 okhttp 取它会被拦，WebView 里 fetch 它必炸
        // TypeError: Failed to fetch（跨源没有 ACAO 头），但图片加载器照样能画出图。
        // 对密文源（封面是 AES 密文的那种）它只会解码失败回到占位字，
        // 和原来「抛出去走占位」的结果一样，所以这条兜底不会让老源变差。
        if (!data) {
          if (paused()) throw new Error('暂停加载封面');
          if (!/^https?:\/\//i.test(url)) throw new Error('封面解密失败');
          data = url;
        }
        if (!current(job)) return;
        badBytes = /^data:/i.test(data);
        await decode(job, data);
        // 页面缓存保留原节点。解码刚完成时即使已摘下，也要同步海报状态。
        if (jobs.get(image) !== job || image.dataset.cover !== url) return;
        observer.unobserve(image);
        retryObserver.unobserve(image);
        visibleFailures.delete(image);
        history.delete(image);
        poster?.classList.remove('loading', 'fallback');
        poster?.classList.add('has-image');
        delete image.dataset.retryAfter;
        if (image.classList.contains('hero-image')) applyPalette(image);
      } catch (error) {
        if (jobs.get(image) !== job || image.dataset.cover !== url) return;
        const key = coverKey(url);
        if (coverRequests.get(key) === job.request) coverRequests.delete(key);
        image.removeAttribute('src');
        if (!image.isConnected) return;
        poster?.classList.remove('loading');
        poster?.classList.add('fallback');
        // 坏字节固定冻结五分钟，直连失败从 30 秒起逐次翻倍。
        const previous = history.get(image);
        const count = (previous?.count || 0) + 1;
        const delay = badBytes ? 300000 : Math.min(300000, 30000 * 2 ** (count - 1));
        const after = Date.now() + delay;
        image.dataset.retryAfter = String(after);
        history.set(image, { url, count, after, badBytes, recovery: job.recovery, lastEarly: previous?.lastEarly });
        retryObserver.observe(image);
        notePlaceholder(badBytes ? error.message : '网络');
        const id = image.closest('[data-open-id]')?.dataset.openId || image.closest('.hero-slide,.category-spotlight')?.querySelector('[data-open-id]')?.dataset.openId || 'unknown';
        console.warn('封面加载失败', id, (() => { try { return new URL(url).host; } catch { return 'invalid'; } })(), error.message);
      } finally {
        if (jobs.get(image) === job) {
          jobs.delete(image);
          delete image.dataset.loading;
          job.finish();
        }
      }
    }

    function defer(image) {
      if (!history.has(image)) history.set(image, { url: image.dataset.cover, count: 0, after: 0 });
      retryObserver.observe(image);
    }

    function start(image) {
      if (image.isConnected && !jobs.has(image)) loadInto(image);
    }

    // 只给真实视口内的失败项排一个定时器。恢复信号可提前一次，坏字节仍等满冻结期。
    function retry(force = false) {
      if (force) recovery++;
      clearTimeout(retryTimer);
      retryTimer = null;
      // 满载时由 release 唤醒，避免积压一排已过期的重试。
      if (paused() || active >= limit) return;
      const now = Date.now();
      let next = Infinity;
      visibleFailures.forEach(image => {
        const state = history.get(image);
        if (!image.isConnected || !state || state.url !== image.dataset.cover) {
          visibleFailures.delete(image);
          retryObserver.unobserve(image);
          return;
        }
        if (jobs.has(image) || active >= limit) return;
        const early = !state.badBytes && state.recovery < recovery &&
          (state.lastEarly == null || now - state.lastEarly >= 10000);
        const due = Math.max(nextSlot, early ? now : state.after);
        if (due > now) { next = Math.min(next, due); return; }
        if (early) state.lastEarly = now;
        nextSlot = now + 250;
        enqueue(image, true);
      });
      if (next < Infinity) retryTimer = setTimeout(() => retry(), next - now);
    }

    const retryObserver = new IntersectionObserver(entries => {
      entries.forEach(({ target: image, isIntersecting }) => {
        if (!history.has(image)) return;
        if (isIntersecting && image.isConnected) visibleFailures.add(image);
        else {
          visibleFailures.delete(image);
          if (jobs.get(image)?.retrying) {
            cancel(image);
            if (image.isConnected) retryObserver.observe(image);
          }
          if (!image.isConnected) retryObserver.unobserve(image);
        }
      });
      retry();
    }, { root: scroll });

    const marginY = 480, marginX = 240;
    const eagerImages = new WeakSet();
    // rootBounds 已包括预取边距。只用观察器快照，挂接和续页时都不触发布局。
    const observer = new IntersectionObserver(entries => {
      const visible = new Set(), nearby = new Set();
      entries.forEach(entry => {
        const image = entry.target;
        if (!image.isConnected || !entry.isIntersecting) {
          // 一批快照中可能先进入再离开，避免批尾重新启动已取消的任务。
          visible.delete(image);
          nearby.delete(image);
          cancel(image);
          if (!image.isConnected) observer.unobserve(image);
          return;
        }
        const { rootBounds: root, boundingClientRect: box } = entry;
        if (root && box && (box.bottom <= root.top + marginY || box.top >= root.bottom - marginY ||
            box.right <= root.left + marginX || box.left >= root.right - marginX)) nearby.add(image);
        else if (eagerImages.has(image) || image.classList.contains('hero-image')) start(image);
        else visible.add(image);
      });
      visible.forEach(image => start(image));
      nearby.forEach(image => start(image));
      flushPreloads();
    }, { root: scroll, rootMargin: `${marginY}px ${marginX}px` });

    function observe(image) {
      if (image.naturalWidth > 0 || image.hasAttribute('src')) return;
      observer.observe(image);
    }

    function hydrate(root = content) {
      if (root === content) {
        observer.takeRecords();
        retryObserver.takeRecords();
        observer.disconnect();
        retryObserver.disconnect();
        visibleFailures.clear();
        clearTimeout(retryTimer);
        jobs.forEach((job, image) => {
          if (!current(job)) cancel(image);
          else {
            observer.observe(image);
            if (job.retrying) retryObserver.observe(image);
          }
        });
      }
      hydrateList(root.querySelectorAll('img[data-cover]:not([src])'), 4);
    }

    // eager 只为可见项排序，续页追加在数屏外时无需提前拉取。
    function hydrateList(images, eager = 8) {
      images.forEach((image, index) => {
        if (jobs.has(image) || image.naturalWidth > 0 || image.hasAttribute('src')) return;
        if (index < eager) eagerImages.add(image);
        else eagerImages.delete(image);
        observer.observe(image);
      });
    }

    window.addEventListener('offline', () => { offline = true; retry(); });
    window.addEventListener('online', () => { offline = false; retry(true); });
    document.addEventListener('visibilitychange', () => retry(!document.hidden));

    return {
      resolveUrl,
      get,
      loadInto,
      retry,
      hydrate,
      hydrateList,
      observe,
      applyPalette,
    };
  }

  window.HGCover = { create, resolveUrl };
})();
