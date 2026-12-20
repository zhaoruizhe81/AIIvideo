# 单站源打包与导入

## 识别输入

| 输入 | 下一步 |
|---|---|
| 含 `web` 的单站 JSON | 检查 `web.spider`。无脚本按 [REST](rest.md) 验证，有脚本按 [Spider](spider.md) 验证 |
| `{"sources":[{"name":"...","url":"..."}]}` | 这是市场目录。取目标条目的 URL，读取该站配置再识别。存在多个候选且目标不明时先确认 |
| `sites[]` 或 `urls[]` | 其他客户端的单仓或多仓格式，不能直接改后缀。先取得目标单站的数据契约 |
| 站点 URL、苹果 CMS 接口、`code/list/class` 响应 | 核对站点文档和样本，写成单站配置。需要通用 CMS 脚本时同时核对 `web.api`、`web.spiderArgs` 和脚本主机范围 |
| `.aiisource` | 先用 `python3 -m zipfile -l 文件名.aiisource` 只读列出成员，核对下表和大小。不要运行未知脚本或直接覆盖旧文件 |

## 准备材料

- 一次性交付把输入和输出分开放。纳入项目样例时，配置放 `docs/samples/spiders/<id>.json`，对应 JS 放 `work/android/app/src/test/resources/spiders/<id>.js`。这里的目录仅用于存放样例。
- 打包纯接口源时省略 `web.spider` 和 `--script`。脚本源同时提供两者。`web.spider` 用 ID 或 HTTPS 地址，后者取路径最后一段去掉 `.js`，必须等于源码声明的 ID。打包工具不会联网下载脚本。提供本地脚本原件。
- 导出和打包都是明文。发布前移除个人凭证和临时地址。作者字段只填写已知信息。升级时保留站点标识，修改版本和输出名，保留旧包便于回退。

## 两种可执行示例

从仓库根目录运行。脚本以独占方式创建文件，重跑时换一个未占用的输出名。演示包仅用于验证格式。

```bash
mkdir -p work/android/.build/sources
python3 work/android/scripts/pack-source.py skill/aiivideo-source/examples/rest.json work/android/.build/sources/rest-v1.aiisource --name '纯接口教学示例' --version 1
python3 work/android/scripts/pack-source.py skill/aiivideo-source/examples/demo.json work/android/.build/sources/spider-v1.aiisource --script skill/aiivideo-source/examples/demo.js --name '脚本教学示例' --version 1
python3 -m zipfile -t work/android/.build/sources/rest-v1.aiisource
python3 -m zipfile -t work/android/.build/sources/spider-v1.aiisource
```

## v1 文件契约

ZIP 最大 4 MiB，只用存储或 Deflate，根目录无嵌套、无重复项、无加密。UTF-8 文件按解压后大小计算。

| 成员 | 上限 | 核对内容 |
|---|---|---|
| `manifest.json` | 16 KiB | `format` 为 `aiisource`，`formatVersion` 为整数 1。`name` 非空，`version`、`author` 可选。三项都是字符串，各至多 128 个 UTF-16 代码单元 |
| `site.json` | 1 MiB | 必含 `web` 对象，清单 `siteSha256` 对应其原始字节 |
| `spider.js` | 2 MiB | 仅脚本源包含，清单 `spiderSha256` 同时存在 |

摘要使用小写 64 位十六进制 SHA-256。换行、缩进变化也会改变摘要，编辑后重新打包。ZIP 完整性检查只覆盖归档结构与 CRC，安装还会检查摘要、配置语义、脚本 ID 和 ABI。摘要不证明作者身份。

## 导入

在未配置源的首页选择「导入 .aiisource 文件」，或进入「我的 → 设置 → 内容源」。核对预览中的名称、脚本和域名，授权切换后再确认。导入成功会重启应用。本地源离线保存配置和脚本，更新时重新导入。浏览和播放仍可能需要联网。视频、收藏、历史和搜索记录不在源包中。接着按 [验收与排错](verify.md) 记录结果。
