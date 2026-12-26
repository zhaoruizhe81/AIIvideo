#!/usr/bin/env node
'use strict';

// 离线复算一组同设备、同构建的原始记录。每个场景单独成行，避免把不同设备的样本合并。
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');

function distribution(values) {
  if (!values.length) return '无成功样本';
  assert(values.every(x => Number.isFinite(x) && x > 0), '耗时缺失或无效');
  const v = values.toSorted((a, b) => a - b);
  const mid = Math.floor(v.length / 2);
  const median = (v[mid] + v[Math.floor((v.length - 1) / 2)]) / 2;
  return `${median} ms（${v[0]}–${v.at(-1)}）`;
}

function memory(samples) {
  assert(samples.every(x => Number.isInteger(x) && x > 0), 'PSS 缺失或无效');
  return samples.map(x => (x / 1024).toFixed(1)).join(' / ') + ' MiB';
}

function checkPlaybackExit(exit) {
  assert.equal(exit.id, 'bench-normal-0', '退出记录不属于本轮播放');
  assert.equal(typeof exit.error, 'boolean');
  assert(Number.isFinite(exit.positionMs) && exit.positionMs >= 0, '退出进度无效');
}

function summarize({ scenario, n, environment, runs, swipe, soak }) {
  assert(Number.isSafeInteger(n) && n > 0);
  const rows = [];
  if (scenario === 'cold') {
    assert.equal(runs.length, n);
    assert(runs.every(r => r.webview === environment.webview && Number.isFinite(r.webFcpMs) && r.webFcpMs > 0));
    rows.push(['欢迎页冷启动', `${n} 次`, distribution(runs.map(r => r.activityToFcpMs))]);
    rows.push(['Android TotalTime', `${n} 次`, distribution(runs.map(r => r.androidTotalMs))]);
  } else if (scenario === 'play' || scenario === 'observe') {
    const profiles = scenario === 'observe' ? ['slow'] : ['normal', 'slow'];
    assert.equal(runs.length, profiles.length * n);
    for (const profile of profiles) {
      const attempts = runs.filter(r => r.profile === profile);
      assert.equal(attempts.length, n);
      const times = [];
      for (const [index, r] of attempts.entries()) {
        assert.equal(r.exit.id, `bench-${profile}-${index + 1}`);
        assert.equal(r.exit.episode, 1);
        assert.equal(typeof r.exit.error, 'boolean');
        assert(Number.isFinite(r.exit.positionMs) && r.exit.positionMs >= 0);
        assert(r.outputMs === null || Number.isSafeInteger(r.outputMs));
        const success = r.outputMs > 0 && r.outputMs <= 15000 && !r.exit.error && r.exit.positionMs >= 1000;
        assert.equal(r.success, success, `起播判定不一致 ${r.exit.id}`);
        if (success) times.push(r.outputMs);
      }
      const label = scenario === 'observe' ? '限速对照（等 12 秒）' : profile === 'slow' ? '限速起播' : '本机起播';
      rows.push([label, `成功 ${times.length}/${n}`, distribution(times)]);
    }
  } else if (scenario === 'swipe') {
    assert.equal(swipe.samples.length, n + 1);
    assert(swipe.samples.every((s, i) => s.swipes === i && Number.isSafeInteger(s.pssKiB) && s.pssKiB > 0));
    const pss = swipe.samples.map(s => s.pssKiB);
    const { episode, positionMs } = swipe.exit;
    checkPlaybackExit(swipe.exit);
    assert(Number.isInteger(episode) && episode >= 1 && episode <= n + 1);
    rows.push([`上滑 ${n} 次`, `退出在第 ${episode} 集，进度 ${positionMs} ms${swipe.exit.error ? '，播放报错' : ''}`,
      memory([swipe.beforeKiB, pss[0], Math.max(...pss), pss.at(-1), swipe.after5sKiB])]);
  } else if (scenario === 'soak') {
    assert.equal(soak.samples.length, Math.ceil(n / 15) + 1);
    const pss = soak.samples.map(s => s.pssKiB);
    checkPlaybackExit(soak.exit);
    assert.equal(soak.exit.episode, 1);
    assert(Number.isSafeInteger(soak.outputMs) && soak.outputMs > 0);
    assert(soak.samples.every((s, i) => Number.isSafeInteger(s.pssKiB) && s.pssKiB > 0 && s.elapsedMs >= Math.min(n, i * 15) * 1000 - 5
      && (!i || s.elapsedMs > soak.samples[i - 1].elapsedMs)));
    rows.push([`连续播放 ${n} 秒`, `同一进程 ${pss.length} 次采样，退出进度 ${soak.exit.positionMs} ms${soak.exit.error ? '，播放报错' : ''}`,
      memory([pss[0], Math.max(...pss), pss.at(-1)])]);
  } else throw new Error(`未知场景 ${scenario}`);
  return rows;
}

