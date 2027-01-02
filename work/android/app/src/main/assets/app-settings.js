'use strict';

// 外观。原来是一段说明 + 三张带副标题的卡片，现在压成一张卡里的一条分段控件：
// 三个色块本身就是说明，选中态给实心描边 + 顶部一颗小勾，不靠文字确认。
// 点一下整屏交叉淡化（setThemeMode 里的 View Transition），反馈直接落在屏幕上。
function appearanceSection() {
  const mode = themeMode();
  const choices = [['system', '跟随系统'], ['light', '浅色'], ['dark', '深色']];
  return `<section class="settings-card" aria-label="外观">
    <div class="settings-row is-static">
      <span class="settings-icon">${icon('theme')}</span>
      <span class="settings-body"><strong>外观</strong></span>
    </div>
    <div class="settings-seg" role="radiogroup" aria-label="界面主题">${choices.map(([value, label]) => `
      <button type="button" role="radio" aria-checked="${mode === value}" class="settings-seg-item ${mode === value ? 'selected' : ''}" data-theme-mode="${value}">
        <span class="theme-swatch swatch-${value}" aria-hidden="true"><i></i><b></b></span>
        <span class="settings-seg-label">${label}</span>${icon('check')}
      </button>`).join('')}</div>
  </section>`;
}

function updateSection() {
  return `<section class="settings-card" aria-label="版本与更新">
    <div class="settings-row is-static" id="update-check-area">
      <span class="settings-icon" aria-hidden="true">${icon('update')}</span>
      <span class="settings-body"><strong>版本</strong><small>${appVersion ? `v${esc(appVersion)}` : '读取中…'}</small></span>
      <span class="settings-tail" id="update-check-tail">${updateTailMarkup()}</span>
    </div>
  </section>`;
}

/**
 * 版本行右边那一格。
 *
 * <p>四种形态，宽度都控制在一颗胶囊 / 一个按钮之内，所以这一行的高度永远不变 ——
 * 整块 innerHTML 替换的话（提示句 / 进度条 / 按钮各一种高度），每换一次页面就抖一下。
 */
function updateTailMarkup() {
  const u = updateCheck;
  if (u.phase === 'downloading') {
    const pct = Math.min(100, Math.floor(u.progress));
    const speed = u.progress < 100 ? fmtSpeed(updateSpeed.bps) : '';
    return `<span class="update-progress"><span class="update-progress-bar"><i style="width:${pct}%"></i></span><small>${pct}%${speed ? ' · ' + speed : ''}</small></span>`;
  }
  if (u.phase === 'checking') return '<span class="settings-chip">检查中</span>';
  // 摘要校验通过后等待安装器。取消安装或拒绝权限时由原生回调恢复操作。
  if (u.phase === 'ready') return '<span class="settings-chip is-ok">更新包已就绪，正在打开安装程序…</span>';
  if (u.phase === 'error') {
    return `<button type="button" class="settings-mini" data-check-update="1">重试</button>`;
  }
  if (u.phase === 'available') {
    const version = esc(u.info?.version || '');
    return `<button type="button" class="settings-mini is-primary" data-download-update="1">更新到 v${version}</button>`;
  }
  if (u.phase === 'none') return '<span class="settings-chip is-ok">已是最新</span>';
  return '<button type="button" class="settings-mini" data-check-update="1">检查</button>';
}

let settingsFrame = 0;
let settingsMain;
function scheduleSettingsRefresh() {
  if (settingsFrame || state.route !== 'settings') return;
  settingsFrame = requestAnimationFrame(() => {
    settingsFrame = 0;
    if (state.route === 'settings' && !window.localDataPageOpen()) renderSettings();
  });
}

function renderSettingsKeepScroll() {
  if (!window.localDataPageOpen() && content.firstElementChild?.classList?.contains('settings-main')) {
    renderSettings();
    return;
  }
  const top = scroll.scrollTop;
  renderSettings();
  scroll.scrollTop = top;
}

function playerChip() {
  if (!state.nativeInfo) return { text:'检测中', tone:'' };
  if (!state.nativeInfo.native) return { text:'不支持', tone:'is-warn' };
  return { text:playerPrefs().decode === 'sw' ? '软解' : '硬解', tone:'is-ok' };
}

