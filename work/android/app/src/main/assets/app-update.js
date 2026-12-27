'use strict';
// app.js 的 updateTailMarkup 按 phase 渲染设置页版本栏。
const updateCheck = { phase: 'idle', info: null, progress: 0, message: '' };
const updateSpeed = { pct: null, at: 0, bps: 0 };
const UPDATE_STATE_KEY = 'hgupd:phase';
const UPDATE_PROMPT_KEY = 'hgupd:prompted';
const UPDATE_STALL_MS = 600000;
let updateTimer;
let updateRequest = 0;
let progressRevision = 0;
let ownsDownload = false;

function renderUpdateCheck() {
  const tail = document.getElementById('update-check-tail');
  if (!tail) return;
  const markup = updateTailMarkup();
  if (tail.hgMarkup !== markup) {
    tail.innerHTML = markup;
    tail.hgMarkup = markup;
  }
}

function clearUpdateProgress() {
  clearTimeout(updateTimer);
  ownsDownload = false;
  updateCheck.progress = 0;
  Object.assign(updateSpeed, { pct: null, at: 0, bps: 0 });
  try { localStorage.removeItem(UPDATE_STATE_KEY); } catch (error) {}
}

function trackDownload() {
  updateCheck.phase = 'downloading';
  try {
    localStorage.setItem(UPDATE_STATE_KEY, JSON.stringify({
      phase: 'downloading', progress: updateCheck.progress, at: Date.now()
    }));
  } catch (error) {}
  clearTimeout(updateTimer);
  // 重载后原下载请求的异常只会回到旧页面，进度停更时主动核对任务是否还在。
  updateTimer = setTimeout(() => {
    if (updateCheck.phase === 'downloading') restoreUpdatePhase();
  }, ownsDownload ? UPDATE_STALL_MS : 5000);
}

async function restoreUpdatePhase() {
  if (!['idle', 'downloading'].includes(updateCheck.phase)) return;
  const request = updateRequest;
  const revision = progressRevision;
  let interrupted = updateCheck.phase === 'downloading';
  try {
    interrupted = interrupted || JSON.parse(localStorage.getItem(UPDATE_STATE_KEY) || 'null')?.phase === 'downloading';
  } catch (error) { /* 存储不可用时仍以原生任务为准。 */ }
  let result;
  try {
    result = await api('cached-update', {}, 3000);
  } catch (error) { /* 查询失败也要释放旧页面留下的进度条。 */ }
  if (request !== updateRequest || revision !== progressRevision) return;
  if (result?.downloading) {
    updateCheck.info = result;
    window.hgUpdateProgress(result.progress);
    return;
  }
  clearUpdateProgress();
  if (!interrupted) return;
  if (result) updateCheck.info = result.status === 'available' ? result : null;
  updateCheck.phase = updateCheck.info ? 'available' : 'error';
  renderUpdateCheck();
}
// app-update.js 先于 app-api.js 和 app.js 加载，等桥和页面回调均已注册。
document.addEventListener('DOMContentLoaded', restoreUpdatePhase);

// 启动检查保持静默，手动检查、下载或安装回调优先于晚到的结果。
async function autoCheckUpdate() {
  if (updateCheck.phase !== 'idle') return;
  const request = ++updateRequest;
  let result;
  try {
    result = await api('check-update', { manual: false }, 60000);
  } catch (error) { return; }
  if (request !== updateRequest || result?.status !== 'available') return;
  updateCheck.phase = 'available';
  updateCheck.info = result.available_manifest || result;
  renderUpdateCheck();
  const version = String(updateCheck.info?.version || '');
  if (!version) return;
  try {
    if (localStorage.getItem(UPDATE_PROMPT_KEY) === version) return;
    localStorage.setItem(UPDATE_PROMPT_KEY, version);
  } catch (error) {}
  toast(`发现新版本 v${version} · 设置 → 版本 里更新`);
}

async function checkAppUpdate() {
  if (['checking', 'downloading', 'ready'].includes(updateCheck.phase)) return;
  const request = ++updateRequest;
  updateCheck.phase = 'checking';
  updateCheck.message = '';
  renderUpdateCheck();
  try {
    const result = await api('check-update', { manual: true }, 60000);
    if (request !== updateRequest) return;
    if (result?.status === 'available') {
      updateCheck.phase = 'available';
      updateCheck.info = result.available_manifest || result;
    } else if (result?.status === 'current' || result?.status === 'none') {
      updateCheck.phase = 'none';
      updateCheck.info = null;
    } else {
      if (result?.available_manifest) updateCheck.info = result.available_manifest;
      finishUpdate(result?.status === 'throttled' ? '检查太频繁了，请稍后再试。' : '未能获取更新信息，请稍后再试。');
      return;
    }
  } catch (error) {
    if (request === updateRequest) finishUpdate(error.message || '检查更新失败');
    return;
  }
  renderUpdateCheck();
}

async function downloadAppUpdate() {
  if (updateCheck.phase !== 'available') return;
  const request = ++updateRequest;
  clearUpdateProgress();
  updateCheck.message = '';
  ownsDownload = true;
  trackDownload();
  renderUpdateCheck();
  try {
    // 下载可能持续数分钟，终态由校验进度和安装回调决定。
    await api('download-update', {}, 0);
  } catch (error) {
    if (request !== updateRequest) return;
    if (error.message === '已有更新在下载中') {
      ownsDownload = false;
      return restoreUpdatePhase();
    }
    finishUpdate(error.message || '下载失败，请重试。');
  }
}

function fmtSpeed(bps) {
  if (!bps || bps <= 0) return '';
  if (bps >= 1048576) return (bps / 1048576).toFixed(1) + ' MB/s';
  if (bps >= 1024) return Math.round(bps / 1024) + ' KB/s';
  return Math.round(bps) + ' B/s';
}

window.hgUpdateProgress = percent => {
  ++progressRevision;
  if (updateCheck.phase !== 'downloading') ++updateRequest;
  if (percent >= 100) {
    // 原生仅在文件关闭且摘要匹配后发送 100。
    ++updateRequest;
    clearUpdateProgress();
    updateCheck.phase = 'ready';
    updateCheck.progress = 100;
  } else {
    const now = Date.now();
    const size = Number(updateCheck.info?.size) || 0;
    const dp = percent - updateSpeed.pct;
    if (dp < 0) updateSpeed.bps = 0;
    const dt = (now - updateSpeed.at) / 1000;
    if (updateSpeed.pct != null && size > 0 && dp > 0 && dt > 0.2) {
      const bps = (dp / 100) * size / dt;
      updateSpeed.bps = updateSpeed.bps ? updateSpeed.bps * 0.65 + bps * 0.35 : bps;
    }
    updateSpeed.pct = percent;
    updateSpeed.at = now;
    updateCheck.progress = percent;
    trackDownload();
  }
  renderUpdateCheck();
};

function finishUpdate(message) {
  ++updateRequest;
  clearUpdateProgress();
  updateCheck.phase = updateCheck.info ? 'available' : (message ? 'error' : 'idle');
  updateCheck.message = message || '';
  renderUpdateCheck();
  if (message) toast(message, true);
}

window.hgUpdateFailed = () => {
  // 原生返回空文件表示候选已失效，下一次操作需要重新检查。
  updateCheck.info = null;
  finishUpdate('下载失败，请重新检查更新。');
};
window.hgUpdateInstallError = () => finishUpdate('无法拉起系统安装程序');
window.hgUpdateInstallPermissionDenied = () => finishUpdate('没有「安装未知应用」权限，请在系统设置里允许本应用');
window.hgUpdateInstallCancelled = () => finishUpdate();
