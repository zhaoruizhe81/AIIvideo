// 真网验证：age_ 密文 → 真播放地址。
//
// 这是**独立于 spider 的第二份实现**，故意不复用 agedm.js 里的代码 ——
// 两边都对上，才说明协议本身是对的，而不是同一处错误抄了两遍。
//
// 用法：
//   node unpack.cjs                      # 先解出 khd.wasm
//   node resolve.cjs                     # 默认 20260293 第 1 集
//   node resolve.cjs 20250250 3          # 指定 id 和集号
//   node resolve.cjs 20260293 1 xigua    # 指定线路
'use strict';

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const vm = require('vm');

const HERE = __dirname;
const JX_SITE = 'yyds.wuzhoupai.com';
const JX_PORT = '8443';
const JX_BASE = 'https://' + JX_SITE + ':' + JX_PORT;
const JX_REF = 'https://www.agedm.io/';
const JX_UA = 'Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) '
  + 'AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148';
const CODE_OK = 10;
const CODE_EXPIRED = 7;

const API = 'https://api.agedm.io';

// ── 内嵌 wasm 的沙箱 ────────────────────────────────────────────────
//
// 关键：wasm 会把 location.hostname 和 UA 拌进密钥派生。宿主页的真实环境
// （appassets.androidplatform.net + Android UA）只能拿到 Code=6 的广告片，
// 所以这里必须伪造解析页的身份。
function makeSandbox() {
  // 普通对象 + 把内置构造器全部显式挂上去 —— 跟 spider 里的沙箱一模一样。
  // 这是唯一验证过的形状：wasm 的 syscall/js 会通过 js.Global() 拿 Object / Array /
  // Reflect / JSON 去建对象和取属性，缺一个就 panic 或静默返回空串。
  // 用 vm.createContext 反而会踩「内建是隐式的、js.Global() 拿不到」的坑。
  const metaIds = ['', ''];
  const sb = {
    location: {
      href: JX_BASE + '/', host: JX_SITE + ':' + JX_PORT, hostname: JX_SITE,
      protocol: 'https:', port: JX_PORT, origin: JX_BASE,
      pathname: '/', search: '', hash: ''
    },
    navigator: { userAgent: JX_UA, language: 'zh-CN' },
    document: {
      domain: JX_SITE, referrer: JX_REF, cookie: '', title: '', URL: '',
      querySelector: function (sel) {
        // wasm 读的是 `.id`，不是 getAttribute('id')。给成后者会静默拿到空串。
        const id = /viewport/i.test(sel) ? metaIds[1] : metaIds[0];
        return { id: id, getAttribute: function () { return id; }, attr: function () { return id; } };
      },
      querySelectorAll: function () { return []; },
      getElementById: function () { return null; },
      createElement: function () { return {}; },
      addEventListener: function () {}
    },
    console: console,
    setTimeout: setTimeout, clearTimeout: clearTimeout,
    performance: performance,
    TextEncoder: TextEncoder, TextDecoder: TextDecoder,
    crypto: { getRandomValues: function (a) { return crypto.randomFillSync(a); } },
    Reflect: Reflect, Math: Math, Date: Date, JSON: JSON,
    Object: Object, Array: Array, Error: Error, String: String, Number: Number,
    Uint8Array: Uint8Array, Int8Array: Int8Array, Uint32Array: Uint32Array,
    DataView: DataView, ArrayBuffer: ArrayBuffer, WebAssembly: WebAssembly,
    Promise: Promise, Symbol: Symbol, Map: Map, Set: Set,
    __metaIds: metaIds
  };
  sb.window = sb;
  sb.self = sb;
  sb.top = sb;
  sb.globalThis = sb;
  return sb;
}

let memoryRef = null;

function installGlue(sb) {
  const src = fs.readFileSync(path.join(HERE, 'khd.js'), 'utf8');
  // TinyGo 胶水在文件开头，到 `})();` 结束。取到函数体为止（不含外层的
  // `(() => {` 和 `})();`），再把函数体原样当成 `function (global) { ... }` 执行。
  const cut = src.indexOf('\n})();');
  if (cut < 0) throw new Error('khd.js 结构变了：找不到胶水的结尾 })();');
  let body = src.slice(0, cut);
  const open = body.indexOf('{');
  body = body.slice(open + 1);

  // 关键：用 new Function 而不是 vm.runInThisContext。
  //
  // runInThisContext 里胶水能摸到 node 的真 require / process / module，于是
  // 它走「Node CLI」那条分支（装真 fs、真 process），跟 WebView 里的语义不同 ——
  // 实测后果是 wasm 的 hxm_decrypt 直接原样返回输入，不报错也不解密，极难查。
  // new Function 的作用域里没有 require，胶水就落到它自带的假 fs / 假 process
  // 分支上，跟浏览器里跑一模一样。
  const factory = new Function('global', body);
  factory(sb);

  const Go = sb._v4772b8c995;
  if (typeof Go !== 'function') throw new Error('胶水没把 Go 类挂到沙箱上');
  const go = new Go();
  go.importObject.env['syscall/js.finalizeRef'] = function () {};
  // fd_write 是 Go 的 stderr —— panic 信息全在这里，别静默吞掉。
  go.importObject.wasi_snapshot_preview1.fd_write = function (fd, iovsPtr, iovsLen, nwrittenPtr) {
    try {
      const mem = new DataView(memoryRef.exports.memory.buffer);
      const dec = new TextDecoder();
      let out = '';
      for (let i = 0; i < iovsLen; i++) {
        const base = mem.getUint32(iovsPtr + i * 8, true);
        const len = mem.getUint32(iovsPtr + i * 8 + 4, true);
        out += dec.decode(new Uint8Array(memoryRef.exports.memory.buffer, base, len));
      }
      if (out) process.stderr.write('[wasm] ' + out);
      mem.setUint32(nwrittenPtr, out.length, true);
    } catch (e) { /* 拿不到 memory 就算了 */ }
    return 0;
  };
  return go;
}