let localOperation = '';
let localPage = null;
const backupScope = '全部来源的逐集观看进度、喜欢、收藏和搜索历史';

window.localDataPageOpen = function () {
  return !!localPage && state.route === 'settings' && localPage.token === routeToken
    && localPage.parent === state.settingsReturn;
};

window.closeLocalDataPage = function () {
  if (!window.localDataPageOpen()) return false;
  const top = localPage.top;
  localPage = null;
  renderSettings();
  scroll.scrollTop = top;
  return true;
};

function openLocalDataPage() {
  if (state.route !== 'settings' || window.localDataPageOpen()) return;
  localPage = { token:routeToken, parent:state.settingsReturn, top:scroll.scrollTop };
  scroll.scrollTop = 0;
  return readLocalData();
}

async function readSearchCount() {
  await searchWrites;
  await migrateSearchHistory();
  const words = await api('search-history');
  if (!Array.isArray(words)) throw new Error('搜索历史格式有误');
  return words.length;
}

async function readLocalData() {
  if (!window.localDataPageOpen()) return;
  const page = localPage;
  if (window.HGSetup?.unconfigured) { renderSettingsKeepScroll(); return; }
  // 恢复可能先于首次读取结束，旧请求不得解锁清空按钮。
  const pending = Promise.all([refreshLibrary(), readSearchCount()]);
  page.loading = pending;
  page.legacy = null;
  page.error = '';
  page.searchCount = null;
  renderSettingsKeepScroll();
  try {
    const [loaded, count] = await pending;
    if (!loaded) throw new Error('本机记录读取失败');
    if (page.loading === pending) page.searchCount = count;
  } catch (error) {
    if (page.loading === pending) page.error = error.message || '本机记录读取失败';
  } finally {
    if (page.loading === pending) page.loading = null;
    if (page === localPage && window.localDataPageOpen()) renderSettingsKeepScroll();
  }
}

function localSourceName() {
  return state.library?.sourceName || state.sourceName || '';
}

function localReadError() {
  if (localPage.loading) return '';
  if (state.library?.source && window.HG_SOURCE_KEY && state.library.source !== window.HG_SOURCE_KEY) return '内容源已切换，请重新读取';
  return state.libraryError || localPage.error || (!state.library || !localSourceName() ? '未能读取当前内容源' : '');
}

function localCount(list) {
  if (localPage.loading || state.libraryLoading || localReadError()) return null;
  if (list === 'progress' && Number.isSafeInteger(state.library.progressCount)) return state.library.progressCount;
  return list ? state.library[list]?.length : localPage.searchCount;
}

function legacySection(disabled) {
  const count = state.library?.legacyCount;
  if (!count || window.HGSetup?.unconfigured || localCount('progress') == null) return '';
  const review = localPage.legacy;
  const labels = {bookmarks:'收藏', likes:'喜欢', progress:'观看进度', search:'搜索词'};
  const rows = review ? review.items.map((item, index) => {
    const ep = item.episode ? ` · 第 ${item.episode} 集` : '';
    const id = item.id ? ` · 编号 ${esc(item.id)}` : '';
    const date = item.at > 1000 ? ` · ${esc(new Date(item.at).toLocaleDateString())}` : '';
    return `<label class="settings-row"><input type="checkbox" data-legacy-row="${index}" ${disabled}>
      <span class="settings-body"><strong>${esc(item.title || '未命名作品')}</strong><small>${labels[item.kind]}${ep}${id}${date}</small></span></label>`;
  }).join('') : '';
  return `<section class="settings-card" aria-label="旧记录归属">
    <div class="local-heading"><strong>有 ${count} 条旧记录待确认</strong>
      <small>旧版未区分共用脚本的片库。只勾选属于「${esc(localSourceName())}」的记录，其余记录会保留，可切换内容源后再处理。</small></div>
    ${rows}<div class="local-actions">
      <button type="button" class="settings-mini" data-legacy-review ${disabled}>${review ? '收起' : '查看旧记录'}</button>
      ${review ? `<button type="button" class="settings-mini" data-legacy-claim ${disabled}>迁入所选</button>` : ''}
    </div></section>`;
}

