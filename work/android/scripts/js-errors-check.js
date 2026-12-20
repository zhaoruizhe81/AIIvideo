#!/usr/bin/env node
// 回归检查本地异常日志及旧 WebView 的启动兜底。
'use strict';

const fs = require('fs');
const path = require('path');
const vm = require('vm');
// app.html 的内联脚本要按 ES5 验，见断言 13。
const acorn = require(path.resolve(__dirname, '../tools/acorn.js'));

const HERE = __dirname;

/** `--flag value` 取值。缺值就是环境问题，不要静默回落。 */
function arg(flag) {
  const index = process.argv.indexOf(flag);
  if (index < 0) return null;
  const value = process.argv[index + 1];
  if (!value || value.startsWith('--')) {
    console.error(flag + ' 后面要跟路径');
    process.exit(2);
  }
  return path.resolve(value);
}

const TARGET = arg('--file') || path.resolve(HERE, '../app/src/main/assets/js-errors.js');
const APK_HTML = arg('--html') || path.resolve(HERE, '../app/src/main/assets/app.html');
const usingSource = !process.argv.includes('--file');

const dump = process.argv.includes('--dump');

function fail(message) {
  console.error('✗ ' + message);
  process.exit(2);
}

if (!fs.existsSync(TARGET)) fail('js-errors.js 不存在: ' + TARGET);
if (!fs.existsSync(APK_HTML)) fail('app.html 不存在: ' + APK_HTML);

// 对着源码树跑的时候提醒一句：包里那份是降级后的，别以为这就验过了。
if (usingSource) {
  console.log('（对着 src/main/assets 跑。构建链上要传 --file/--html 指向生成目录）');
}

let passed = 0;
function check(name, condition, detail) {
  if (condition) {
    passed += 1;
    console.log('  ok  ' + name);
  } else {
    console.error('  FAIL ' + name + (detail ? ' — ' + detail : ''));
    process.exitCode = 1;
  }
}

/**
 * 造一个沙箱。每次都新建 —— 勾子里有会话级的计数（seen / sent / suppressed），
 * 复用同一个沙箱会让第二组断言看到第一组留下的数。
 *
 * 刻意**不给** TextEncoder：老内核没有它，走的是 encodeURIComponent 那条兜底，
 * 那条路径更该被测到。真要测两条就传 withEncoder。
 */
function makeSandbox(options = {}) {
  const listeners = Object.create(null);
  const posted = [];

  const win = {
    addEventListener(type, handler) {
      (listeners[type] = listeners[type] || []).push(handler);
    },
    AndroidHost: {},
    console: { error(prefix, json) { if (prefix === '[AIIvideo]') posted.push(JSON.parse(json)); } }
  };

  if (options.withEncoder !== false) {
    win.TextEncoder = TextEncoder;
  }

  class FakeErrorEvent {
    constructor(message, filename, lineno, colno, error) {
      this.message = message;
      this.filename = filename;
      this.lineno = lineno;
      this.colno = colno;
      this.error = error;
      this.target = null;
    }
  }

  const document = {
    getElementById() {
      return { dataset: { route: options.route === undefined ? 'home' : options.route } };
    }
  };

  const sandbox = {
    window: win,
    document,
    ErrorEvent: FakeErrorEvent,
    TextEncoder: options.withEncoder !== false ? TextEncoder : undefined,
    encodeURIComponent,
    String,
    Object,
    JSON,
    Promise,
    console: win.console
  };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(TARGET, 'utf8'), sandbox, { filename: 'js-errors.js' });

  return {
    win,
    posted,
    route: options.route,
    /** 派发一个 ErrorEvent（模拟 window.onerror）。 */
    error(message, filename, lineno, colno, error) {
      const event = new FakeErrorEvent(message, filename, lineno, colno, error);
      (listeners.error || []).forEach(handler => handler(event));
    },
    /** 派发一个资源加载错误（<img> 404 那种，target 是元素）。 */
    resourceError() {
      const event = new FakeErrorEvent('', '', 0, 0, null);
      event.target = { tagName: 'IMG' };
      (listeners.error || []).forEach(handler => handler(event));
    },
    rejection(reason) {
      (listeners.unhandledrejection || []).forEach(handler => handler({ reason }));
    },
    get hasRejectionListener() {
      return (listeners.unhandledrejection || []).length > 0;
    },
    get hasErrorListener() {
      return (listeners.error || []).length > 0;
    }
  };
}

function realError(message) {
  const error = new TypeError(message);
  // 真机上 Chrome 的 stack 第一行是 "TypeError: msg"，后面每帧一行。造得像一点。
  error.stack = 'TypeError: ' + message + '\n'
    + Array.from({ length: 40 }, (_, i) => '    at fn' + i + ' (appassets.androidplatform.net/assets/app.js:' + (100 + i) + ':9)').join('\n');
  return error;
}

function bytesOf(value) {
  return Buffer.byteLength(JSON.stringify(value), 'utf8');
}

