'use strict';

(function () {
  const URL_KEY = 'hgpref:epurl';
  const FAIL_KEY = 'hgpref:nativefail';
  const AGEDM_MARKER = 'agedm-wasm:';
  // 播放地址缓存的有效期。
  //
  // 原来写 8 分钟，2026-10-18 被它骗了两次：线路已经判死，缓存里还留着
  // 那个 403 地址，点播放**连 /api/play 都不发**，日志里什么都看不到。
  // 现在两条一起上：TTL 收到 2 分钟，播放器报错时主动 urlForget。
  // 采集站的 m3u8 本来就活不长，长缓存省下的那点时间不值这个坑。
  const URL_TTL = 2 * 60 * 1000;
  const RESOLVE_MS = 15000;
  const RESOLVE_FAIL_TTL_MS = 45000;
  const RESOLVE_TIMEOUT = '播放地址解析超时';

  function episodeKey(id, ep) {
    return JSON.stringify([window.HG_SOURCE_KEY || '', String(id), Number(ep)]);
  }

  function playable(value) {
    // URL 会把 https:///path 自动纠正成带主机的地址，先检查原始 authority。
    if (typeof value !== 'string' || !/^https?:\/\/[^/?#\\\s]/i.test(value) || /[\s\\]/.test(value)) return false;
    try { return Boolean(new URL(value).hostname); } catch (error) { return false; }
  }

  function episodeAlternates(url, lines) {
    const values = new Set();
    for (const line of Array.isArray(lines) ? lines : []) {
      for (const value of typeof line === 'string' ? [line] : [line?.url, line?.source]) {
        if (value !== url && playable(value)) values.add(value);
      }
    }
    return Array.from(values);
  }

  // 首播、原生轮询和重试共用逐集缓存。请求本身也是令牌，失效后旧回包不得写入。
  const memory = window.__hgNativeEps = window.__hgNativeEps || {};
  const busy = window.__hgNativeEpsBusy = window.__hgNativeEpsBusy || {};
  const failed = window.__hgNativeEpsFailed = window.__hgNativeEpsFailed || {};

  function fresh(hit, now) {
    return hit && Number.isFinite(hit.at) && hit.at > 0 && hit.at <= now && now - hit.at < URL_TTL;
  }

  function recallEpisode(key) {
    let hit = memory[key];
    if (!hit) {
      try { hit = JSON.parse(localStorage.getItem(URL_KEY) || '{}')[key]; } catch (error) { return null; }
    }
    if (!fresh(hit, Date.now()) || !playable(hit.url) || !Array.isArray(hit.alts)) {
      delete memory[key];
      return null;
    }
    memory[key] = { url: hit.url, alts: episodeAlternates(hit.url, hit.alts), at: hit.at };
    return memory[key];
  }

  function rememberEpisode(key, result) {
    delete failed[key];
    memory[key] = result;
    try {
      const all = JSON.parse(localStorage.getItem(URL_KEY) || '{}');
      all[key] = result;
      const now = Date.now();
      for (const table of [all, memory]) {
        for (const k of Object.keys(table)) if (!fresh(table[k], now)) delete table[k];
        const keys = Object.keys(table);
        if (keys.length > 80) keys.filter(k => k !== key).sort((a, b) => table[b].at - table[a].at)
          .slice(79).forEach(k => delete table[k]);
      }
      localStorage.setItem(URL_KEY, JSON.stringify(all));
    } catch (error) {}
  }

  function urlForget(id, ep) {
    const key = episodeKey(id, ep);
    delete memory[key];
    delete busy[key];
    delete failed[key];
    for (const [name, entry] of [[URL_KEY, key], [FAIL_KEY, String(id) + ':' + Number(ep)]]) {
      try {
        const all = JSON.parse(localStorage.getItem(name) || '{}');
        if (entry in all) {
          delete all[entry];
          localStorage.setItem(name, JSON.stringify(all));
        }
      } catch (error) {}
    }
  }
  window.__hgForgetEpisode = urlForget;

  // 重装同 ID 的源也可能改变播放线路。只清短期地址，保留观看进度和偏好。
  function resetEpisodeUrls() {
    for (const table of [busy, memory, failed]) {
      for (const key of Object.keys(table)) delete table[key];
    }
    try { localStorage.removeItem(URL_KEY); } catch (error) {}
  }

  // 固定包内路径。脚本执行失败也可能触发 load，检查导出后才加载下一项。
  const ageScripts = [
    ['hxm-exec.js', () => typeof window.Go === 'function'],
    ['hxm.wasm.js', () => typeof window.HXM_WASM_B64 === 'string' && window.HXM_WASM_B64.length > 0],
    ['md5.js', () => typeof window.HG_MD5 === 'function'],
    ['hxm.js', () => typeof window.HG_HXM?.encrypt === 'function' && typeof window.HG_HXM?.decrypt === 'function'],
    ['http.js', () => typeof window.HG_HTTP?.get === 'function' && typeof window.HG_HTTP?.post === 'function'],
    ['agedm-play.js', () => typeof window.HG_AGEDM_PLAY?.resolve === 'function' && typeof window.HG_AGEDM_PLAY?.resolveAny === 'function']
  ];
  const ageLoading = new Map();

  async function loadAge(remaining, alarm) {
    for (const [name, ready] of ageScripts) {
      remaining();
      if (ready()) continue;
      let pending = ageLoading.get(name);
      if (!pending) {
        const script = document.createElement('script');
        const loaded = new Promise((resolve, reject) => {
          script.src = 'hxm/' + name;
          const fail = () => reject(new Error('AGE 播放脚本加载失败：' + name));
          script.onerror = fail;
          script.onload = () => ready() ? resolve() : fail();
          document.head.appendChild(script);
        });
        pending = { script, loaded, users: 0 };
        ageLoading.set(name, pending);
      }
      // 首播和邻集只共享加载，沿用各自的超时。最后一个等待者退出后允许重试挂起的脚本。
      pending.users++;
      try { await Promise.race([pending.loaded, alarm]); }
      finally {
        if (--pending.users === 0) {
          ageLoading.delete(name);
          pending.script.onload = pending.script.onerror = null;
          pending.script.remove();
        }
      }
    }
  }

  async function fetchEpisode(api, id, ep, step, remaining, alarm) {
    const info = await api('episode', { id, episode: ep }, remaining());
    remaining();
    const lines = Array.isArray(info.lines) ? info.lines : [];
    const direct = episodeAlternates('', [info.source, info.url, ...lines]);
    let url = info.source || info.url || '';
    if (typeof url === 'string' && url.startsWith(AGEDM_MARKER)) {
      try {
        const method = lines.length ? 'resolveAny' : 'resolve';
        if (typeof window.HG_AGEDM_PLAY?.[method] !== 'function') await loadAge(remaining, alarm);
        remaining();
        const input = lines.length ? lines : url.slice(AGEDM_MARKER.length);
        url = await window.HG_AGEDM_PLAY[method](input, step, remaining);
      } catch (error) {
        remaining();
        if (!direct.length) throw info.proxyError ? new Error(info.proxyError) : error;
      }
    }
    if (!playable(url)) url = direct[0];
    if (!url) throw new Error(info.proxyError || '未取得播放地址');
    return { url, alts: direct.filter(value => value !== url), at: Date.now() };
  }

  function resolveEpisode(api, id, ep, step = () => {}) {
    const key = episodeKey(id, ep);
    if (busy[key]) return busy[key];
    const deadline = performance.now() + RESOLVE_MS;
    let timer, request;
    const remaining = () => {
      if (request && (busy[key] !== request || key !== episodeKey(id, ep))) throw new Error('播放请求已失效');
      const left = Math.floor(deadline - performance.now());
      if (left < 1) throw new Error(RESOLVE_TIMEOUT);
      return left;
    };
    // 包住整次解析，桥超时覆盖不到的异步步骤也必须到点释放 busy。
    const alarm = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(RESOLVE_TIMEOUT)), RESOLVE_MS);
    });
    request = (async () => {
      try {
        const result = await Promise.race([fetchEpisode(api, id, ep, text => {
          remaining();
          step(text);
        }, remaining, alarm), alarm]);
        remaining();
        rememberEpisode(key, result);
        return result;
      } catch (error) {
        const timeout = performance.now() >= deadline || /timeout|timed out|超时/i.test(error?.message || '');
        if (busy[key] === request && key === episodeKey(id, ep)) {
          failed[key] = { at: Date.now(), timeout, proxy: Boolean(window.hgProxyHint?.(error?.message)) };
        }
        if (timeout) throw new Error(RESOLVE_TIMEOUT);
        throw error;
      } finally {
        clearTimeout(timer);
        if (busy[key] === request) delete busy[key];
      }
    })();
    busy[key] = request;
    return request;
  }

  // 原生 evaluateJavascript 只读取同步返回值。空串表示继续轮询。
  function pollEpisode(api, id, ep, onError) {
    const key = episodeKey(id, ep);
    const hit = recallEpisode(key);
    if (hit) return hit;
    if (busy[key]) return '';
    const failure = failed[key];
    const age = Date.now() - failure?.at;
    if (age >= 0 && age < RESOLVE_FAIL_TTL_MS) {
      if (failure.proxy) return { error: 'proxy' };
      return { error: failure.timeout ? 'timeout' : 'failed' };
    }
    resolveEpisode(api, id, ep).catch(error => { if (failed[key]) onError(error); });
    return '';
  }

  window.HGFeedEpisodes = { episodeKey, episodeAlternates, recallEpisode, resolveEpisode,
    resetEpisodeUrls, urlForget, pollEpisode, RESOLVE_TIMEOUT };
})();
