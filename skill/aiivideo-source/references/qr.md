# 分享单站源二维码

本地 `.aiisource` 可用循环 GIF 或离线 HTML 逐帧传输。已有在线 JSON 配置或清单时，用静态 PNG 分享 HTTPS 地址。两种方式均在本机出图，不上传文件、不访问地址、不执行 Spider。动态码包含完整源包，分享前检查包内令牌和私有配置。

## 环境

在仓库根目录使用 Python 3.9 以上版本，依赖 `qrcode` 和 `Pillow`。默认动态码另用 Node.js 和 `@ngraveio/bc-ur`，建议使用 Node.js 22.12 或更新版本以便运行回归。以下命令将依赖隔离在构建目录。已有虚拟环境时跳过创建步骤。仅生成静态码或旧版动态码时可跳过 npm 安装。

```bash
python3 -m venv work/android/.build/qr-venv
PY=work/android/.build/qr-venv/bin/python
QR=skill/aiivideo-source/scripts/qr.py
"$PY" -m pip install qrcode Pillow
npm install --prefix work/android/.build/qr-node --ignore-scripts --save-exact @ngraveio/bc-ur@1.1.13
```

## 动态码

按[打包说明](package.md)准备源包，或用技能示例生成。输出目录需已存在。脚本默认在源包旁生成同名 `.gif` 和 `.html`，用 `-o` 指定其他路径前缀。任一输出已存在时停止，保留原文件。

```bash
python3 work/android/scripts/pack-source.py skill/aiivideo-source/examples/demo.json \
  work/android/.build/demo.aiisource --script skill/aiivideo-source/examples/demo.js --name 示例
"$PY" "$QR" work/android/.build/demo.aiisource
"$PY" "$QR" work/android/.build/demo.aiisource --ms 650 -o work/android/.build/demo-slow
"$PY" "$QR" work/android/.build/demo.aiisource --legacy -o work/android/.build/demo-legacy
```

在另一块屏幕上打开 GIF 或直接用浏览器打开 HTML。HTML 自带所有图片和播放控件，可断网使用。默认每帧 400 毫秒，`--ms` 可设 100 到 3000 之间的 10 的倍数。漏帧时等下一轮或拉长间隔。点「上一帧」「下一帧」会自动暂停，再点「播放」恢复循环。分享 GIF 时尽量发送原文件，避免平台转码或只保留首帧。

默认生成标准 BC-UR 喷泉码。直接将原始 ZIP 编为一个 CBOR 字节串，无额外封装或二次压缩。分片参数为最大 300 字节、最小 10 字节、初始 `seqNum=0`。二维码固定版本 17、M 级纠错，使用单段字母数字模式。单片为 `UR:BYTES/<正文>`，多片为 `UR:BYTES/<序号>-<K>/<正文>`，正文使用大写最简 Bytewords。序号从 1 开始，K 为原始片数。

多片时 GIF 和 HTML 每轮先播放 K 帧原始片，再播放 K 帧冗余片，总计不超过 874 帧。完整收到前 K 帧即可恢复。漏扫时继续扫描冗余帧，若仍有缺片再等下一轮。单片只输出一帧。10 到 20 KiB 的包约有 35 到 69 个原始片，默认约 14 到 28 秒播完原始片，一轮约 28 到 55 秒。超过 131072 字节请直接分享 `.aiisource` 文件。出图前核对 [v1 包结构](package.md)、条目大小、清单摘要及脚本与配置的对应关系。导入和播放仍需另测。

旧版应用请加 `--legacy`，输出 `AIIQR1:<sha256>:<序号>:<总片数>:<数据>`。直接按原始 ZIP 字节切片，每片固定 300 字节，末片 1 到 300 字节。摘要是整个 ZIP 的 64 位小写十六进制 SHA-256。序号从 1 开始，序号和总片数均为无前导零的十进制数。数据为该片的 Base64URL 编码，去掉末尾的 `=`。旧格式需要收齐全部片。

## 静态码

```bash
"$PY" "$QR" 'https://example.org/demo.json' -o work/android/.build/source-link
```

输出 `work/android/.build/source-link.png`，省略 `-o` 时写入当前目录的 `source-url.png`。示例域名仅供演示。请替换为实际的 JSON 配置或清单地址，远程 `.aiisource` 下载链接不适用。扫码后需要联网获取 JSON。

地址按原文编码，必须以小写 `https://` 开头，符合 URI 语法，UTF-8 最多 2048 字节。主机名用 ASCII，国际化域名先转 Punycode。可省略端口，显式端口为 1 到 65535。地址中不得含用户信息、空白、控制字符或 Unicode 格式字符（Cf）。

## 离线回归

测试额外使用 `zxing-cpp` 读回图片，用 Blockchain Commons 独立实现比对喷泉码并在丢弃部分原始片后恢复原包，用 Node.js 模拟播放控件。

```bash
"$PY" -m pip install zxing-cpp
npm install --prefix work/android/.build/qr-node --ignore-scripts --save-exact \
  @blockchaincommons/uniform-resources@1.0.0-beta.5 @blockchaincommons/dcbor@1.0.0-beta.5
"$PY" -B skill/aiivideo-source/scripts/test_qr.py -v
```

测试逐帧比对 GIF、HTML 内嵌 PNG 和原包字节，检查静态地址、旧格式、纠错等级、单片边界、257 和 437 个原始片、异常包、防覆盖和控件状态。真机扫码、导入、网络请求和实际播放另行验收。