async function reviewLegacy(claim) {
  const page = localPage, target = state.library?.source;
  const active = () => page === localPage && window.localDataPageOpen() && target === window.HG_SOURCE_KEY
    && target === state.library?.source && localCount('progress') != null;
  if (localOperation || !target || !active()) return;
  const review = page.legacy;
  if (!claim && review) {
    page.legacy = null;
    renderSettingsKeepScroll();
    return;
  }
  let keys;
  if (claim) {
    if (review?.target !== target) return;
    keys = Array.from(content.querySelectorAll('[data-legacy-row]:checked'), input => review.items[input.dataset.legacyRow].key);
    if (!keys.length) return toast('请勾选属于当前内容源的旧记录');
    const message = `将所选 ${keys.length} 条记录迁入「${localSourceName()}」。同一记录保留较新版本，最多保留最近 50 部作品和 20 条搜索词。建议先导出备份。`;
    if (!await askConfirmation('确认旧记录归属', message, '确认迁入', true)
        || localOperation || !active() || page.legacy !== review) return;
  }
  setLocalOperation(claim ? 'library-claim' : 'library-legacy');
  try {
    if (!claim) {
      const result = await api('library-legacy', {target});
      if (!active()) return;
      if (!Array.isArray(result?.items)) throw new Error('旧记录读取失败');
      page.legacy = {target, items:result.items};
      return;
    }
    const result = await api('library-claim', {target, keys}, 0);
    if (!Number.isSafeInteger(result?.moved) || result.moved < 0 || result.moved > keys.length) throw new Error('未收到迁移结果');
    if (target !== window.HG_SOURCE_KEY) return;
    hideSearchHistory();
    invalidateLibrary();
    if (window.localDataPageOpen()) await readLocalData(); else await refreshLibrary();
    if (page === localPage && window.localDataPageOpen()) {
      const kept = keys.length - result.moved;
      toast(`已迁入 ${result.moved} 条` + (kept ? `，${kept} 条因冲突或容量限制保留在旧记录中` : ''));
    }
  } catch (error) {
    if (page === localPage && window.localDataPageOpen()) toast(error.message || '旧记录处理失败', true);
  } finally { setLocalOperation(''); }
}

function localDataSection() {
  const disabled = localOperation ? 'disabled' : '';
  const rows = librarySections.concat({ tab:'search', label:'搜索历史', icon:'history' });
  const error = localReadError();
  return `<div class="settings-page settings-local">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回设置</button>
    <h1>本机数据管理</h1>
    ${window.HGSetup?.unconfigured ? `<section class="settings-card" aria-label="内容源">${settingsRow('data-add-source', 'source', '添加内容源', '添加对应的内容源后，可在这里管理观看和搜索记录。')}</section>` : `<section class="settings-card" aria-label="按内容源清空">
    <div class="local-heading"><strong>${esc(localSourceName() || '当前内容源')}</strong>
      <small>清空仅影响这个来源，其他来源的记录会保留。</small></div>
    ${error ? `<div class="local-read-error" role="alert"><span>读取失败 · ${esc(error)}</span><button type="button" class="settings-mini" data-local-retry ${disabled}>重试</button></div>`
      : localPage.loading || state.libraryLoading ? '<div class="local-message" role="status">正在读取记录…</div>' : ''}
    ${rows.map(({tab, list, label, icon: symbol}) => {
      const count = localCount(list);
      return `<div class="settings-row is-static">
        <span class="settings-icon">${icon(symbol)}</span>
        <span class="settings-body"><strong>${esc(label)}</strong>${list === 'progress' && count > state.library?.progress?.length ? '<small>含未在历史列表显示的短进度</small>' : ''}</span>
        <span class="settings-tail"><small>${count == null ? '—' : `${count} ${list ? '部' : '条'}`}</small>
          <button type="button" class="settings-mini" data-clear="${tab}" aria-label="清空${esc(label)}" ${count > 0 ? disabled : 'disabled'}>清空</button></span>
      </div>`;
    }).join('')}
    </section>`}
    ${legacySection(disabled)}
    <section class="settings-card" aria-label="备份与恢复">
      <div class="local-heading"><strong>备份与恢复</strong>
        <small>${backupScope}。明文 JSON，最大 16 MiB，请妥善保管。恢复时保留较新的记录。</small></div>
      <div class="local-actions">
        <button type="button" class="settings-mini" data-backup="export-data" ${disabled}>${localOperation === 'export-data' ? '备份中…' : '导出备份'}</button>
        <button type="button" class="settings-mini" data-backup="import-data" ${disabled}>${localOperation === 'import-data' ? '恢复中…' : '从文件恢复'}</button>
      </div>
      ${localPage.feedback ? `<div class="local-message" role="status">${esc(localPage.feedback)}</div>` : ''}
    </section>
    <section class="settings-card" aria-label="缓存">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('storage')}</span>
        <span class="settings-body"><strong>内容缓存</strong><small>目录、封面和接口响应</small></span>
        <button type="button" class="settings-mini" data-clear="cache" ${disabled}>清理</button>
      </div>
    </section>
    <section class="settings-card is-danger" aria-label="恢复出厂设置">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('reset')}</span>
        <span class="settings-body"><strong>恢复出厂设置</strong><small>删除全部内容源、离线视频、片单、搜索历史、偏好和缓存。此操作不可撤销。</small></span>
      </div>
      <div class="settings-row is-action">
        <button type="button" class="settings-danger-button" data-factory-reset="1" ${disabled}>${localOperation === 'reset' ? '正在重置…' : '恢复出厂设置'}</button>
      </div>
    </section>
  </div>`;
}