function table(files) {
  const reports = files.map(file => {
    const raw = readFileSync(file, 'utf8');
    assert(raw.trim(), `${file} 没有完整的采集结果`);
    return JSON.parse(raw);
  });
  const env = reports[0].environment;
  assert.match(env.apkSha256, /^[a-f0-9]{64}$/);
  assert(env.webview && env.android && env.size, '缺少设备信息');
  const seen = new Set();
  const rows = [];
  for (const report of reports) {
    assert.deepEqual(report.environment, env, '同一表中混用了设备或 APK');
    assert(!seen.has(report.scenario), '场景重复');
    seen.add(report.scenario);
    rows.push(...summarize(report));
  }
  return [`| Android ${env.android} · ${env.size} | 样本与结果 | 耗时中位数（范围）或 PSS |`,
    '| --- | --- | --- |', ...rows.map(row => `| ${row.join(' | ')} |`)].join('\n');
}

const root = join(__dirname, '../../../docs/benchmarks');

function publishedTables() {
  return ['api34-phone', 'api34-tablet'].map(device => {
    const scenarios = ['cold', 'play', 'observe', 'swipe'];
    if (device === 'api34-phone') scenarios.push('soak');
    return table(scenarios.map(name => join(root, device, `${name}.json`)));
  });
}

// 从逐次采样生成静态图，文档和离线核算都无需图表库。
function memoryChart() {
  const svg = [
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 520" role="img" aria-labelledby="title desc">',
    '<title id="title">应用进程 PSS 采样，单位 MiB</title>',
    '<desc id="desc">上图按上滑次数排列，含首集。下图按长播经过时间排列。折线连接实测值，未统计采样间隔内的变化。</desc>',
    '<rect width="800" height="520" rx="14" fill="#101827"/>',
    '<g font-family="sans-serif" font-size="16" fill="#d5deed">',
  ];
  function series(device, name, label, color, dash = '') {
    const report = JSON.parse(readFileSync(join(root, `api34-${device}`, `${name}.json`), 'utf8'));
    summarize(report);
    const points = report[report.scenario].samples.map(s => [s.swipes ?? s.elapsedMs / 60000, s.pssKiB / 1024]);
    return { label, color, dash, points };
  }
  function panel(top, title, unit, lines) {
    const values = lines.flatMap(s => s.points.map(p => p[1]));
    const low = Math.floor(Math.min(...values) / 5) * 5;
    const step = Math.max(1, Math.ceil((Math.max(...values) - low) / 4));
    const maxX = Math.round(Math.max(...lines.map(s => s.points.at(-1)[0])));
    const x = t => (72 + 686 * t / maxX).toFixed(2);
    const y = v => (top + 144 - 36 * (v - low) / step).toFixed(2);
    svg.push(`<text x="24" y="${top - 32}" font-size="19" font-weight="bold">${title} · PSS (MiB)</text>`);
    for (let i = 0; i <= 4; i++) {
      const tick = low + step * i;
      svg.push(`<path d="M72 ${y(tick)}h686" stroke="#344359"/><text x="60" y="${Number(y(tick)) + 5}" text-anchor="end">${tick}</text>`);
    }
    for (let i = 0; i <= 5; i++) {
      const t = i * maxX / 5;
      svg.push(`<text x="${x(t)}" y="${top + 172}" text-anchor="middle">${t}${i === 5 ? unit : ''}</text>`);
    }
    lines.forEach(({ label, color, dash, points }, i) => {
      const legendX = 310 + i * 155;
      const stroke = `stroke="${color}" stroke-width="2.5"${dash ? ` stroke-dasharray="${dash}"` : ''}`;
      svg.push(`<path d="M${legendX} ${top - 38}h28" ${stroke}/><text x="${legendX + 36}" y="${top - 32}">${label}</text>`);
      svg.push(`<polyline fill="none" ${stroke} points="${points.map(([t, v]) => `${x(t)},${y(v)}`).join(' ')}"/>`);
      for (const [t, v] of points) svg.push(`<circle cx="${x(t)}" cy="${y(v)}" r="2.7" fill="${color}"/>`);
    });
  }
  panel(66, '连续上滑', ' 次', [series('phone', 'swipe', '手机', '#60decc'),
    series('tablet', 'swipe', '平板第一轮', '#ffbc62', '8 4'), series('tablet', 'swipe-repeat', '平板第二轮', '#bbadff', '3 4')]);
  panel(320, '持续播放', ' 分钟', [series('phone', 'soak', '手机', '#60decc')]);
  return [...svg, '</g></svg>'].join('\n');
}

if (require.main === module) {
  const files = process.argv.slice(2);
  if (files[0] === '--memory-svg') console.log(memoryChart());
  else console.log(files.length ? table(files) : publishedTables().join('\n\n'));
}

module.exports = { distribution, summarize, table, publishedTables, memoryChart };