async function bootWasm() {
  const sb = makeSandbox();
  const go = installGlue(sb);
  const bytes = fs.readFileSync(path.join(HERE, 'khd.wasm'));
  const mod = await WebAssembly.instantiate(bytes, go.importObject);
  memoryRef = mod.instance;
  go.run(mod.instance);   // 不能 await —— 返回的 Promise 永不 resolve（Go 事件循环）
  const deadline = Date.now() + 8000;
  while (Date.now() < deadline) {
    if (typeof sb.hxm_encrypt === 'function' && typeof sb.hxm_decrypt === 'function'
      && typeof sb.hxm_aesencrypt === 'function' && typeof sb.hxm_aesdecrypt === 'function') {
      return sb;
    }
    await new Promise(function (r) { setTimeout(r, 20); });
  }
  throw new Error('8 秒内 wasm 没注册出四个 hxm_* 函数');
}

// ── 纯 JS 的 md5 与 AES-128-CBC（只解不加密，够用）────────────────────
function md5hex(s) {
  return crypto.createHash('md5').update(s, 'utf8').digest('hex');
}

function aesCbcDecrypt(hexCipher, md5) {
  const d = crypto.createDecipheriv(
    'aes-128-cbc',
    Buffer.from(md5.slice(0, 16), 'latin1'),
    Buffer.from(md5.slice(16, 32), 'latin1')
  );
  return Buffer.concat([
    d.update(Buffer.from(hexCipher, 'hex')),
    d.final()
  ]).toString('latin1');
}

// ── protobuf（只认字段 1 / 2 / 3 / 4 / 5）─────────────────────────────
function pbVarint(buf, p) {
  let r = 0;
  let s = 0;
  for (;;) {
    const b = buf[p++];
    r |= (b & 0x7f) << s;
    s += 7;
    if (!(b & 0x80)) return [r >>> 0, p];
  }
}

function pbDecode(buf) {
  const out = {};
  let p = 0;
  while (p < buf.length) {
    let tag;
    [tag, p] = pbVarint(buf, p);
    const field = tag >>> 3;
    const wire = tag & 7;
    if (wire === 0) {
      let v;
      [v, p] = pbVarint(buf, p);
      out[field] = v;
    } else if (wire === 2) {
      let len;
      [len, p] = pbVarint(buf, p);
      out[field] = buf.slice(p, p + len).toString('utf8');
      p += len;
    } else {
      break;
    }
  }
  return out;
}

function pbEncodeParams(params) {
  const body = Buffer.from(params, 'utf8');
  const head = [];
  let n = body.length;
  while (n > 127) { head.push(128 | (n & 127)); n >>>= 7; }
  head.push(n);
  return Buffer.concat([Buffer.from([0x0a]), Buffer.from(head), body]);   // 字段 1
}

// ── 解析页 ──────────────────────────────────────────────────────────
function varOf(html, key) {
  const m = new RegExp('var\\s+' + key + '\\s*=\\s*"([^"]*)"').exec(html);
  return m ? m[1] : '';
}

async function fetchParsePage(token) {
  const res = await fetch(JX_BASE + '/?url=' + token, {
    headers: { 'user-agent': JX_UA, referer: JX_REF }
  });
  const html = await res.text();
  if (html.indexOf('var Vurl') < 0) {
    throw new Error('解析页没给 Vurl（' + res.status + '，' + html.length + ' 字节）'
      + '—— 要么 token 废了，要么漏了 Referer');
  }
  const ids = [];
  const re = /<meta[^>]*id="([^"]+)"/g;
  let m;
  while ((m = re.exec(html)) !== null) ids.push(m[1]);
  // 页面里是 `'Id': "…"` —— 单引号包键名。写成 /"Id":/ 会静默匹配不到，
  // PlayConfig.Id 留空，wasm 的 hxm_decrypt 于是解出一串乱码而不是地址。
  const playId = (/'Id'\s*:\s*"([^"]+)"/.exec(html) || [])[1] || '';
  return {
    Vurl: varOf(html, 'Vurl'),
    Time: varOf(html, 'Time'),
    Version: varOf(html, 'Version'),
    Api: varOf(html, 'Api'),
    Domain: varOf(html, 'Domain'),
    Ref: varOf(html, 'Ref'),
    Ticket: varOf(html, 'Ticket'),
    PlayId: playId,
    metaIds: ids
  };
}

