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
        <span class="settings-seg-label">${label}</span>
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

function renderSettings() {
  const account = state.account;
  const net = proxyChip();
  const player = playerChip();
  const historyCount = asArray(state.library?.progress).length;
  const bookmarkCount = asArray(state.library?.bookmarks).length;

  content.innerHTML = `<div class="settings-page">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回我的</button>
    <h1>设置</h1>

    <section class="settings-card" aria-label="内容">
      ${settingsRow('data-source-settings="1"', 'source', '内容源', state.sourceName || '还没有源',
        state.sourceName ? (state.sourceCount > 1 ? `${state.sourceCount} 个` : '已启用') : '未配置',
        state.sourceName ? 'is-ok' : 'is-warn')}
      ${settingsRow('data-market="1"', 'market', '源市场', '点一下换一个源', '', '')}
    </section>

    <section class="settings-card" aria-label="播放与网络">
      ${settingsRow('data-proxy-settings="1"', 'proxy', '网络代理', '', net.text, net.tone)}
      ${settingsRow('data-player-settings="1"', 'player', '播放器', '', player.text, player.tone)}
    </section>

    ${appearanceSection()}

    <section class="settings-card" aria-label="账号">
      ${settingsRow('data-account-management="1"', 'account', '账号',
        account.loggedIn ? esc(account.username) : '登录后同步片单',
        account.loggedIn ? '已登录' : '登录', account.loggedIn ? 'is-ok' : '')}
    </section>

    ${updateSection()}

    ${window.__hgDebugBuild ? `<section class="settings-card" aria-label="诊断">
      ${settingsRow('data-cover-diagnostics="1"', 'storage', '封面诊断', '观测集 · 最近失败 · 冻结中', 'debug', '')}
    </section>` : ''}

    <section class="settings-card" aria-label="片单与缓存">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('library')}</span>
        <span class="settings-body"><strong>片单</strong><small>历史 ${historyCount} · 收藏 ${bookmarkCount}</small></span>
        <span class="settings-tail">
          <button type="button" class="settings-mini" data-clear="history" ${historyCount ? '' : 'disabled'}>清历史</button>
          <button type="button" class="settings-mini" data-clear="bookmarks" ${bookmarkCount ? '' : 'disabled'}>清收藏</button>
        </span>
      </div>
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('storage')}</span>
        <span class="settings-body"><strong>缓存</strong><small>目录、封面、接口响应</small></span>
        <span class="settings-tail"><button type="button" class="settings-mini" data-clear="cache">清理</button></span>
      </div>
    </section>

    <section class="settings-card is-danger" aria-label="恢复出厂设置">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('reset')}</span>
        <span class="settings-body"><strong>恢复出厂设置</strong><small>退出登录，清空内容源、代理、片单和缓存</small></span>
      </div>
      <div class="settings-row is-action">
        <button type="button" class="settings-danger-button" data-factory-reset="1">恢复出厂设置</button>
      </div>
    </section>
  </div>`;
}

/**
 * 设置页的一行。整行是一个按钮：左边类别图标，中间标题，右边状态胶囊 + 箭头。
 *
 * 这里刻意不留说明段落 —— 原来每一块都是「h2 + 三行解释 + 按钮」，一屏塞不下，
 * 用户得读三段话才知道点哪儿。状态改用胶囊（已连接 / 未配置 / 硬解）直接说结论，
 * 解释挪进 aria-label 和二级页。
 */
function settingsRow(attributes, iconName, title, sub, chip, tone) {
  return `<button type="button" class="settings-row" ${attributes}>
    <span class="settings-icon">${icon(iconName)}</span>
    <span class="settings-body"><strong>${esc(title)}</strong>${sub ? `<small>${esc(sub)}</small>` : ''}</span>
    <span class="settings-tail">${chip ? `<span class="settings-chip ${tone || ''}">${esc(chip)}</span>` : ''}${icon('chevron')}</span>
  </button>`;
}

