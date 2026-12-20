'use strict';
// app.js 的 updateTailMarkup 按 phase 渲染设置页版本栏。
const updateCheck = { phase: 'idle', info: null, progress: 0, message: '' };
const updateSpeed = { pct: null, at: 0, bps: 0 };
const UPDATE_STATE_KEY = 'hgupd:phase';
const UPDATE_PROMPT_KEY = 'hgupd:prompted';
const UPDATE_STALL_MS = 600000;
let updateTimer;
let updateRequest = 0;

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
  updateCheck.progress = 0;
  Object.assign(updateSpeed, { pct: null, at: 0, bps: 0 });
  try { localStorage.removeItem(UPDATE_STATE_KEY); } catch (error) {}
}

// 只恢复有活动迹象的下载。安装器的生命周期由原生回调结束。
function trackDownload(at) {
  updateCheck.phase = 'downloading';
  try {
    localStorage.setItem(UPDATE_STATE_KEY, JSON.stringify({
      phase: 'downloading', progress: updateCheck.progress, at
    }));
  } catch (error) {}
  clearTimeout(updateTimer);
  updateTimer = setTimeout(() => {
    if (updateCheck.phase === 'downloading') finishUpdate('下载长时间没有进度，请重试。');
  }, UPDATE_STALL_MS - Math.max(0, Date.now() - at));
}

function restoreUpdatePhase() {
  try {
    const saved = JSON.parse(localStorage.getItem(UPDATE_STATE_KEY) || 'null');
    if (!saved) return;
    const at = Number(saved.at);
    if (saved.phase !== 'downloading' || !(at > Date.now() - UPDATE_STALL_MS && at <= Date.now())) {
      clearUpdateProgress();
      return;
    }
    updateCheck.progress = Math.max(0, Math.min(99, Number(saved.progress) || 0));
    trackDownload(at);
  } catch (error) { clearUpdateProgress(); }
}
restoreUpdatePhase();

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
  trackDownload(Date.now());
  renderUpdateCheck();
  try {
    // 下载可能持续数分钟，终态由校验进度和安装回调决定。
    await api('download-update', {}, 0);
  } catch (error) {
    if (request !== updateRequest || error.message === '已有更新在下载中') return;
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
    const dt = (now - updateSpeed.at) / 1000;
    if (updateSpeed.pct != null && size > 0 && dp > 0 && dt > 0.2) {
      const bps = (dp / 100) * size / dt;
      updateSpeed.bps = updateSpeed.bps ? updateSpeed.bps * 0.65 + bps * 0.35 : bps;
    }
    updateSpeed.pct = percent;
    updateSpeed.at = now;
    updateCheck.progress = percent;
    trackDownload(now);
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
