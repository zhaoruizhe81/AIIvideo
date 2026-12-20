# 播放层 harness

两条命令就能把 `age_` 密文换成真地址。协议全文见上级目录的 `协议.md`。

```bash
node unpack.cjs                    # 从 khd.js 里解出 khd.wasm（只需跑一次）
node resolve.cjs                   # 默认 20260293 第 1 集
node resolve.cjs 20250250 3        # 指定 id 和集号
node resolve.cjs 20260293 1 hnm3u8 # 指定线路
```

`resolve.cjs` 会逐条线路解一遍，再对每个地址发 HEAD，打印状态码和字节数 ——
**解密成功不等于能播**，CDN 侧有防盗链，只有真 200 的那几条能出画面。

## 目录里的东西

| 文件 | 干什么 | 入库 |
|---|---|---|
| `unpack.cjs` | 从 `khd.js` 的 `globalThis.__wp` 里还原 wasm：64 字符自定义字母表 → 6-bit 累加 → gzip → FNV-1a 校验 | 是 |
| `resolve.cjs` | **独立于 spider 的第二份实现**，故意不复用 `agedm.js` 的代码 | 是 |
| `wasm.sha256` | 解出来那个 wasm 的摘要，`shasum -a 256 -c wasm.sha256` 核对 | 是 |
| `khd.js` | 站点的 wasm 加载器原件（575 KB），`unpack.cjs` 的输入 | 否 |
| `khd.wasm` | 解出来的 TinyGo wasm（556551 字节） | 否 |

后两个被 `.gitignore` 挡掉了，因为它们随时会随站点改版失效。拿不到原件时：

- `khd.js` = `https://yyds.wuzhoupai.com:8443/Play/khd_play_age_unzip.js?type=age&v=2026121902`
- `khd.wasm` = 跑 `unpack.cjs` 解出来，或从 APK 里抠 —— 但 APK 里那份是**旧版**
  （307063 字节，直加载、有 `main.Encrypt` 导出），跟这一版不是一回事。

## 为什么要第二份实现

`work/android/app/src/test/resources/spiders/agedm.js` 里有一份完整实现，跑在
WebView 里。`resolve.cjs` 是照着解混淆后的 `khd_d.js` 另写的一份，跑在 node 里。

两边都对上，才说明**协议本身是对的**；只对一份的话，很可能同一处错误抄了两遍。

实测两条链路对同一部片、同一条线路解出的地址逐字节相同。

## 踩过的坑（按坑的深浅排）

- **请求体必须是 protobuf 二进制**（字段 1 = `Params`，tag `0x0a`）。发成表单
  `Params=<hex>` 也回 200，也返回一段能解开的 `Data`，但那是 3 秒广告片 ——
  看起来「能播」，实际是陷阱。排查时对照真实浏览器的请求体首字节 `0a` 才看出来。
- **`Data` 本身就是十六进制 ASCII 串**，不能再 latin1→hex 套一层。多套一层后
  AES 照解不误、长度也「对得上」，结果全是垃圾，极难发现。
- **`hxm_decrypt` 有两种返回形态**：`随机串|明文|时间戳` 和裸明文。只认带管道的
  那种，会把裸明文丢掉、把密文原样当地址交出去。
- **解析页的 `PlayConfig` 用单引号包键名**（`'Id': "…"`）。写成 `/\"Id\":/` 匹配不到，
  `PlayConfig.Id` 留空，wasm 解出乱码而不是地址。
- **wasm 签名依赖 `location.hostname` + UA**。宿主页真实环境（`appassets.androidplatform.net`
  + Android UA）只能拿到 `Code=6` 的广告片；必须伪造 `yyds.wuzhoupai.com` + iPhone UA。
- **沙箱必须是普通对象 + 显式挂满内置构造器**，不能用 `vm.createContext({})`。
  vm context 里 `Object`/`Array`/`JSON` 是隐式的，`js.Global()` 拿不到，wasm 会 panic
  或静默返回空串。
- **胶水要用 `new Function` 跑，不能用 `vm.runInThisContext`**。后者里胶水能摸到
  node 的真 `require`/`process`，走「Node CLI」分支装真 fs、真 process，跟 WebView
  语义不同 —— 后果是 `hxm_decrypt` 原样返回输入，不报错也不解密。
- **`document.querySelector` 必须返回带 `.id` 属性的对象**，wasm 读 `.id` 不读
  `getAttribute('id')`。给成后者会静默拿到空串。
- **`go.run()` 返回的 Promise 永不 resolve**（Go 事件循环），不能 await，要轮询
  沙箱上四个 `hxm_*` 函数是否出现。
- **token 里已有 `%2F`**，地址里不能再 `encodeURIComponent` 一次。
- **`Vurl` 要再 `hxm_encrypt` 一次**才进 `body.url`，用原样会拿 `Code=1`。
- node 默认拒 `api.agedm.io` 的证书链，`rejectUnauthorized: false`。
