'use strict';

// 两层都留在当前页面上，返回时保留原来的选集和滚动位置。
window.HGDownloads = (() => {
  const overlay = document.getElementById('downloads-overlay');
  const source = () => window.HG_SOURCE_KEY;
  const visible = () => !!(picker || manager);
  const active = item => ['queued', 'running', 'waiting'].includes(item.status);
  const episodeKey = (src, id, ep) => JSON.stringify([src, String(id), Number(ep)]);
  const index = new Map();
  const find = (id, ep) => index.get(episodeKey(source(), id, ep));
  const labels = {queued:'排队中', running:'下载中', waiting:'等待网络', paused:'已暂停', failed:'下载失败', done:'已下载'};
  let items = [], free = null, ready = false, readError = '';
  let picker, manager, origin, timer, adding, busy;
  let revision = 0;
  let blurred = false;
  const hidden = () => document.hidden || blurred;

  function lookup(id, ep) {
    const item = find(id, ep);
    return item?.status === 'done' && !!source() && !window.HGSetup?.unconfigured ? item : null;
  }

  function relevant(item) {
    return manager || (state.route === 'detail' && item.source === source() && String(item.id) === String(state.detail?.id));
  }

  function schedule() {
    clearTimeout(timer);
    if (hidden() || readError || !items.some(item => active(item) && relevant(item))) return;
    timer = setTimeout(() => {
      if (!hidden() && items.some(item => active(item) && relevant(item))) refresh();
    }, manager ? 1200 : 3500);
  }

  async function refresh() {
    clearTimeout(timer);
    const request = ++revision, token = routeToken, route = state.route, src = source();
    const stale = () => request !== revision || token !== routeToken || route !== state.route || src !== source();
    let changed = false;
    try {
      const data = await window.HGOffline.list();
      if (stale()) return;
      if (!Array.isArray(data?.items)) throw new Error('下载列表格式无效');
      const previous = new Set(Array.from(index.keys()).filter(key => index.get(key).status === 'done'));
      items = data.items;
      free = Number.isFinite(data.free) && data.free >= 0 ? data.free : null;
      index.clear();
      for (const item of items) {
        const key = episodeKey(item.source, item.id, item.episode);
        index.set(key, item);
        if (item.status === 'done' && !previous.delete(key)) changed = true;
      }
      changed = changed || !!previous.size;
      readError = '';
      ready = true;
    } catch (error) {
      if (stale()) return;
      readError = error.message || '读取下载列表失败';
      console.warn('[downloads]', readError);
    }
    if (changed && route === 'detail') patchDetailDownloads();
    if (visible()) draw();
    schedule();
  }

  function size(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) return '未知';
    let unit = 0;
    while (bytes >= 1024 && unit < 4) { bytes /= 1024; unit++; }
    return `${Number(bytes.toFixed(unit > 0 && bytes < 100 ? 1 : 0))} ${['B', 'KB', 'MB', 'GB', 'TB'][unit]}`;
  }

  function clock(ms) {
    const seconds = Math.floor(ms / 1000);
    return `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`;
  }

  function symbol(name) {
    const path = {pause:'M8 5v14M16 5v14', close:'M5 5l14 14M5 19 19 5', phone:'M5 2h14v20H5zM11 18h2'}[name];
    return path ? `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="${path}"/></svg>` : icon(name);
  }

  const available = () => free == null ? '可用空间未知' : `可用 ${size(free)}`;
  const current = sheet => sheet && sheet === picker && sheet.token === routeToken && sheet.source === source()
    && state.route === 'detail' && String(state.detail?.id) === sheet.id;
  const eligible = sheet => sheet.episodes.filter(ep => !find(sheet.id, ep));

  // 只探测选中剧集中的一集。多集的大小不能由这一集外推。
  async function probe(sheet, ep) {
    if (sheet.sample === ep) return;
    sheet.sample = ep;
    sheet.options = [];
    sheet.height = 0;
    sheet.probing = !!ep;
    const request = ++sheet.probeId;
    if (!ep) return;
    try {
      const rows = await window.HGOffline.qualities(state.detail, ep, sheet.wifi);
      if (!current(sheet) || request !== sheet.probeId) return;
      const heights = new Map();
      for (const row of rows) {
        if (Number.isSafeInteger(row.height) && row.height >= 0) heights.set(row.height, row);
      }
      sheet.options = Array.from(heights.values());
    } catch (error) {
      console.warn('[downloads] 获取清晰度失败', error);
    } finally {
      if (current(sheet) && request === sheet.probeId) {
        sheet.probing = false;
        if (!manager) draw();
      }
    }
  }

  function sheetMarkup(sheet) {
    const choices = eligible(sheet);
    const selected = choices.filter(ep => sheet.selected.has(ep));
    sheet.selected = new Set(selected);
    const count = selected.length;
    const locked = !!adding || !ready || !!readError;
    if (!locked && !hidden()) probe(sheet, sheet.selected.has(sheet.sample) ? sheet.sample : selected[0]);
    const heights = sheet.options.filter(q => q.height > 0);
    const quality = sheet.options.length === 1 ? sheet.options[0] : sheet.options.find(q => q.height === sheet.height);
    const estimate = count === 1 && selected[0] === sheet.sample && quality?.bytes > 0 ? quality.bytes : 0;
    const short = estimate && free != null && estimate > free;
    const legend = new Set();
    const grid = sheet.episodes.map(ep => {
      const status = find(sheet.id, ep)?.status;
      const selected = sheet.selected.has(ep);
      const badge = status === 'done' ? 'done' : status === 'failed' ? 'failed' : status ? 'pending' : '';
      if (badge) legend.add(badge);
      return `<button type="button" data-dl="pick" value="${ep}" aria-label="第 ${ep} 集${status ? '，' + labels[status] : ''}" aria-pressed="${selected}" ${status || locked ? 'disabled' : ''}>${ep}${selected ? icon('check') : badge ? badgeIcon(badge) : ''}</button>`;
    }).join('');
    const hint = ['done','pending','failed'].filter(k => legend.has(k)).map(k =>
      `<span>${badgeIcon(k)}${k === 'pending' ? '队列中' : labels[k]}</span>`).join('');
    const text = adding ? `正在添加 ${adding.step} / ${adding.total}` : short ? '可用空间不足' : count ? `下载 ${count} 集` : choices.length ? '请选择剧集' : '没有可添加的剧集';
    return `<div class="dl-header"><h2 id="downloads-title">下载选集</h2><button type="button" data-dl="back" aria-label="关闭">${symbol('close')}</button></div>
      <div class="dl-caption">${esc(state.detail.title)} · 共 ${sheet.episodes.length} 集</div>
      ${feedback()}
      <div class="dl-line"><strong>已选 ${count} 集</strong><button type="button" data-dl="all" ${!choices.length || locked ? 'disabled' : ''}>${count && count === choices.length ? '取消全选' : '全选可下载'}</button></div>
      <div class="dl-grid">${grid}</div>${hint ? `<div class="dl-legend">${hint}</div>` : ''}
      <div class="dl-options">
        ${heights.length > 1 ? `<label>清晰度<select aria-label="下载清晰度" ${locked ? 'disabled' : ''}><option value="0">自动</option>${heights.map(q => `<option value="${q.height}" ${sheet.height === q.height ? 'selected' : ''}>${q.height}p</option>`).join('')}</select></label>` : ''}
        <button type="button" data-dl="wifi" role="switch" aria-checked="${sheet.wifi}" ${locked ? 'disabled' : ''}>仅 Wi-Fi 下载<span></span></button>
      </div>
      <div class="dl-space"><span>${sheet.probing ? '正在获取清晰度…' : estimate ? `预计占用 ${size(estimate)}` : count ? '大小未知' : ''}</span><span>${available()}</span></div>
      <button type="button" data-dl="add" class="dl-primary" ${locked || !count || short ? 'disabled' : ''}>${text}</button>
      <button type="button" data-dl="open">查看我的下载${icon('chevron')}</button>`;
  }

  function badgeIcon(key) {
    return `<i class="dl-${key}" aria-hidden="true">${key === 'failed' ? '!' : icon(key === 'done' ? 'check' : 'update')}</i>`;
  }

  function feedback() {
    if (readError) return `<div class="dl-error" role="alert">${esc(readError)} <button type="button" data-dl="refresh">重试</button></div>`;
    return ready ? '' : '<p role="status">正在读取下载列表…</p>';
  }

  function statusLine(item) {
    const {status, bytes, total, error, completed, position} = item;
    if (status === 'failed') return `<span class="dl-failed">${esc(error || '下载失败')} · 重试</span>`;
    const amount = bytes > 0 ? size(bytes) : '';
    if (status === 'done') return [amount, completed ? '已看完' : position > 0 ? `看到 ${clock(position)}` : '可离线播放'].filter(Boolean).join(' · ');
    const label = status === 'waiting' && item.wifi ? '等待 Wi-Fi' : labels[status];
    if (!(total > 0 && bytes >= 0)) return [label, amount].filter(Boolean).join(' · ');
    const percent = Math.min(99, Math.floor(100 * bytes / total));
    return `${label} ${percent}% · ${size(bytes)} / ${size(total)}<span class="dl-track"><i style="width:${percent}%"></i></span>`;
  }

  function taskRow(item) {
    const {key, title, sourceName, episode, status, height, duration} = item;
    const checked = manager.selected.has(key);
    const action = manager.edit ? '选择' : status === 'done' ? '离线播放' : status === 'failed' ? '重试' : active(item) ? '暂停' : '继续';
    const glyph = manager.edit ? checked ? 'check' : '' : status === 'done' ? 'play' : status === 'failed' ? 'reset' : active(item) ? 'pause' : 'update';
    const name = `${esc(title || '影片')} · 第 ${Number(episode)} 集`;
    const meta = [sourceName, height > 0 ? `${Number(height)}p` : ''].filter(Boolean).join(' · ');
    return `<button type="button" class="dl-row" data-dl="row" value="${esc(key)}" aria-label="${action}，${name}，${esc(meta)}，${labels[status]}" ${manager.edit ? `aria-pressed="${checked}"` : ''}>
      <span class="dl-thumb" aria-hidden="true">${esc(Array.from(title || '影')[0])}${duration > 0 ? `<small>${clock(duration)}</small>` : ''}</span>
      <span class="dl-copy"><strong>${name}</strong>${meta ? `<span>${esc(meta)}</span>` : ''}<span class="dl-status"></span></span>
      <span class="dl-circle dl-${glyph}">${glyph ? symbol(glyph) : ''}</span></button>`;
  }

  function seriesKeys(view) {
    const first = items.find(item => view.selected.has(item.key));
    if (!first) return [];
    return items.filter(item => item.source === first.source && item.id === first.id).map(item => item.key);
  }

  function managerMarkup(view) {
    const tasks = items.filter(item => item.status !== 'done');
    const saved = items.filter(item => item.status === 'done');
    const running = tasks.some(active);
    const toggle = running || tasks.some(item => item.status === 'paused');
    const keys = new Set(items.map(item => item.key));
    view.selected.forEach(key => { if (!keys.has(key)) view.selected.delete(key); });
    if (!items.length) view.edit = false;
    const series = view.edit ? seriesKeys(view) : [];
    const expand = series.length > view.selected.size && series.filter(key => view.selected.has(key)).length === view.selected.size;
    return `<div class="dl-header"><button type="button" data-dl="back" aria-label="返回">${icon('back')}</button>
      <h2 id="downloads-title">我的下载</h2><button type="button" data-dl="edit" ${items.length ? '' : 'disabled'}>${view.edit ? '取消' : '管理'}</button></div>
      ${feedback()}<div class="dl-usage"></div>
      <div class="dl-tasks">
        ${tasks.length ? `<section><div class="dl-line"><h3>下载任务<small>${tasks.length}</small></h3>${toggle && !view.edit ? `<button type="button" data-dl="${running ? 'pause' : 'resume'}">${running ? '全部暂停' : '全部继续'}</button>` : ''}</div>${tasks.map(taskRow).join('')}</section>` : ''}
        <section><div class="dl-line"><h3>已下载<small>${saved.length}</small></h3>${picker && !view.edit ? `<button type="button" data-dl="more">继续添加${icon('chevron')}</button>` : ''}</div>
        ${saved.map(taskRow).join('') || (ready && !readError ? `<p>${tasks.length ? '下载完成后，就能在这里离线观看。' : '在影片详情页点击「下载」添加剧集。'}</p>` : '')}</section>
      </div>
      ${view.edit ? `<div class="dl-line dl-tools"><button type="button" data-dl="all">${view.selected.size === items.length ? '取消全选' : '全选'}</button>${expand ? '<button type="button" data-dl="series">选中整部</button>' : ''}<button type="button" data-dl="delete" ${view.selected.size ? '' : 'disabled'}>删除所选（${view.selected.size}）</button></div>` : `<div class="dl-note">${symbol('phone')}保存在本机，清理普通缓存时保留</div>`}`;
  }

  // 进度回包只更新容量和状态行。封面只用内嵌图片或当前页已解码的本机数据。
  function patchTasks(panel, fresh) {
    const used = items.every(item => Number.isFinite(item.bytes) && item.bytes >= 0)
      ? items.reduce((n, item) => n + item.bytes, 0) : null;
    const usage = panel.querySelector('.dl-usage');
    const track = used != null && free != null && free + used > 0 ? `<span class="dl-track"><i style="width:${100 * used / (used + free)}%"></i></span>` : '';
    const info = ready ? `<div class="dl-space"><span>下载占用 <b>${size(used)}</b></span><span>${available()}</span></div>${track}` : '';
    if (usage.markup !== info) usage.innerHTML = usage.markup = info;
    const byKey = new Map(items.map(item => [item.key, item]));
    const covers = new Map();
    if (fresh && !window.HGSetup?.unconfigured) {
      content.querySelectorAll('img[data-cover][src^="data:image/"]').forEach(img => {
        const card = img.closest('[data-open-id],[data-history-id],[data-lib-id]');
        const id = card ? card.dataset.openId || card.dataset.historyId || card.dataset.libId
          : state.route === 'detail' && img.closest('.detail-art') ? state.detail?.id : null;
        if (id != null) covers.set(String(id), img.src);
      });
    }
    panel.querySelectorAll('.dl-row').forEach(button => {
      const item = byKey.get(button.value);
      const line = button.querySelector('.dl-status');
      const text = statusLine(item);
      if (line.markup !== text) line.innerHTML = line.markup = text;
      if (!fresh) return;
      const src = item.source === source() && covers.get(String(item.id)) || item.cover;
      if (!/^data:image\/(?:png|jpeg|webp|gif);base64,/i.test(src)) return;
      const image = document.createElement('img');
      image.alt = '';
      image.src = src;
      button.querySelector('.dl-thumb').appendChild(image);
    });
  }

  function draw() {
    if (picker && !current(picker)) picker = null;
    if (!visible()) {
      overlay.hidden = true;
      overlay.innerHTML = '';
      if (origin?.isConnected) origin.focus({preventScroll:true});
      origin = null;
      updateBackEnabled();
      return;
    }
    const view = manager || picker;
    let panel = overlay.firstElementChild;
    if (panel?.view !== view) {
      overlay.hidden = false;
      overlay.innerHTML = `<div class="${manager ? 'dl-manager' : 'dl-sheet'}"></div>`;
      panel = overlay.firstElementChild;
      panel.view = view;
      updateBackEnabled();
    }
    const markup = manager ? managerMarkup(manager) : sheetMarkup(picker);
    const fresh = panel.markup !== markup;
    if (fresh) {
      const focus = panel.contains(document.activeElement) ? document.activeElement : null;
      const scroller = manager ? '.dl-tasks' : '.dl-grid';
      const top = panel.querySelector(scroller)?.scrollTop ?? view.top;
      const first = !panel.markup;
      panel.innerHTML = panel.markup = markup;
      if (top) panel.querySelector(scroller).scrollTop = top;
      if (first || focus) {
        const controls = Array.from(panel.querySelectorAll('button:enabled,select:enabled'));
        const target = controls.find(el => el.dataset.dl === focus?.dataset.dl && el.value === focus?.value);
        (target || controls[0])?.focus({preventScroll:true});
      }
    }
    if (manager) patchTasks(panel, fresh);
  }

  function choose() {
    if (visible() || state.route !== 'detail' || state.detailLoading) return;
    const episodes = detailEpisodes();
    if (!episodes.length) return;
    origin = document.activeElement;
    picker = {token:routeToken, source:source(), id:String(state.detail.id), episodes, selected:new Set(),
      wifi:true, height:0, options:[], probeId:0};
    draw();
    refresh();
  }

  function open() {
    if (!visible()) origin = document.activeElement;
    if (picker && !manager) picker.top = overlay.querySelector('.dl-grid')?.scrollTop;
    if (!manager) manager = {selected:new Set(), edit:false};
    draw();
    return refresh();
  }

  function back() {
    if (!visible()) return false;
    if (manager?.edit) { manager.edit = false; manager.selected.clear(); }
    else if (manager) manager = null;
    else picker = null;
    draw();
    schedule();
    return true;
  }

  async function add(sheet) {
    if (!current(sheet) || adding || readError || !ready) return;
    const episodes = eligible(sheet).filter(ep => sheet.selected.has(ep));
    if (!episodes.length) return;
    const job = adding = {step:0, total:episodes.length};
    draw();
    try {
      await window.HGOffline.add(state.detail, episodes, sheet.wifi, sheet.height, (step, total) => {
        if (job !== adding) return;
        job.step = Number(step);
        job.total = Number(total);
        if (current(sheet) && !manager) overlay.querySelector('[data-dl="add"]').textContent = `正在添加 ${job.step} / ${job.total}`;
      });
      if (current(sheet)) {
        sheet.selected.clear();
        toast(`已加入 ${episodes.length} 集${sheet.wifi ? ' · 仅 Wi-Fi 下载' : ''}`);
        if (!manager) manager = {selected:new Set(), edit:false};
      }
    } catch (error) {
      if (current(sheet)) toast(error.message || '添加下载失败，请重试', true);
    } finally {
      adding = null;
      await refresh();
    }
  }

  async function perform(view, op, keys, item) {
    if (busy || !keys.length) return;
    busy = true;
    try {
      if (op === 'delete') {
        const accepted = await askConfirmation(`删除所选的 ${keys.length} 集？`, '将移除所选下载任务和本地文件，保留观看记录。', '删除', true);
        if (!accepted || manager !== view || !view.edit || !keys.every(key => view.selected.has(key))) return;
      }
      if (op === 'play') await window.HGOffline.play(item);
      else await window.HGOffline.action(op, keys);
      if (manager === view && op === 'delete') { view.edit = false; view.selected.clear(); }
    } catch (error) {
      if (manager === view) toast(error.message || '操作失败，请重试', true);
    } finally {
      await refresh();
      busy = false;
    }
  }

  function tap(action, value) {
    if (action === 'back' || action === 'more') return back();
    if (action === 'refresh') return refresh();
    if (action === 'open') return open();
    const view = manager || picker;
    if (!view || busy) return;
    if (action === 'all') {
      const choices = manager ? items.map(item => item.key) : eligible(picker);
      view.selected = new Set(view.selected.size === choices.length ? [] : choices);
    } else if (manager) {
      if (action === 'edit') { view.edit = !view.edit; view.selected.clear(); }
      if (action === 'series' && view.edit) view.selected = new Set(seriesKeys(view));
      if (action === 'delete' && view.edit) return perform(view, action, Array.from(view.selected));
      if (action === 'pause' || action === 'resume') {
        return perform(view, action, items.filter(item => action === 'pause' ? active(item) : item.status === 'paused').map(item => item.key));
      }
      if (action === 'row') {
        const item = items.find(row => row.key === value);
        if (!item) return;
        if (!view.edit) return perform(view, item.status === 'done' ? 'play' : active(item) ? 'pause' : 'resume', [value], item);
        if (!view.selected.delete(value)) view.selected.add(value);
      }
    } else if (current(picker) && !adding) {
      if (action === 'add') return add(picker);
      if (action === 'wifi') {
        picker.wifi = !picker.wifi;
        if (!picker.options.length) picker.sample = undefined;
      }
      if (action === 'pick' && !picker.selected.delete(Number(value))) picker.selected.add(Number(value));
    }
    draw();
  }

  document.addEventListener('click', event => {
    const entry = event.target.closest('[data-download]');
    if (entry && !visible()) return entry.dataset.download === 'choose' ? choose() : open();
    if (event.target === overlay && !manager) return back();
    const button = event.target.closest('[data-dl]');
    if (button && !button.disabled && overlay.contains(button)) return tap(button.dataset.dl, button.value);
  });
  overlay.addEventListener('change', event => {
    if (!current(picker) || manager || event.target.tagName !== 'SELECT') return;
    picker.height = Number(event.target.value);
    draw();
  });
  document.addEventListener('keydown', event => {
    if (!visible() || !confirmOverlay.hidden || !unlockOverlay.hidden) return;
    if (event.key === 'Escape') { event.preventDefault(); event.stopImmediatePropagation(); back(); }
    if (event.key !== 'Tab') return;
    const controls = Array.from(overlay.querySelectorAll('button:enabled,select:enabled'));
    const index = controls.indexOf(document.activeElement);
    event.preventDefault();
    controls[(index + (event.shiftKey ? -1 : 1) + controls.length) % controls.length]?.focus();
  }, true);
  function visibilityChanged() {
    clearTimeout(timer);
    if (!hidden() && (visible() || state.route === 'detail')) refresh();
  }
  // 部分 WebView 被原生播放器覆盖时只失去窗口焦点。
  document.addEventListener('visibilitychange', visibilityChanged);
  window.addEventListener('blur', () => { blurred = true; visibilityChanged(); });
  window.addEventListener('focus', () => { blurred = false; visibilityChanged(); });

  return {back, visible, refresh, lookup, open};
})();