function renderPlayerSettings() {
  const prefs = playerPrefs();
  const info = state.nativeInfo;
  // 这一页原来有四段解释（播放内核是什么、自动和软解的区别、缓存和抖动的关系、
  // 手势怎么用），一屏全是字。现在每个开关都是一条分段控件 + 一句「这样会怎样」，
  // 说明跟着当前选中项变 —— 用户读到的是后果，不是设计背景。
  const decodeHint = prefs.decode === 'sw'
    ? '所有片都走 CPU 解，最稳，但高清片更费电、更容易发热。'
    : '先试硬件解码，花屏或只有声音没画面时自动换软解。';
  const cacheHint = prefs.cache === 800 ? '起播最快，网络一抖就容易卡。'
    : prefs.cache === 3000 ? '最抗抖动，但拖进度条要等更久才出画面。'
      : '起播和抗抖动之间的折中，大多数情况够用。';
  const seg = (key, items, current) => `<div class="settings-seg-control" role="radiogroup">${items.map(([value, label]) =>
    `<button type="button" role="radio" aria-checked="${current === value}" class="settings-seg-pill ${current === value ? 'selected' : ''}" data-player-set="${key}:${value}">${label}</button>`).join('')}</div>`;

  content.innerHTML = `<div class="settings-page">
    <button type="button" class="listing-back" data-back="1">${icon('back')} 返回设置</button>
    <h1>播放器</h1>

    <section class="settings-card" aria-label="刷视频">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('play')}</span>
        <span class="settings-body"><strong>刷视频模式</strong><small>开启后点列表里的卡片进入抖音式上下滑刷视频，关闭则维持普通浏览。</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('feedMode', [['0', '关'], ['1', '开']], feedModeEnabled() ? '1' : '0')}
      </div>
    </section>

    <section class="settings-card" aria-label="解码">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('player')}</span>
        <span class="settings-body"><strong>解码方式</strong><small>${esc(decodeHint)}</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('decode', [['auto', '自动'], ['sw', '一律软解']], prefs.decode)}
      </div>
    </section>

    <section class="settings-card" aria-label="缓存">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('storage')}</span>
        <span class="settings-body"><strong>网络缓存</strong><small>${esc(cacheHint)}</small></span>
      </div>
      <div class="settings-row is-action">
        ${seg('cache', [['800', '小'], ['1500', '中'], ['3000', '大']], String(prefs.cache))}
      </div>
    </section>

    <section class="settings-card" aria-label="解码库状态">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('check')}</span>
        <span class="settings-body"><strong>解码库</strong><small>${info == null ? '正在检测…' : info.native ? '内置 VLC 可用（' + esc(info.abi || 'arm64-v8a') + '）' : '这个安装包没带本机架构的解码库'}</small></span>
        <span class="settings-tail"><span class="settings-chip ${info == null ? '' : info.native ? 'is-ok' : 'is-warn'}">${info == null ? '检测中' : info.native ? '可用' : '不可用'}</span></span>
      </div>
    </section>

    <section class="settings-card" aria-label="手势">
      <div class="settings-row is-static">
        <span class="settings-icon">${icon('play')}</span>
        <span class="settings-body"><strong>手势</strong><small>上下滑切集 · 左右滑拖进度 · 单击出控件</small></span>
      </div>
    </section>
  </div>`;
}

