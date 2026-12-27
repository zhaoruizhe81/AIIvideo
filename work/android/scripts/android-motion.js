#!/usr/bin/env node
'use strict';
// 仅在 WebView 内存中模拟已配置源和片单读取，进程重启后还原。
const {execFileSync} = require('node:child_process');
const fs = require('node:fs');
// 多轮同环境报告按轮取中位数，卡顿率按实际帧数加权。
if (process.argv[2] === '--summary') {
  const runs = process.argv.slice(3).map(file => JSON.parse(fs.readFileSync(file, 'utf8')));
  if (!runs.length) throw Error('请指定至少一份测试报告');
  const result = {runs:runs.length};
  for (const k of ['scenario','serial','env','rounds']) {
    if (runs.some(r => JSON.stringify(r[k]) !== JSON.stringify(runs[0][k]))) throw Error('测试环境不同 '+k);
    result[k] = runs[0][k];
  }
  for (const k of ['nodes','js50','js90','raf90','p50','p90','reused','frames','janky']) {
    const values = runs.map(r => r[k]).sort((a,b)=>a-b);
    if (!values.every(Number.isFinite)) throw Error('报告缺少有效指标 '+k);
    const mid = Math.floor(values.length/2);
    result[k] = ['reused','frames','janky'].includes(k) ? values.reduce((a,b)=>a+b,0) :
      (values[mid]+values[values.length-1-mid])/2;
  }
  if (!result.frames) throw Error('无有效帧');
  result.jankPercent = Number((100*result.janky/result.frames).toFixed(2));
  console.log(JSON.stringify(result,null,2));
  return;
}
const serial = process.env.HG_SERIAL;
const pkg = process.env.HG_PKG || 'com.huangguo.mobile';
const rounds = Number(process.env.HG_ROUNDS || 6);
if (!serial || !Number.isInteger(rounds) || rounds < 3 || rounds > 30) throw Error('指定 HG_SERIAL，HG_ROUNDS 范围 3 至 30');
const run = (bin, args) => execFileSync(bin, args, {encoding:'utf8', timeout:90000,
  env:{...process.env, HG_CDP_TIMEOUT:'75000'}}).trim();
