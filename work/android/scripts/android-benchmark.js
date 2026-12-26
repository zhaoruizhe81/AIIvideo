#!/usr/bin/env node
'use strict';

// 使用专用空白模拟器。只在当前 WebView 注入合成视频地址，保留原生中继、解码和手势处理。
const { execFileSync } = require('node:child_process');
const { setTimeout: wait } = require('node:timers/promises');
const assert = require('node:assert/strict');
const serial = process.env.HG_SERIAL;
const pkg = 'com.huangguo.mobile';
const port = 18765;
const [scenario, count] = process.argv.slice(2);
const defaults = { cold: 10, play: 10, swipe: 20, soak: 600, observe: 3 };
const n = Number(count || defaults[scenario]);
assert(serial && Object.hasOwn(defaults, scenario) && Number.isInteger(n) && n > 0,
  '指定 HG_SERIAL，参数为 cold|play|swipe|soak|observe [次数或持续秒数]');
assert(scenario !== 'soak' || n <= 700, '合成视频仅 720 秒，请为起播和退出留出时间');
process.env.HG_CDP_PORT ||= '9356';
assert(/^[1-9]\d{0,4}$/.test(process.env.HG_CDP_PORT) && Number(process.env.HG_CDP_PORT) <= 65535, 'HG_CDP_PORT 必须是有效端口');
process.env.HG_PKG = pkg;
function run(bin, args) {
  return execFileSync(bin, args, { encoding: 'utf8', timeout: 45000, maxBuffer: 4 * 1024 * 1024 }).trim();
}
const adb = (...args) => run('adb', ['-s', serial, ...args]);
const shell = (...args) => adb('shell', ...args);
const ui = (...args) => run(process.execPath, [require.resolve('./ui.js'), ...args]);
const evaluate = expression => JSON.parse(ui('eval', expression));
const memory = () => Number(shell('dumpsys', 'meminfo', pkg).match(/TOTAL PSS:\s+(\d+)/)[1]);
const stop = () => shell('am', 'force-stop', pkg);
const pid = () => shell('pidof', pkg);
const log = id => adb('logcat', '-d', '-v', 'epoch', '--pid=' + id, '-s', 'HG.Vlc:I', 'AIIvideo:D');

function launch() {
  stop();
  const start = shell('am', 'start', '-W', '-n', pkg + '/.MainActivity');
  assert.match(start, /Status: ok/);
  assert.match(start, /LaunchState: COLD/);
  ui('wait', '.source-welcome', '--timeout', '15000');
  const web = evaluate(`(async () => {
    for (let i = 0; i < 50 && !performance.getEntriesByName('first-contentful-paint').length; i++) {
      await new Promise(r => setTimeout(r, 50));
    }
    return { empty: HGSetup.unconfigured, visible: !!document.querySelector('.source-welcome')?.offsetHeight,
    origin: performance.timeOrigin, fcp: performance.getEntriesByName('first-contentful-paint')[0]?.startTime,
    webview: navigator.userAgent.match(/Chrome\\/([\\d.]+)/)?.[1] };
  })()`);
  assert(web.empty && web.visible && web.fcp > 0, '需要未配置源的欢迎页及 WebView 首次内容绘制事件');
  const events = adb('logcat', '-b', 'events', '-d', '-v', 'epoch', '-s', 'wm_create_activity:I');
  const event = events.split('\n').filter(line => line.includes(pkg + '/.MainActivity,')).at(-1);
  const ms = Math.round(web.origin + web.fcp - parseFloat(event) * 1000);
  assert(ms > 0 && ms < 45000, '缺少对应的 Activity 创建事件');
  return { activityToFcpMs: ms, webFcpMs: Math.round(web.fcp), androidTotalMs: Number(start.match(/TotalTime: (\d+)/)[1]), webview: web.webview };
}

async function open(profile, index, episodes = 1) {
  const id = 'bench-' + profile + '-' + index;
  const proc = pid();
  const base = `http://127.0.0.1:${port}/${profile}/${id}-`;
  const payload = { id, title: id, url: base + '1.mp4', episode: 1, index: 0, cache: 1500, decode: 'auto',
    eps: Array.from({ length: episodes }, (_, i) => i + 1) };
  const result = evaluate(`(async () => {
    window.benchLast = null;
    window.benchReader ||= HG_PLAYER.last;
    HG_PLAYER.last = async () => {
      const result = await window.benchReader();
      if (result?.session) window.benchLast = result.session;
      return result;
    };
    window.__hgNativeEpisode = (_, ep) => ({url: '${base}' + ep + '.mp4', alts: [], at: Date.now()});
    const command = 'native?payload=' + encodeURIComponent(JSON.stringify(${JSON.stringify(payload)}));
    console.log('BENCH ${id}');
    return playerCommand(command);
  })()`);
  assert.equal(result.ok, true);
  return { id, proc };
}

async function output({ id, proc }) {
  const deadline = performance.now() + 17000;
  while (performance.now() < deadline) {
    const lines = log(proc).split('\n');
    const start = lines.findLastIndex(line => line.includes('BENCH ' + id + ' @'));
    if (start >= 0) {
      const ready = lines.slice(start).find(line => line.includes('视频输出就绪'));
      if (ready) return Math.round((parseFloat(ready) - parseFloat(lines[start])) * 1000);
    }
    await wait(300);
  }
  return null;
}