function setLocalOperation(action) {
  localOperation = action;
  if (state.route === 'settings') renderSettingsKeepScroll();
}

async function transferLocalData(action) {
  if (localOperation) return;
  const importing = action === 'import-data';
  const label = importing ? '恢复' : '备份';
  if (importing && !await askConfirmation('从备份恢复', `选择明文 JSON 备份（最大 16 MiB）。将合并${backupScope}，相同记录保留较新的版本。`, '选择文件')) return;
  if (localOperation) return;
  if (window.localDataPageOpen()) localPage.feedback = '';
  setLocalOperation(action);
  try {
    await searchWrites;
    await migrateSearchHistory();
    const result = await api(action, {}, 0);
    if (result === false) return;
    let message = label + '完成';
    if (importing) {
      if (!['added', 'updated', 'skipped'].every(key => Number.isSafeInteger(result?.[key]) && result[key] >= 0)) throw new Error('未收到恢复统计');
      message += ` · 新增 ${result.added} · 更新 ${result.updated} · 跳过 ${result.skipped}`;
      hideSearchHistory();
      invalidateLibrary();
      if (window.localDataPageOpen()) await readLocalData();
      else await refreshLibrary();
      if (state.libraryError) message += '，片单读取失败，请重试';
    } else if (result !== true) throw new Error('文件操作未完成');
    if (window.localDataPageOpen()) localPage.feedback = message;
    toast(message, importing && !!state.libraryError);
  } catch (error) {
    toast(`${label}失败：${error.message}`, true);
  } finally { setLocalOperation(''); }
}

async function clearLocalData(tab) {
  if (localOperation) return;
  const section = librarySections.find(item => item.tab === tab);
  const cache = tab === 'cache';
  const page = window.localDataPageOpen() ? localPage : null;
  const source = state.library?.source || window.HG_SOURCE_KEY;
  const allowed = () => {
    if (localOperation || source !== (state.library?.source || window.HG_SOURCE_KEY)) return false;
    if (!page) return tab === 'search' && state.route !== 'settings';
    if (page !== localPage || !window.localDataPageOpen()) return false;
    return cache || ((section || tab === 'search') && localCount(section?.list) > 0);
  };
  if (!allowed()) return;
  const label = cache ? '内容缓存' : section?.label || '搜索历史';
  const prompt = cache ? '删除缓存的目录、封面和接口响应，保留本机片单与搜索历史。' : `只删除「${localSourceName() || '当前内容源'}」的${label}，此操作不可撤销。`;
  if (!await askConfirmation('清空' + label, prompt, '清空', true) || !allowed()) return;
  setLocalOperation(tab);
  try {
    if (tab === 'search') {
      await writeSearchHistory('clear-search', {target:source});
      if (page) page.searchCount = 0;
      hideSearchHistory();
    } else if (cache) {
      await api('clear-content-cache');
      clearContentCache();
    } else if (section) {
      if (await api('clear-' + tab, {target:source}) !== true) throw new Error('记录未更新');
      if (tab === 'history' && state.library) state.library.progressCount = 0;
      invalidateLibrary(section.list);
      repaintLibrary();
      await refreshLibrary();
    }
    toast(label + '已清空');
  } catch (error) { toast(`${label}清空失败：${error.message}`, true); }
  finally { setLocalOperation(''); }
}