const adb = (...args) => run('adb', ['-s', serial, 'shell', ...args]);
const ui = (...args) => run(process.execPath, [require.resolve('./ui.js'), ...args]);
const evaluate = fn => JSON.parse(ui('eval', `(${fn})(${rounds})`));
const launch = () => adb('am','start','-W','-n',pkg+'/.MainActivity');
const reset = () => adb('am','force-stop',pkg);
const gfx = (...args) => adb('dumpsys','gfxinfo',pkg,...args);
const baseline = process.argv[2] && JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
if (adb('getprop','ro.kernel.qemu') !== '1') throw Error('仅在测试模拟器运行，会重启应用');
reset();
try {
  launch();
  ui('wait','.source-welcome, #setup-overlay:not([hidden])','--timeout','30000');
  const env = evaluate(async () => {
    document.querySelector('#setup-overlay').hidden = true;
    document.body.classList.remove('setup-open');
    window.HGSetup.unconfigured = false;
    document.getElementById('app').classList.remove('no-source');
    const source = window.HG_SOURCE_KEY || 'hongguo';
    const fixture = JSON.stringify({source, sourceName:'回归测试', likes:[],progress:[],
      bookmarks:Array.from({length:300}, (_,i)=>({source,id:'perf-'+i,title:'测试影片 '+i}))});
    const original = api;
    api = (action,...args) => action === 'library' ? Promise.resolve(JSON.parse(fixture)) : original(action,...args);
    await goLibrary('bookmarks');
    const wait = () => new Promise(r=>setTimeout(r,600));
    goSettings(); await wait(); hgBack(); await wait();
    if (!content.querySelector('[data-open-id="perf-0"]')) throw Error('测试片单未就绪');
    window.perfWait = wait;
    return [navigator.userAgent,innerWidth,innerHeight,devicePixelRatio,matchMedia('(prefers-reduced-motion: reduce)').matches];
  });
  if (env[4]) throw Error('请在测试模拟器启用动画后复测');
  gfx('reset');
  const metrics = evaluate(async n => {
    const times = [], intervals = [];
    const card = content.querySelector('[data-open-id="perf-0"]');
    const nodes = content.getElementsByTagName('*').length;
    let reused = 0, removed = 0, last, frame;
    const tick = t => { if (last != null) intervals.push(t-last); last=t; frame=requestAnimationFrame(tick); };
    const observer = new MutationObserver(records=>{for (const r of records) removed += r.removedNodes.length;});
    observer.observe(content,{childList:true,subtree:true});
    frame=requestAnimationFrame(tick);
    try {
      for(let i=0;i<n*2;i++) {
        const start = performance.now();
        if (i%2) hgBack(); else goSettings();
        times.push(performance.now()-start);
        await perfWait();
        if (i%2) {
          const current = content.querySelector('[data-open-id="perf-0"]');
          if (!current || state.route !== 'library') throw Error('返回丢失片单');
          if (card === current) reused++;
        } else if (!content.querySelector('.settings-main')) throw Error('设置页丢失');
      }
    } finally { cancelAnimationFrame(frame); observer.disconnect(); }
    const p = (a,q)=>Number(a.sort((x,y)=>x-y)[Math.ceil(a.length*q)-1].toFixed(2));
    return {nodes,reused,removed,js50:p(times,.5),js90:p(times,.9),raf90:p(intervals,.9),rafFrames:intervals.length};
  });
  const dump = gfx();
  const read = re => {const m=dump.match(re); if(!m) throw Error(dump.slice(0,600)); return Number(m[1]);};
  const checks = evaluate(async () => {
    const first = content.querySelector('[data-open-id="perf-0"]');
    const count = () => content.querySelectorAll('[data-open-id]').length;
    const initial = count();
    scroll.scrollTop = scroll.scrollHeight;
    await perfWait();
    const expanded = count();
    const top = scroll.scrollTop;
    if (!top || (initial < 300 && expanded <= initial)) throw Error('片单滚动追加失败');
    goSettings(); await perfWait();
    const settings = content.firstElementChild;
    if (!hgPredictiveBackStart(false)) throw Error('返回预览未就绪');
    hgPredictiveBackProgress(.45); hgPredictiveBackCancel(); await perfWait();
    if (state.route !== 'settings' || document.querySelector('.back-preview')) throw Error('返回取消未复原');
    hgBack(); await perfWait();
    if (Math.abs(scroll.scrollTop-top)>2 || count()<expanded) throw Error('返回丢失滚动位置');
    const cardRetained = first === content.querySelector('[data-open-id="perf-0"]');
    goSettings();
    const settingsRetained = settings === content.firstElementChild;
    hgBack();
    const items = state.library.bookmarks.slice(0,8);
    setRoute('search'); state.query='测试'; state.search={items}; renderSearch();
    const result = content.querySelector('[data-open-id="perf-1"]');
    items[1].title='修订标题'; renderSearch();
    const searchRetained = !!result && result.isConnected && result.textContent.includes('修订标题');
    setRoute('listing'); state.listing={kind:'newest', items}; renderListing();
    const listing = content.querySelector('[data-open-id="perf-2"]');
    items[2].title='修订列表'; renderListing();
    const listingRetained = !!listing && listing.isConnected && listing.textContent.includes('修订列表');
    return {initial,expanded,cardRetained,settingsRetained,searchRetained,listingRetained};
  });
  const report = {scenario:'library300-v1',serial,env,rounds,...metrics,checks,frames:read(/Total frames rendered:\s*(\d+)/),
    janky:read(/Janky frames:\s*(\d+)/),p50:read(/50th percentile:\s*(\d+)/),p90:read(/90th percentile:\s*(\d+)/)};
  console.log(JSON.stringify(report,null,2));
  if (!report.frames) throw Error('无有效帧');
  if (process.env.HG_BASELINE !== '1' && (report.reused !== rounds || checks.initial > 48 || Object.values(checks).includes(false))) throw Error('页面复用或分批加载回退');
  if (baseline) {
    for (const k of ['scenario','serial','env','rounds']) if(JSON.stringify(report[k])!==JSON.stringify(baseline[k])) throw Error('基线环境不同 '+k);
    if (report.janky/report.frames > baseline.janky/baseline.frames + .05 || report.p50 > baseline.p50 + 16) {
      console.error('帧稳定性告警：卡顿率增加超过 5 个百分点或 Android P50 增加超过 16 毫秒，请交替复测');
    }
    if (report.reused < baseline.reused || report.nodes > baseline.nodes*1.1 || report.js50 > baseline.js50*1.25+4 || report.p90 > baseline.p90*1.3+16) throw Error('检测到回退，请同设备复测');
  }
} finally {
  try { run('adb',['-s',serial,'forward','--remove','tcp:'+(process.env.HG_CDP_PORT || 9333)]); }
  finally { reset(); launch(); }
}