// ── 断言 ────────────────────────────────────────────────────────────────

console.log('js-errors.js 离线回归');

// 0. 两个监听都挂上了
{
  const s = makeSandbox();
  check('挂了 error 监听', s.hasErrorListener);
  check('挂了 unhandledrejection 监听', s.hasRejectionListener);
}

// 1. 未捕获异常 → 一条 kind=js / stage=onerror 的事件
{
  const s = makeSandbox({ route: 'detail' });
  s.error('x is not a function', 'https://appassets.androidplatform.net/assets/app.js', 1234, 7, realError('x is not a function'));
  check('抛一次写一条本地日志', s.posted.length === 1, '实际 ' + s.posted.length);
  const event = s.posted[0];
  if (dump && event) console.log(JSON.stringify(event, null, 2));
  check('kind 是 js', event.kind === 'js', String(event.kind));
  check('name 是 js_error', event.name === 'js_error', String(event.name));
  check('stage 是 onerror', event.props.stage === 'onerror', String(event.props.stage));
  check('code 是构造器名', event.props.code === 'TypeError', String(event.props.code));
  check('带上了路由', event.props.route === 'detail', String(event.props.route));
  check('where 是文件名:行:列', event.props.where === 'app.js:1234:7', String(event.props.where));
  check('where 不含 origin', !String(event.props.where).includes('appassets'), String(event.props.where));
}

// 2. 约束 ①：堆栈在 trace 键上，且整条收得住预算
{
  const s = makeSandbox();
  s.error('boom', 'https://appassets.androidplatform.net/assets/app.js', 9, 1, realError('boom'));
  const event = s.posted[0];
  check('堆栈在 props.trace 上', typeof event.props.trace === 'string' && event.props.trace.length > 0);
  check('没有 props.stack', !Object.prototype.hasOwnProperty.call(event.props, 'stack'));
  check('40 帧被裁到 12 帧以内',
    (event.props.trace.match(/\n/g) || []).length <= 12,
    '实际 ' + ((event.props.trace.match(/\n/g) || []).length + 1) + ' 行');
  const size = bytesOf(event);
  check('单条日志 ' + size + ' 字节 ≤ 3800', size <= 3800);
}

// 3. 没有 TextEncoder 时也不炸，且截断仍然有效（老内核兜底路径）
{
  const s = makeSandbox({ withEncoder: false });
  s.error('中文错误「测试」', 'https://x/assets/a.js', 3, 4, realError('中文错误'.repeat(50)));
  check('没有 TextEncoder 也能记录', s.posted.length === 1);
  const trace = s.posted[0] && s.posted[0].props.trace;
  check('兜底路径下堆栈仍被裁住', typeof trace === 'string' && Buffer.byteLength(trace, 'utf8') <= 2000,
    '实际 ' + (trace ? Buffer.byteLength(trace, 'utf8') : 0) + ' 字节');
  check('没有切出替换字符', !String(trace).includes('\uFFFD'));
}

// 4. 异常只进入本地控制台，即使存在旧桥也不调用。
{
  const s = makeSandbox();
  let bridgeTouched = false;
  s.win.NativeCallbacks = { resolve() { bridgeTouched = true; }, reject() { bridgeTouched = true; } };
  s.win.AndroidHost.request = function () { bridgeTouched = true; };
  s.win.AndroidHost.reportJs = function () { bridgeTouched = true; };
  s.error('boom', 'https://x/assets/a.js', 1, 1, realError('boom'));
  check('没有回包、没有走 request 桥', bridgeTouched === false);
  check('本机记录了一条', s.posted.length === 1);
}

// 5. 日志不带源信息。
{
  const s = makeSandbox();
  s.error('boom', 'https://x/assets/a.js', 1, 1, realError('boom'));
  check('载荷里没有 source', !Object.prototype.hasOwnProperty.call(s.posted[0], 'source'));
}

// 6. rejection 的各种 reason 都不炸
{
  const s = makeSandbox({ route: 'home' });
  s.rejection(realError('async 挂了'));
  check('记录 Error 形态的 rejection',
    s.posted.length === 1 && s.posted[0].props.stage === 'unhandledrejection',
    String(s.posted[0] && s.posted[0].props.stage));

  const s2 = makeSandbox();
  s2.rejection('就是个字符串');
  check('字符串 reason 不炸', s2.posted.length === 1);
  check('字符串 reason 的 code 是 typeof',
    s2.posted[0].props.code === 'string', String(s2.posted[0].props.code));
  check('字符串 reason 的 msg 是那句话',
    s2.posted[0].props.msg === '就是个字符串', String(s2.posted[0].props.msg));

  const s3 = makeSandbox();
  s3.rejection(undefined);
  check('undefined reason 不炸', s3.posted.length === 1);
  check('undefined 有可读的 code', s3.posted[0].props.code === 'undefined');

  const s4 = makeSandbox();
  s4.rejection(null);
  check('null reason 不炸', s4.posted.length === 1);

  const s5 = makeSandbox();
  const cyclic = {};
  cyclic.self = cyclic;
  s5.rejection(cyclic);
  check('循环引用 reason 不炸', s5.posted.length === 1);
}