// ── 主链路 ──────────────────────────────────────────────────────────
async function resolveToken(sb, token) {
  if (token.indexOf('age_') !== 0) throw new Error('不是 age_ 密文：' + token.slice(0, 20));
  const page = await fetchParsePage(token);

  sb.Domain = page.Domain;
  sb.Host = page.Domain;
  sb.Vurl = page.Vurl;
  sb.Time = page.Time;
  sb.Version = page.Version;
  sb.Api = page.Api;
  sb.Ticket = page.Ticket;
  sb.Ref = page.Ref;
  sb.PlayConfig = { Id: page.PlayId, Title: '云解析', Url: page.Vurl };
  sb.document.referrer = JX_REF;
  sb.__metaIds[0] = page.metaIds[0] || '';
  sb.__metaIds[1] = page.metaIds[1] || '';

  const body = {
    url: sb.hxm_encrypt(page.Vurl),
    wap: '1',
    ios: '1',
    host: page.Domain,
    referer: page.Ref,
    time: page.Time
  };
  const Params = sb.hxm_aesencrypt(JSON.stringify(body)).toUpperCase();
  const uuid = crypto.randomUUID();
  const Sign = sb.hxm_aesencrypt(
    page.Domain + ' | ' + uuid + ' | ' + page.Time + ' | ' + page.Version + ' | ' + Params
  ).toUpperCase();

  const res = await fetch(page.Api + '/report-uuid/' + uuid, {
    method: 'POST',
    headers: {
      'user-agent': JX_UA,
      referer: JX_REF,
      'Content-Type': 'application/x-protobuf',
      'Accept': 'application/x-protobuf',
      'Video-Parse-Time': page.Time,
      'Video-Parse-Version': page.Version,
      'Video-Parse-Sign': Sign,
      'Video-Parse-Ticket': page.Ticket
    },
    body: pbEncodeParams(Params)
  });
  const msg = pbDecode(Buffer.from(await res.arrayBuffer()));

  const code = msg[4];
  if (code === CODE_EXPIRED) throw new Error('页面已过期（Code=7）');
  if (!msg[5]) throw new Error('响应里没有 Data（Code=' + code + '）');

  const material = code === CODE_OK
    ? String(code) + (page.metaIds[0] + page.metaIds[1]).replace('viewport', '') + msg[2] + msg[3]
    : String(code) + msg[2] + msg[3];

  const s1 = aesCbcDecrypt(msg[5], md5hex(material));
  const s2 = sb.hxm_aesdecrypt(s1);
  if (!s2) throw new Error('wasm 解密返回空串（Code=' + code + '）');
  const info = JSON.parse(s2);

  let url = info.url;
  if (code === CODE_OK) {
    const plain = String(sb.hxm_decrypt(info.url) || '');
    // 实测返回两种形态：`随机串|明文|时间戳`（带管道）和裸明文（不带管道）。
    // 只认带管道的那种会把裸明文丢掉、把密文原样当地址交出去。
    if (plain) {
      const parts = plain.split('|');
      url = parts.length >= 2 && parts[1] ? parts[1] : plain;
    }
  }
  return {
    url: decodeURIComponent(url),
    code: code,
    type: info.type,
    player: info.player
  };
}

// ── 入口 ────────────────────────────────────────────────────────────
async function main() {
  const aid = process.argv[2] || '20260293';
  const ep = parseInt(process.argv[3] || '1', 10);
  const wantLine = process.argv[4] || '';

  const detail = await fetch(API + '/v2/detail/' + aid).then(function (r) { return r.json(); });
  const video = detail.video || {};
  const playlists = video.playlists || {};
  const lines = Object.keys(playlists);
  console.log('片名  ' + (video.name || '?') + '   共 ' + lines.length + ' 条线路：' + lines.join(' / '));

  const sb = await bootWasm();
  console.log('wasm  已就绪\n');

  const targets = wantLine ? [wantLine] : lines;
  for (const line of targets) {
    const list = playlists[line] || [];
    const pair = list[ep - 1];
    if (!pair) { console.log(line.padEnd(10) + '  没有第 ' + ep + ' 集'); continue; }
    try {
      const got = await resolveToken(sb, String(pair[1]));
      let head = '';
      try {
        const r = await fetch(got.url, { method: 'HEAD' });
        head = '  HEAD ' + r.status + '  ' + (r.headers.get('content-length') || '?') + ' 字节';
      } catch (e) { head = '  HEAD 失败：' + e.message; }
      console.log(line.padEnd(10) + '  Code=' + got.code + ' ' + got.type
        + '\n           ' + got.url + head);
    } catch (e) {
      console.log(line.padEnd(10) + '  失败：' + e.message);
    }
  }
  process.exit(0);
}

main().catch(function (e) {
  console.error('失败：' + e.message);
  process.exit(1);
});