function goPlayerSettings() {
  if (state.route === 'player-settings') return;
  if (state.route !== 'settings') goSettings();
  state.playerReturn = captureScreen();
  setRoute('player-settings');
  renderPlayerSettings();
  // 页面先用「正在检测…」渲染出来，探测结果回来再补一次 —— 不让这一页等 so 加载。
  nativePlayerInfo().then(() => { if (state.route === 'player-settings') renderPlayerSettings(); });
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

function renderAccountManagement() {
  const account = state.account;
  content.innerHTML = `<div class="settings-page account-page"><button type="button" class="listing-back" data-back="1">${icon('back')} 返回设置</button><h1>账号管理</h1>
    ${account.loggedIn ? `<section class="account-identity"><img src="${esc(account.avatar || 'user.svg')}" alt=""><div><strong>${esc(account.username)}</strong><span>已登录应用账号</span></div></section>
      <section class="settings-account"><h2>个人资料</h2><button type="button" data-choose-avatar="1">从相册更换头像</button></section>
      <section class="settings-account"><h2>修改密码</h2><p>先验证旧密码，再设置至少 8 位的新密码。</p>
        <form id="password-form" class="password-form">
          <label for="old-password">旧密码</label><input id="old-password" type="password" autocomplete="current-password" required>
          <label for="new-password">新密码</label><input id="new-password" type="password" autocomplete="new-password" minlength="8" required>
          <label for="confirm-password">再次输入新密码</label><input id="confirm-password" type="password" autocomplete="new-password" minlength="8" required>
          <p id="password-error" class="auth-error" role="alert" hidden></p><button type="submit">确认修改</button>
        </form></section>
      <section class="settings-account"><h2>同步与登录</h2><button type="button" data-sync-now="1">立即同步片单</button><button type="button" data-logout="1" aria-live="polite">退出登录</button></section>` : `<section class="settings-account"><p>登录后可同步收藏和观看历史，并管理头像与密码。</p><button type="button" data-account-action="1">登录或注册</button></section>`}</div>`;
}

// ── 恢复出厂设置 ──────────────────────────────────────────────────────
//
// 「像刚装好一样」拆开是四件事：没有登录、没有片单、没有缓存、没有源。账号本身
// 和云端的片单不动 —— 重新登录还能拿回来。
//
// 顺序是硬要求：
//   ① 先退出登录。ParseUser 的当前用户活在**内存**里，而重启走的是 Activity 重建、
//      进程不死；MainActivity 在 onCreate 里照样能从它拿到 objectId，界面照样是
//      登录态。所以「把盘上那份账号文件删掉」不等于退出登录，必须让 logout 真的
//      跑完（这正是它排在清盘前面的原因，而不是反过来）。
//   ② 再让 Java 清盘（__source:reset）：源、片单、代理、头像、缓存目录，外加 WebView
//      的 Cookie —— HttpOnly 的 Cookie 前端看不见也删不掉，只有 CookieManager 够得着。
//      这一步又必须在①之后：清盘会把 cacheDir 端掉，而 Parse 的登录态就在那底下，
//      先清它就等于让①没得退。
//   ③ 然后清前端自己这份（localStorage 为主）。排在②之后才有效 —— 反过来的话，
//      ②里那次 cacheDir 清理正好会抽掉③还在写的文件。
//   ④ 最后重启。「配置」是 MainActivity.onCreate 那条链里读的，源没了，重进来的
//      那一屏就是「设置源」，和第一次装好打开时一模一样。
async function runFactoryReset(button) {
  const accepted = await askConfirmation('恢复出厂设置',
    '退出登录，并清掉这台设备上的收藏、观看历史、内容缓存、内容源和代理。清完会重启，回到刚装好、还没填源的样子（要重新填一次源地址）。账号本身和云端片单不受影响。',
    '确认重置');
  if (!accepted) return;

  const original = button.textContent;
  button.disabled = true;
  button.classList.add('is-loading');
  button.textContent = '正在重置…';
  try {
    // ① 退出登录。离线时 Parse 的登出要等它自己的超时，而后面三步全是本地操作，
    //    没理由陪着一起等 —— 给它封个顶：只有**明确回来了**才算退干净，超时（undefined）
    //    和报错（false）都当没退，下一次启动补（finishResetLogout）。
    let loggedOut = true;
    if (state.account.loggedIn) {
      loggedOut = await settleWithin(api('logout').then(() => true).catch(() => false), 6000) === true;
    }
    // ② Java 清盘
    await sourceCommand('reset');
    // ③ 前端存储
    await wipeWebStorage();
    // ④ 没退干净的记一笔给下一次启动（必须在③之后写），然后重启
    if (!loggedOut) {
      try { localStorage.setItem(RESET_FLAG, String(Date.now())); } catch (error) {}
    }
    toast('已恢复出厂设置，正在重启…');
    restartAfterSource(() => { location.reload(); });
  } catch (error) {
    console.log('[reset] 重置中断：' + (error.message || error));
    toast('重置没做完：' + (error.message || error), true);
    button.disabled = false;
    button.classList.remove('is-loading');
    button.textContent = original;
  }
}

/** 给一个动作封顶：到点就往下走，不管它做没做完。做没做完由调用方自己判断。 */
function settleWithin(promise, ms) {
  return Promise.race([promise, new Promise(resolve => window.setTimeout(resolve, ms))]);
}

/**
 * 前端这一侧的存储。Java 那边清的是 Cookie 和 DOM storage（见 source 桥的 reset 指令），
 * 这里把页面自己看得见的全部清空 —— 重点是 localStorage：片单、接口缓存、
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

/**
 * 上一次恢复出厂设置如果没能当场退出登录（离线时网络那一截要等超时），这里补一刀。
 * 标记读一次就删 —— 它记的是「还有件事没干完」，不是配置。
 *
 * 为什么不能省：登出没回来，内存里那个 ParseUser 就还在；Activity 重建之后界面
 * 照样是登录态、只是片单空了 —— 「恢复出厂设置」这句承诺就不成立。
 */
function finishResetLogout() {
  let pending = '';
  try { pending = localStorage.getItem(RESET_FLAG) || ''; } catch (error) {}
  if (!pending) return;
  try { localStorage.removeItem(RESET_FLAG); } catch (error) {}
  console.log('[reset] 上一次重置的登出没跑完，补一次');
  api('logout').then(setAccount).catch(() => {});
}