// 7. 资源加载失败（<img> 404）不算 JS 异常
{
  const s = makeSandbox();
  s.resourceError();
  check('图片 404 不产生 js_error', s.posted.length === 0,
    '实际发了 ' + s.posted.length + ' 条（cover.js 已经按封面失败报过一遍，这里不能重复）');
}

// 8. 防刷：同一错误连抛 30 次，只在第 1 / 10 次记录
{
  const s = makeSandbox();
  for (let i = 0; i < 30; i += 1) {
    s.error('同一个错误', 'https://x/assets/a.js', 5, 1, realError('同一个错误'));
  }
  check('30 次同错只发 2 条（第 1、10 次）', s.posted.length === 2, '实际 ' + s.posted.length);
  check('首条不带 seen', !Object.prototype.hasOwnProperty.call(s.posted[0].props, 'seen'));
  check('第 10 次带 seen=10', s.posted[1].props.seen === 10, String(s.posted[1].props.seen));
  check('第 10 次带 suppressed 计数', s.posted[1].props.suppressed === 8, String(s.posted[1].props.suppressed));
}

// 9. 会话硬上限：第 51 条起不再记录
{
  const s = makeSandbox();
  for (let i = 0; i < 200; i += 1) {
    // 每条 message 都不一样 → 每条都是首犯 → 直接撞上限
    s.error('错误 #' + i, 'https://x/assets/b.js', i, 1, realError('错误 #' + i));
  }
  check('200 条不同错误被截到 50 条', s.posted.length === 50, '实际 ' + s.posted.length);
}

// 10. AndroidHost 不在（普通浏览器里打开 app.html）时静默
{
  const s = makeSandbox();
  delete s.win.AndroidHost;
  let threw = false;
  try {
    s.error('boom', 'https://x/assets/a.js', 1, 1, realError('boom'));
    s.rejection('x');
  } catch (error) {
    threw = true;
  }
  check('没有 AndroidHost 时静默不抛', threw === false);
}

// 11. 钩子自身出错也不能把原始错误吃掉（卫兵）
{
  const s = makeSandbox();
  const log = s.win.console.error;
  s.win.console.error = function () { throw new Error('控制台异常'); };
  let threw = false;
  try {
    s.error('原始错误', 'https://x/assets/a.js', 1, 1, realError('原始错误'));
    s.win.console.error = log;
    s.error('第二条', 'https://x/assets/a.js', 2, 1, realError('第二条'));
  } catch (error) {
    threw = true;
  }
  check('控制台异常不外泄，钩子还能继续用', !threw && s.posted.length === 1 && s.posted[0].props.msg === '第二条');
}

// 12. app.html 里 js-errors.js 必须是第一个 <script>
{
  const html = fs.readFileSync(APK_HTML, 'utf8');
  const scripts = [...html.matchAll(/<script[^>]*src="([^"]+)"/g)].map(m => m[1]);
  check('app.html 引用了 js-errors.js', scripts.includes('js-errors.js'), scripts.slice(0, 3).join(', '));
  check('它是第一个外部脚本', scripts[0] === 'js-errors.js', '第一个是 ' + scripts[0]);
  // 内联 script 位置也要在它后面：head 里的主题脚本不能抢在它前面。
  const inlineAt = html.indexOf('<script>');
  const hookAt = html.indexOf('js-errors.js');
  check('排在 head 那个内联主题脚本之前', hookAt > 0 && hookAt < inlineAt,
    'inline@' + inlineAt + ' hook@' + hookAt);
}

// 13. app.html 里的内联 <script> 必须是 ES5
//
// 那块白屏兜底要照顾的正是「旧 WebView 连 app.js 都解析不了」的机器 —— 内联脚本
// 不经过 Babel（transpileAssets 只处理 .js 文件），所以它自己必须是最保守的语法。
// 这里出现一个箭头函数或者 const，兜底自己就成了新的白屏，而且是在最该说话的那种
// 机器上。按 ES5 解析，不按 ES2017：内联脚本的约定就是「引擎再老也读得动」。
{
  const html = fs.readFileSync(APK_HTML, 'utf8');
  const inline = [...html.matchAll(/<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/g)].map(m => m[1]);
  check('app.html 里有内联脚本（白屏兜底 + 主题）', inline.length >= 2, '找到 ' + inline.length + ' 段');
  let es5 = true;
  let detail = '';
  for (const code of inline) {
    try {
      acorn.parse(code, { ecmaVersion: 5, sourceType: 'script' });
    } catch (error) {
      es5 = false;
      detail = error.message.slice(0, 80);
      break;
    }
  }
  check('内联脚本全部是 ES5（兜底不能自己白屏）', es5, detail);
}


if (process.exitCode) {
  console.error('\n有断言没通过');
} else {
  console.log('\n全部 ' + passed + ' 条断言通过');
}