async function leave({ id, proc }) {
  assert.equal(pid(), proc, '进程在播放期间更换');
  assert.match(shell('dumpsys', 'activity', 'activities'), /mResumedActivity:.*VlcPlayerActivity|topResumedActivity=.*VlcPlayerActivity/);
  shell('input', 'keyevent', 'BACK');
  const result = evaluate(`(async () => {
    for (let i = 0; i < 60 && !window.benchLast; i++) await new Promise(r => setTimeout(r, 100));
    const s = window.benchLast;
    return s && {id: s.id, episode: s.episode, positionMs: s.position, durationMs: s.duration, error: !!s.error};
  })()`);
  assert.equal(result?.id, id, '退出进度不属于当前播放请求');
  return result;
}

async function play(observe) {
  const runs = [];
  for (let i = 1; i <= n; i++) {
    // 交替先后顺序，避免每轮都由同一种网络条件承担播放器初始化开销。
    const profiles = i % 2 ? ['normal', 'slow'] : ['slow', 'normal'];
    for (const profile of observe ? ['slow'] : profiles) {
      const handle = await open(profile, i);
      const outputMs = await output(handle);
      await wait(observe ? 12000 : 3000);
      const exit = await leave(handle);
      const success = outputMs > 0 && outputMs <= 15000 && !exit.error && exit.positionMs >= 1000;
      runs.push({ profile, outputMs, success, exit });
    }
  }
  return runs;
}

async function swipe() {
  const [width, height] = shell('wm', 'size').split(': ').at(-1).split('x').map(Number);
  const x = Math.round(width / 2);
  const beforeKiB = memory();
  const handle = await open('normal', 0, n + 1);
  const samples = [];
  for (let i = 0; i <= n; i++) {
    if (i) shell('input', 'swipe', x, Math.round(height * .8), x, Math.round(height * .2), 300);
    await wait(i ? 2000 : 4000);
    assert.equal(pid(), handle.proc);
    samples.push({ swipes: i, pssKiB: memory() });
  }
  const exit = await leave(handle);
  await wait(5000);
  return { beforeKiB, samples, exit, after5sKiB: memory() };
}

async function soak() {
  const handle = await open('normal', 0);
  const outputMs = await output(handle);
  assert(outputMs > 0, '未收到视频输出事件');
  const start = performance.now();
  const samples = [];
  for (let sec = 0; ; sec = Math.min(n, sec + 15)) {
    await wait(Math.max(0, start + sec * 1000 - performance.now()));
    assert.equal(pid(), handle.proc);
    const sample = { elapsedMs: Math.round(performance.now() - start), pssKiB: memory() };
    samples.push(sample);
    if (sec === n) break;
  }
  const exit = await leave(handle);
  return { outputMs, samples, exit };
}

async function main() {
  assert.equal(shell('getprop', 'ro.kernel.qemu'), '1', '仅允许使用专用测试模拟器');
  const environment = { android: shell('getprop', 'ro.build.version.release'), api: shell('getprop', 'ro.build.version.sdk'),
    model: shell('getprop', 'ro.product.model'), abi: shell('getprop', 'ro.product.cpu.abi'),
    size: shell('wm', 'size').split(': ').at(-1), density: shell('wm', 'density').split(': ').at(-1),
    cores: Number(shell('nproc')), ramKiB: Number(shell('head', '-1', '/proc/meminfo').match(/\d+/)[0]),
    apkSha256: shell('sha256sum', shell('pm', 'path', pkg).split('package:')[1]).split(' ')[0] };
  const report = { scenario, n, environment };
  const forward = 'tcp:' + process.env.HG_CDP_PORT;
  assert(!adb('forward', '--list').split('\n').some(line => line.split(/\s+/)[1] === forward),
    `调试转发 ${forward} 已占用，请另设 HG_CDP_PORT`);
  let reversed = false;
  const immersive = shell('settings', 'get', 'secure', 'immersive_mode_confirmations');
  try {
    if (scenario !== 'cold') {
      assert((await fetch(`http://127.0.0.1:${port}/health`)).ok, '请启动 benchmark-media.py');
      adb('reverse', '--no-rebind', 'tcp:' + port, 'tcp:' + port);
      reversed = true;
      // 新建 AVD 的全屏教学遮罩会截获滑动和返回按键，结束后恢复原值。
      shell('settings', 'put', 'secure', 'immersive_mode_confirmations', 'confirmed');
    }
    report.environment.webview = launch().webview;
    if (scenario === 'cold') report.runs = Array.from({ length: n }, launch);
    if (scenario === 'soak') report.soak = await soak();
    if (scenario === 'play' || scenario === 'observe') report.runs = await play(scenario === 'observe');
    if (scenario === 'swipe') report.swipe = await swipe();
  } finally {
    // 某一项清理失败时仍要尝试其余项，保留原始采集错误。
    const cleanup = [stop];
    if (reversed) cleanup.push(
      () => adb('reverse', '--remove', 'tcp:' + port),
      () => immersive === 'null' ? shell('settings', 'delete', 'secure', 'immersive_mode_confirmations')
        : shell('settings', 'put', 'secure', 'immersive_mode_confirmations', "'" + immersive.replaceAll("'", "'\\''") + "'")
    );
    cleanup.push(() => {
      if (adb('forward', '--list').split('\n').some(line => line.startsWith(`${serial} ${forward} localabstract:webview_devtools_remote_`))) {
        adb('forward', '--remove', forward);
      }
    });
    for (const restore of cleanup) {
      try { restore(); } catch (error) { console.error('清理失败', error.message); process.exitCode = 1; }
    }
  }
  console.log(JSON.stringify(report, null, 2));
}
main().catch(error => { console.error(error); process.exitCode = 1; });