function renderSettings() {
  if (window.localDataPageOpen()) {
    content.innerHTML = localDataSection();
    const retry = content.querySelector('[data-local-retry]');
    if (retry) retry.onclick = readLocalData;
    const review = content.querySelector('[data-legacy-review]');
    if (review) review.onclick = () => reviewLegacy(false);
    const claim = content.querySelector('[data-legacy-claim]');
    if (claim) claim.onclick = () => reviewLegacy(true);
    return;
  }
  localPage = null;
  const player = playerChip();
  const source = state.sourceName || '扫码、导入文件或填写地址';
  const badge = state.sourceName ? (state.sourceCount > 1 ? `${state.sourceCount} 个` : '已启用') : '未配置';
  const sourceTone = state.sourceName ? 'is-ok' : 'is-warn';
  if (settingsMain && settingsMain.debug === !!window.__hgDebugBuild) {
    const page = settingsMain.node;
    mountScreen(page);
    const text = (selector, value, tone) => {
      const node = page.querySelector(selector);
      if (node.textContent !== value) node.textContent = value;
      if (tone != null && node.className !== 'settings-chip ' + tone) node.className = 'settings-chip ' + tone;
    };
    text('[data-source-settings] small', source);
    text('[data-source-settings] .settings-chip', badge, sourceTone);
    text('[data-player-settings] .settings-chip', player.text, player.tone);
    text('#update-check-area .settings-body small', appVersion ? `v${appVersion}` : '读取中…');
    const mode = themeMode();
    page.querySelectorAll('[data-theme-mode]').forEach(button => {
      const selected = button.dataset.themeMode === mode;
      button.classList.toggle('selected', selected);
      if (button.getAttribute('aria-checked') !== String(selected)) button.setAttribute('aria-checked', String(selected));
    });
    renderUpdateCheck();
    return;
  }

  content.innerHTML = `<div class="settings-page settings-main">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回我的</button>
    <h1>设置</h1>

    <section class="settings-card" aria-label="片库来源">
      ${settingsRow('data-source-settings="1"', 'source', '内容源', source, badge, sourceTone)}
      ${settingsRow('data-market="1"', 'market', '源市场', '通过清单浏览和添加内容源')}
    </section>

    <section class="settings-card" aria-label="播放与数据">
      ${settingsRow('data-player-settings="1"', 'player', '播放器', '', player.text, player.tone)}
      ${settingsRow('data-local-data="1"', 'library', '本机数据管理', '记录、备份与恢复、缓存和重置')}
    </section>

    ${appearanceSection()}

    ${updateSection()}

    ${window.__hgDebugBuild ? `<section class="settings-card" aria-label="诊断">
      ${settingsRow('data-cover-diagnostics="1"', 'storage', '封面诊断', '观测集 · 最近失败 · 冻结中', 'debug', '')}
    </section>` : ''}

  </div>`;
  content.querySelector('[data-local-data]').onclick = openLocalDataPage;
  if (content.firstElementChild?.classList?.contains('settings-main')) {
    settingsMain = {node:content.firstElementChild, debug:!!window.__hgDebugBuild};
  }
}

function settingsRow(attributes, iconName, title, sub, chip, tone) {
  return `<button type="button" class="settings-row" ${attributes}>
    <span class="settings-icon">${icon(iconName)}</span>
    <span class="settings-body"><strong>${esc(title)}</strong>${sub ? `<small>${esc(sub)}</small>` : ''}</span>
    <span class="settings-tail">${chip ? `<span class="settings-chip ${tone || ''}">${esc(chip)}</span>` : ''}${icon('chevron')}</span>
  </button>`;
}

