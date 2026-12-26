'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { distribution, summarize, table, publishedTables, memoryChart } = require('./benchmark-summary');

test('中位数按数值排序，保留偶数样本的半毫秒', () => {
  assert.equal(distribution([100, 5, 30]), '30 ms（5–100）');
  assert.equal(distribution([100, 5, 30, 21]), '25.5 ms（5–100）');
  assert.throws(() => distribution([null, 1]));
});

test('超时、无输出、进度不足和错误计入分母，耗时只取成功样本', () => {
  const runs = [];
  for (const profile of ['normal', 'slow']) {
    for (const [i, ms] of [15000, 15001, null, 200, 300].entries()) {
      const exit = { id: `bench-${profile}-${i + 1}`, episode: 1,
        positionMs: i === 3 ? 999 : 1000, error: i === 4 || profile === 'slow' };
      runs.push({ profile, exit, outputMs: ms, success: profile === 'normal' && i === 0 });
    }
  }
  const report = { scenario: 'play', n: 5, runs };
  assert.deepEqual(summarize(report), [
    ['本机起播', '成功 1/5', '15000 ms（15000–15000）'],
    ['限速起播', '成功 0/5', '无成功样本'],
  ]);
  assert.throws(() => summarize({ ...report, runs: runs.slice(1) }));
  const observe = { ...report, scenario: 'observe', runs: runs.slice(5) };
  assert.deepEqual(summarize(observe), [['限速对照（等 12 秒）', '成功 0/5', '无成功样本']]);
  assert.throws(() => summarize({ ...observe, runs }));
  runs[2].success = true;
  assert.throws(() => summarize(report), /起播判定不一致/);
});

test('切集峰值只取播放期间，保留末集未到达的实测结果', () => {
  const samples = [1024, 3072, 2048].map((pssKiB, swipes) => ({ pssKiB, swipes }));
  const swipe = { beforeKiB: 512, after5sKiB: 4096, samples, exit: { id: 'bench-normal-0', episode: 2, positionMs: 100, error: false } };
  const report = { scenario: 'swipe', n: 2, swipe };
  assert.deepEqual(summarize(report)[0], ['上滑 2 次', '退出在第 2 集，进度 100 ms', '0.5 / 1.0 / 3.0 / 2.0 / 4.0 MiB']);
  samples[1].swipes = 0;
  assert.throws(() => summarize(report));
});

test('持续播放包括起点和不足 15 秒的尾段，缺测时中止', () => {
  const samples = [10, 15025, 16012].map(elapsedMs => ({ elapsedMs, pssKiB: 1024 }));
  const soak = { samples, outputMs: 500, exit: { id: 'bench-normal-0', episode: 1, positionMs: 16100, error: false } };
  const report = { scenario: 'soak', n: 16, soak };
  assert.match(summarize(report)[0][1], /3 次采样/);
  assert.throws(() => summarize({ ...report, soak: { ...soak, exit: { ...soak.exit, id: 'old' } } }), /退出记录/);
  samples.pop();
  assert.throws(() => summarize(report));
});

test('拒绝混用两种配置或重复计入同一场景', () => {
  const root = join(__dirname, '../../../docs/benchmarks');
  const phone = join(root, 'api34-phone/cold.json');
  assert.throws(() => table([phone, join(root, 'api34-tablet/cold.json')]), /混用了设备/);
  assert.throws(() => table([phone, phone]), /场景重复/);
});

test('性能文档中的两张表与逐次记录一致', () => {
  const doc = readFileSync(join(__dirname, '../../../docs/性能基准.md'), 'utf8').replaceAll('\r\n', '\n');
  for (const result of publishedTables()) assert(doc.includes(result), `文档缺少复算结果\n${result}`);
  const files = [...doc.matchAll(/\]\((benchmarks\/[^)]+\.json)\)/g)].map(m => m[1]);
  assert.equal(new Set(files).size, 10);
  const hashes = new Set(files.map(file => {
    const report = JSON.parse(readFileSync(join(__dirname, '../../../docs', file), 'utf8'));
    return report.environment.apkSha256;
  }));
  assert.equal(hashes.size, 1, '手机、平板与重复测试必须使用同一 APK');
  assert(doc.includes([...hashes][0]), '缺少实测 APK 摘要');
});

test('README 中的耗时、起播成功次数和切集峰值与原始记录一致', () => {
  const root = join(__dirname, '../../..');
  const rows = readFileSync(join(root, 'README.md'), 'utf8').split('## 性能与兼容性')[1].split('\n## ')[0]
    .split('\n').filter(line => line.startsWith('|')).map(line => line.split('|').map(cell => cell.trim()));
  for (const [i, device] of ['api34-phone', 'api34-tablet'].entries()) {
    const get = key => rows.find(row => row[1].startsWith(key))[i + 2];
    const report = name => JSON.parse(readFileSync(join(root, 'docs/benchmarks', device, `${name}.json`), 'utf8'));
    const median = row => row[2].split('（')[0];
    assert.equal(get('欢迎页冷启动'), median(summarize(report('cold'))[0]));
    const [normal, slow] = summarize(report('play'));
    assert.equal(get('本机起播'), `${median(normal)}，${normal[1]}`);
    assert.equal(get('限速起播'), slow[1]);
    assert.equal(get('限速对照'), summarize(report('observe'))[0][1]);
    const { swipe } = report('swipe');
    const peak = (Math.max(...swipe.samples.map(s => s.pssKiB)) / 1024).toFixed(1);
    assert(get('上滑').includes(`${peak} MiB，第 ${swipe.exit.episode} 集`));
    if (device === 'api34-phone') {
      const { soak } = report('soak');
      assert.equal(get('持续播放'), `${soak.samples.length} 次采样进程一致，退出进度 ${soak.exit.positionMs / 1000} 秒`);
    } else assert.equal(get('持续播放'), '未测');
  }
});

test('内存图保留三轮上滑和一次持续播放的全部采样', () => {
  const actual = readFileSync(join(__dirname, '../../../docs/benchmarks/memory.svg'), 'utf8').replaceAll('\r\n', '\n');
  assert.equal(actual, memoryChart() + '\n');
  assert.doesNotMatch(actual, /NaN|Infinity|undefined/);
  assert.equal(actual.match(/<polyline /g).length, 4);
  assert.equal(actual.match(/<circle /g).length, 3 * 21 + 41);
});
