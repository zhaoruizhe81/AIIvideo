/**
 * 底部导航（dock）、首页启动与贴片尺寸。
 *
 * <p>2026-10-23 从 app.js 拆出。app.js 4280 行、236 个顶层声明，其中 2435 行没有
 * 一条分节线，改一处得全文搜。这里只搬**顶层函数声明** —— 它们靠提升生效，
 * 搬走不改变任何加载期行为；顶层 `const` 与立即执行的语句仍留在 app.js。
 *
 * <p>classic script，不是模块：函数仍落在同一个全局作用域里，调用点一行没动。
 * app.html 里这七块排在 app.js 之前。
 */
'use strict';

function navigateDock(tab) {
  if (state.route === 'detail') state.previous = null;
  if (tab === 'home') goHome();
  else if (tab === 'library') goLibrary();
  else goCategory(tab);
}

function tapDock(button) {
  const tab = button.dataset.nav;
  const now = performance.now();
  const route = tab === 'home' ? 'home' : tab === 'library' ? 'library' : 'category';
  const current = state.route === route && state.tab === tab;
  if (current && lastDockTap.tab === tab && now - lastDockTap.at < 320) {
    lastDockTap = { tab: '', at: 0 };
    scroll.scrollTop = 0;
    window.HGMotion?.pulse(button);
    return;
  }
  lastDockTap = { tab, at: now };
  if (current) return;
  // 不同分类共用 category 路由，只有这种切换不会触发 setRoute 的入场。
  const sibling = state.route === 'category' && route === 'category';
  navigateDock(tab);
  if (sibling) window.HGMotion?.enter();
}

function startHome() {
  goHome();
  setTimeout(() => { if (typeof autoCheckUpdate === 'function') autoCheckUpdate(); }, 4000);
}

function closeUnlock() {
  unlockOverlay.hidden = true;
  updateBackEnabled();
}

function fitFilmRows() {
  if (!content) return;
  const changes = [];
  content.querySelectorAll('.film-row').forEach(row => {
    if (row.classList.contains('continue-strip')) return;
    const columns = Math.ceil(row.children.length / 2);
    let fit = false;
    if (columns) {
      const style = getComputedStyle(row);
      const gap = parseFloat(style.columnGap) || 10;
      const padding = (parseFloat(style.paddingLeft) || 0) + (parseFloat(style.paddingRight) || 0);
      fit = columns * 106 + (columns - 1) * gap < row.clientWidth - padding - 4;
    }
    if (row.classList.contains('is-fit') !== fit) changes.push({ row, fit });
  });
  // 所有行共用一次布局，避免上一行的网格变化触发下一行同步重排。
  changes.forEach(({ row, fit }) => row.classList.toggle('is-fit', fit));
}

let filmFitFrame = null;
function scheduleFilmFit() {
  clearTimeout(filmFitTimer);
  if (filmFitFrame !== null) return;
  filmFitTimer = setTimeout(() => {
    filmFitFrame = requestAnimationFrame(() => {
      filmFitFrame = null;
      fitFilmRows();
    });
  }, 60);
}