function feedPreferencesSection(feed, seg) {
  if (!feed.source) return '<p class="settings-form-hint">添加内容源后可设置省流量、首页排序和关键词过滤。</p>';
  const option = (key, symbol, name, hint) => `<div class="settings-row feed-option">
    <span class="settings-icon">${icon(symbol)}</span>
    <span class="settings-body"><strong>${name}</strong><small>${hint}</small></span>
    ${seg(key, name, [['0', '关'], ['1', '开']], feed[key] ? '1' : '0', 'data-feed-set')}
  </div>`;
  return `${option('dataSaver', 'update', '省流量', '减少下一部的预加载。')}
    ${option('homeSort', 'heart', '首页偏好排序', '未看优先，再按喜欢和收藏排序。搜索顺序不变。')}
    <label class="settings-row is-static" for="feed-keywords">
      <span class="settings-icon">${icon('library')}</span>
      <span class="settings-body"><strong>关键词过滤</strong><small id="feed-keywords-hint">跳过片名含这些词的作品。手动点选仍可播放。多个词用逗号分隔。</small></span>
    </label>
    <div class="settings-form">
      <input id="feed-keywords" type="text" maxlength="256" autocomplete="off" spellcheck="false"
        aria-label="关键词过滤" aria-describedby="feed-keywords-hint" placeholder="预告，花絮" value="${esc(feed.keywords)}">
    </div>
    <p class="settings-form-hint">以上三项仅保存在本机，按内容源分别生效。</p>`;
}

function bindFeedPreferences(source) {
  const input = content.querySelector('#feed-keywords');
  if (!input) return;
  const save = patch => {
    if (window.HGFeedPrefs.save(source, patch)) return true;
    toast('刷视频偏好未保存，请检查当前内容源和本机存储', true);
    return false;
  };
  input.oninput = () => save({keywords:input.value});
  content.querySelectorAll('[data-feed-set]').forEach(button => {
    button.onclick = () => {
      const [key, value] = button.dataset.feedSet.split(':');
      if (!save({[key]:value === '1'})) return;
      button.parentElement.querySelectorAll('button').forEach(choice => {
        choice.classList.toggle('selected', choice === button);
        choice.setAttribute('aria-checked', String(choice === button));
      });
    };
  });
}

function playerCapabilityMarkup(info) {
  return `<span class="settings-icon">${icon('check')}</span>
    <span class="settings-body"><strong>解码库</strong><small>${info == null ? '正在检测…' : info.native ? '内置 VLC 可用（' + esc(info.abi || 'arm64-v8a') + '）' : '这个安装包没带本机架构的解码库'}</small></span>
    <span class="settings-tail"><span class="settings-chip ${info == null ? '' : info.native ? 'is-ok' : 'is-warn'}">${info == null ? '检测中' : info.native ? '可用' : '不可用'}</span></span>`;
}

function renderPlayerSettings() {
  const prefs = playerPrefs();
  const feed = window.HGFeedPrefs.read();
  // 这一页原来有四段解释（播放内核是什么、自动和软解的区别、缓存和抖动的关系、
  // 手势怎么用），一屏全是字。现在每个开关都是一条分段控件 + 一句「这样会怎样」，
  // 说明跟着当前选中项变 —— 用户读到的是后果，不是设计背景。
  const decodeHint = prefs.decode === 'sw'
    ? '所有片都走 CPU 解，最稳，但高清片更费电、更容易发热。'
    : '先试硬件解码，花屏或只有声音没画面时自动换软解。';
  const cacheHint = prefs.cache === 800 ? '起播最快，网络一抖就容易卡。'
    : prefs.cache === 3000 ? '最抗抖动，但拖进度条要等更久才出画面。'
      : '起播和抗抖动之间的折中，大多数情况够用。';
  const seg = (key, name, items, current, attr = 'data-player-set') => `<div class="settings-seg-control" role="radiogroup" aria-label="${name}">${items.map(([value, label]) =>
    `<button type="button" role="radio" aria-checked="${current === value}" class="settings-seg-pill ${current === value ? 'selected' : ''}" ${attr}="${key}:${value}">${label}</button>`).join('')}</div>`;

  content.innerHTML = `<div class="settings-page">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回设置</button>
    <h1>播放器</h1>

    <section class="settings-card" aria-label="刷视频">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('play')}</span>
        <span class="settings-body"><strong>刷视频模式</strong><small>开启后，点列表里的影片直接播放，上下滑动切换影片。</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('feedMode', '刷视频模式', [['0', '关'], ['1', '开']], feedModeEnabled() ? '1' : '0')}
      </div>
      ${feedPreferencesSection(feed, seg)}
    </section>

    <section class="settings-card" aria-label="解码">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('player')}</span>
        <span class="settings-body"><strong>解码方式</strong><small>${esc(decodeHint)}</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('decode', '解码方式', [['auto', '自动'], ['sw', '一律软解']], prefs.decode)}
      </div>
    </section>

    <section class="settings-card" aria-label="缓存">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('storage')}</span>
        <span class="settings-body"><strong>网络缓存</strong><small>${esc(cacheHint)}</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('cache', '网络缓存', [['800', '小'], ['1500', '中'], ['3000', '大']], String(prefs.cache))}
      </div>
    </section>

    <section class="settings-card" aria-label="解码库状态">
      <div class="settings-row is-static" data-player-capability>${playerCapabilityMarkup(state.nativeInfo)}</div>
    </section>

    <section class="settings-card" aria-label="手势">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('play')}</span>
        <span class="settings-body"><strong>手势</strong><small>上下滑切集 · 左右滑拖进度 · 单击出控件</small></span>
      </div>
    </section>
  </div>`;
  if (feed.source) bindFeedPreferences(feed.source);
}

