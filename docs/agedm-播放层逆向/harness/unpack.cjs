// 从站点的 khd_play_age_unzip.js 里把 wasm 抠出来。
//
// 下载（575204 字节）：
//   https://yyds.wuzhoupai.com:8443/Play/khd_play_age_unzip.js?type=age&v=2026121902
// 存成本目录的 khd.js，然后 `node unpack.cjs` → 得到 khd.wasm。
//
// 打包方式是三层：
//   globalThis.__wp = <64 字符自定义字母表> + <6-bit 编码的 gzip>
//   → gunzip → wasm
//   → FNV-1a 必须等于 1588926891，否则站点自己会 throw "integrity"
'use strict';

const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const crypto = require('crypto');

const HERE = __dirname;
const SRC = path.join(HERE, 'khd.js');
const OUT = path.join(HERE, 'khd.wasm');
const FNV_EXPECT = 1588926891;

function fnv1a(buf) {
  let h = 0x811c9dc5;
  for (let i = 0; i < buf.length; i++) {
    h ^= buf[i];
    h = (h + ((h << 1) + (h << 4) + (h << 7) + (h << 8) + (h << 24))) >>> 0;
  }
  return h >>> 0;
}

function unpack(src) {
  const m = /globalThis\.__wp\s*=\s*"/.exec(src);
  if (!m) throw new Error('khd.js 里没有 globalThis.__wp，版本变了？');
  // 取出双引号里的整个字符串（内部无转义，纯 base64 字母表）
  const from = m.index + m[0].length - 1;
  const end = src.indexOf('"', from + 1);
  const wp = src.slice(from + 1, end);

  const alphabet = wp.slice(0, 64);
  const data = wp.slice(64);
  const lut = new Map();
  for (let i = 0; i < 64; i++) lut.set(alphabet[i], i);

  const out = [];
  let acc = 0;
  let bits = 0;
  for (let i = 0; i < data.length; i++) {
    const v = lut.get(data[i]);
    if (v === undefined) throw new Error('字母表外的字符：' + data[i] + ' @ ' + i);
    acc = (acc << 6) | v;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out.push((acc >> bits) & 0xff);
    }
  }
  return { alphabet, payload: Buffer.from(out), payloadLen: wp.length };
}

function main() {
  if (!fs.existsSync(SRC)) {
    console.error('缺 ' + SRC + '\n先下载：\n  curl -o khd.js "https://yyds.wuzhoupai.com:8443/Play/khd_play_age_unzip.js?type=age&v=2026121902"');
    process.exit(1);
  }
  const { alphabet, payload, payloadLen } = unpack(fs.readFileSync(SRC, 'utf8'));
  console.log('字母表    ' + alphabet);
  console.log('payload   ' + payloadLen);

  if (payload[0] !== 0x1f || payload[1] !== 0x8b) {
    throw new Error('不是 gzip 流，首字节 ' + payload.slice(0, 2).toString('hex'));
  }
  const wasm = zlib.gunzipSync(payload);
  console.log('gzip      ' + payload.length);
  console.log('wasm      ' + wasm.length);

  const fnv = fnv1a(wasm);
  console.log('FNV-1a    ' + fnv + (fnv === FNV_EXPECT ? '  ✓' : '  ✗ 期望 ' + FNV_EXPECT));
  if (fnv !== FNV_EXPECT) process.exit(1);

  if (wasm.slice(0, 4).toString('hex') !== '0061736d') throw new Error('不是 wasm，magic 不对');
  fs.writeFileSync(OUT, wasm);
  console.log('写出      ' + OUT + '（' + wasm.length + ' 字节）');
  console.log('sha256    ' + crypto.createHash('sha256').update(wasm).digest('hex'));
}

main();
