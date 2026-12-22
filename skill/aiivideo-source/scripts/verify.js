'use strict';

const path = require('node:path');
const fs = require('node:fs');

async function main() {
  const root = process.env.AII_SITES_DIR;
  if (!root || !path.isAbsolute(root)) {
    throw new Error('请用 AII_SITES_DIR 指定可信站点工作区的绝对路径。仅验证教学示例请运行 node skill/aiivideo-source/examples/check.js');
  }
  const runner = path.join(root, 'work/android/scripts/spider-check.js');
  if (!fs.existsSync(runner)) throw new Error(`缺少站点回放脚本 ${runner}`);
  const { runSpider, FIXTURES, CAPS } = require(runner);
  const [id, ...requested] = process.argv.slice(2);
  const required = requested.length ? requested : ['home', 'detail', 'play'];
  if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(id || '') || required.some(key => !CAPS.includes(key))) {
    throw new Error(`用法：node verify.js <源ID> [能力 ...]，支持 ${CAPS.join('、')}`);
  }
  const result = await runSpider(path.join(FIXTURES, 'spiders', id + '.js'), { isolate: true });
  if (result.error) throw new Error(String(result.error));
  if (result.id !== id) throw new Error(`脚本声明 ${result.id} 与文件名 ${id} 不符`);
  let failed = !result.ok;
  for (const key of new Set([...required, ...Object.keys(result.caps)])) {
    const entry = result.caps[key];
    if (!required.includes(key) && !['fail', 'error'].includes(entry.status)) continue;
    const checks = entry?.checks || [];
    const ok = entry?.status === 'pass' && checks.length > 0 && checks.every(c => c.ok);
    const reason = entry?.error || entry?.firstFailure?.label || entry?.note || entry?.status || '未配置';
    console.log(`${id} ${key} ${checks.length} 条断言，${ok ? '通过' : '未通过 ' + reason}`);
    if (!ok) failed = true;
  }
  if (failed) process.exitCode = 1;
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 2;
});