function goPlayerSettings() {
  if (state.route === 'player-settings') return;
  if (state.route !== 'settings') goSettings();
  state.playerReturn = captureScreen();
  setRoute('player-settings');
  renderPlayerSettings();
  // 探测完成时只更新状态行，避免打断关键词输入和中文输入法组词。
  const token = routeToken;
  nativePlayerInfo().then(info => {
    if (token !== routeToken || state.route !== 'player-settings') return;
    const row = content.querySelector('[data-player-capability]');
    if (row) row.innerHTML = playerCapabilityMarkup(info);
  });
}

// ── 封面诊断（方案 §4.5，2026-10-31）─────────────────────────────────
//
// 只回答一个问题：「此刻为什么没封面」。三块数据全来自 cover-diag 桥：
// 观测集（哪些主机裸拉成功过、还信不信）、最近 20 条失败、冻结中的主机和剩余秒数。
// 入口只在 debug 构建渲染（window.__hgDebugBuild，见 renderSettings）——
// release 用户的界面上没有这一行，但桥命令本身两边的包都有（排障时可以 CDP 直调）。
let coverDiagTimer = null;

function goCoverDiagnostics() {
  if (state.route === 'cover-diagnostics') return;
  if (state.route !== 'settings') goSettings();
  state.coverDiagReturn = captureScreen();
  setRoute('cover-diagnostics');
  renderCoverDiagnostics();
  refreshCoverDiagnostics();
  // 冻结剩余秒数会走，5 秒刷一轮足够看。离开页面由下一个 tick 自己收掉。
  if (!coverDiagTimer) {
    coverDiagTimer = setInterval(() => {
      if (state.route !== 'cover-diagnostics') { clearInterval(coverDiagTimer); coverDiagTimer = null; return; }
      refreshCoverDiagnostics();
    }, 5000);
  }
}

function refreshCoverDiagnostics() {
  api('cover-diag').then(data => {
    state.coverDiag = data;
    if (state.route === 'cover-diagnostics') renderCoverDiagnostics();
  }).catch(error => {
    state.coverDiag = { error: error.message || '诊断数据拿不到' };
    if (state.route === 'cover-diagnostics') renderCoverDiagnostics();
  });
}

function renderCoverDiagnostics() {
  const data = state.coverDiag || {};
  const now = Date.now();
  const observations = asArray(data.observations);
  const failures = asArray(data.recentFailures);
  const frozen = asArray(data.frozenHosts);
  const observationRows = observations.length ? observations.map(one => {
    const trusted = Boolean(one.trusted);
    const age = Math.max(0, Math.round((now - Number(one.lastSeenAt || 0)) / 60000));
    return `<div class="settings-row is-static"><span class="settings-body"><strong>${esc(one.host || '?')}</strong>
      <small>成功 ${Number(one.ok || 0)} · 失败 ${Number(one.fail || 0)} · ${age} 分钟前命中</small></span>
      <span class="settings-tail"><span class="settings-chip ${trusted ? 'is-ok' : 'is-warn'}">${trusted ? 'B 观测信任' : 'C 降级待验证'}</span></span></div>`;
  }).join('') : '<div class="settings-row is-static"><span class="settings-body"><small>还没有观测记录 —— 名单内的封面不会进观测集，这是正常的。</small></span></div>';
  const failureRows = failures.length ? failures.map(line => {
    const parts = String(line).split('\t');
    const at = Number(parts[0]) ? new Date(Number(parts[0])).toLocaleTimeString() : '?';
    return `<div class="cover-diag-failure"><span class="cover-diag-time">${esc(at)}</span><span>${esc(parts.slice(1).join(' ') || line)}</span></div>`;
  }).join('') : '<div class="settings-row is-static"><span class="settings-body"><small>最近没有失败。</small></span></div>';
  const frozenRows = frozen.length ? frozen.map(one => {
    const left = Math.max(0, Math.ceil((Number(one.until || 0) - now) / 1000));
    return `<div class="settings-row is-static"><span class="settings-body"><strong>${esc(one.host || '?')}</strong><small>网络类失败后的 45 秒冻结</small></span>
      <span class="settings-tail"><span class="settings-chip is-warn">剩 ${left}s</span></span></div>`;
  }).join('') : '<div class="settings-row is-static"><span class="settings-body"><small>没有冻结中的主机。</small></span></div>';
  content.innerHTML = `<div class="settings-page">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回设置</button>
    <h1>封面诊断</h1>
    ${data.error ? `<section class="settings-card is-danger"><div class="settings-row is-static"><span class="settings-body"><strong>诊断数据拿不到</strong><small>${esc(data.error)}</small></span></div></section>` : ''}
    <section class="settings-card" aria-label="观测集">
      <div class="settings-row is-static"><span class="settings-body"><strong>观测集</strong><small>裸拉成功进来的图床主机（B 档），上限 32 条、7 天未命中过期</small></span></div>
      ${observationRows}
    </section>
    <section class="settings-card" aria-label="冻结中">
      <div class="settings-row is-static"><span class="settings-body"><strong>冻结中的主机</strong><small>一次失败冻结 45 秒，期满自动重试</small></span></div>
      ${frozenRows}
    </section>
    <section class="settings-card" aria-label="最近失败">
      <div class="settings-row is-static"><span class="settings-body"><strong>最近失败</strong><small>最多 20 条，新在前（本地记录，不上报）</small></span></div>
      <div class="cover-diag-failures">${failureRows}</div>
    </section>
  </div>`;
}

async function runFactoryReset() {
  if (localOperation || !window.localDataPageOpen()) return;
  const page = localPage;
  const accepted = await askConfirmation('恢复出厂设置',
    '将删除全部内容源、下载任务、离线视频、观看历史、喜欢、收藏、搜索历史、偏好和缓存。重启后需要重新配置内容源。',
    '确认重置', true);
  if (!accepted || localOperation || page !== localPage || !window.localDataPageOpen()) return;
  setLocalOperation('reset');
  try {
    await sourceCommand('reset');
    await wipeWebStorage();
    toast('已恢复出厂设置，正在重启…');
    restartAfterSource(() => { location.reload(); }, '正在重新启动');
  } catch (error) {
    console.log('[reset] 重置中断：' + (error.message || error));
    toast('重置没做完：' + (error.message || error), true);
    setLocalOperation('');
  }
}

/**
 * 前端这一侧的存储。Java 那边清的是 Cookie 和 DOM storage（见 source 桥的 reset 指令），
 * 这里把页面自己看得见的全部清空 —— 重点是 localStorage：接口缓存、
 * 首页骨架屏、缓存作用域、倍速档位，全在它里面。
 *
 * Cache Storage 和 IndexedDB 现在没人用，但「像刚装好一样」要成立，就不能按
 * 「我猜没用到」来清；两个 API 在某些 WebView 上会缺席，各自包一层。
 */
async function wipeWebStorage() {
  try { localStorage.clear(); } catch (error) {}
  try { sessionStorage.clear(); } catch (error) {}
  try {
    document.cookie.split(';').forEach(item => {
      const name = item.split('=')[0].trim();
      if (name) document.cookie = name + '=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
    });
  } catch (error) {}
  try { await Promise.all((await caches.keys()).map(name => caches.delete(name))); } catch (error) {}
  try {
    const databases = await indexedDB.databases();
    (databases || []).forEach(db => { if (db && db.name) indexedDB.deleteDatabase(db.name); });
  } catch (error) {}
}
