# 验收与排错

## 先分清证据

| 阶段 | 可以确认 | 还需要什么 |
|---|---|---|
| 包已生成、ZIP 校验通过 | 工具生成了可读取的归档 | 设备导入和配置校验 |
| 离线断言通过 | 给定样本能正确映射 | 线上响应可能变化，需实测 |
| 导入重启后能浏览 | 本机安装和已测目录可用 | 对照具体影片、集号和媒体请求 |
| 实际出现首帧并持续播放 | 该设备上该集该线路在测试时可播 | 其他集、切线和续播逐项验证 |

## 离线回归

在根目录运行。新源先仿照 [脚本回放](../examples/check.js) 或 [接口映射](../examples/check-rest.js) 建立自己的脱敏样本。至少核对视频 ID、标题、分类筛选、中文搜索与空结果、末页、真实集号和媒体地址或失败原因。用跳号样本验证点击第 3 集确实传 3，缺第 2 集时不可静默返回第 1 集。

```bash
node skill/aiivideo-source/examples/check-rest.js
node skill/aiivideo-source/examples/check.js
```

对纳入仓库回归的脚本，以 `yhdm` 为例，执行时替换为目标 ID。

```bash
node work/android/scripts/spider-all-check.js --only yhdm --verbose
node skill/aiivideo-source/scripts/verify.js yhdm home detail play
node work/android/scripts/spider-check.js work/android/app/src/test/resources/spiders/yhdm.js --dump detail
```

汇总脚本退出 0 可能表示跳过。严格检查默认要求 `home detail play`，显式给出能力列表会替换默认值。需要搜索时传 `home detail play search`。它只核对仓库中同 ID 的脚本，交付前确认打包输入与被测 JS 一致。未登记的源应在 `work/android/scripts/spider-check.js` 的 `PROFILES` 配置请求匹配、参数和断言，夹具放 `work/android/app/src/test/resources/` 下对应目录，或交付独立回放测试并注明覆盖范围。

## 在 Android 上确认

用户允许切换测试源时，按 [导入步骤](package.md) 检查预览和重启。先验证首页和封面，再测试分类、翻页、搜索、详情、选集、首帧、切集、退出后续播。记录设备、脚本版本、集号、线路和实际结果。不要为测试清空原数据或卸载已有应用。

需要检查页面时，使用已授权设备上运行中的 debug 版，`adb` 在 PATH，Node 提供全局 WebSocket。下面从根目录运行，选择空闲端口并替换设备号。

```bash
adb devices
adb forward --list
export HG_SERIAL='设备号' HG_CDP_PORT=9356
node work/android/scripts/ui.js targets
node work/android/scripts/ui.js eval 'bridgeCall("app-version", {})'
node work/android/scripts/ui.js text '#content'
adb -s "$HG_SERIAL" forward --remove "tcp:$HG_CDP_PORT"
```

`targets` 需出现 `app.html`，桥应答检查 `debug: true`。WebView 看不到系统文件选择器和原生播放器，需在设备上核实。结束后只清理本次转发。

## 从第一处失败定位

| 现象 | 优先核对 |
|---|---|
| 导入拒绝 | 文件层级、大小、摘要、脚本声明 ID 和 `requires`、单站 `web` 配置 |
| 接口成功但页面空 | 正文是否为预期 JSON；REST 信封和映射路径；Spider 的 `items`、参数透传和实际响应编码 |
| 只有封面失败 | 相对地址基址、图床主机、封面模式、请求头。保留私网拦截和 DNS 校验 |
| 列表重复或一直加载 | 确认请求页码有变化，区分总条数与总页数，检查 `hasMore` 的布尔类型 |
| 选集后播放第一集 | 检查第 3 集对应的真实 `no`、传给 play 的 `ref` 是否重复拼接，以及返回的 `episodeNumber` |
| 目录正常但媒体失败 | 先看 `episode` 或 `play` 有无有效地址。若接口已返回 404，记录该环节并停止推断播放器故障。地址有效时再查主列表、子列表、分片和密钥的首个错误 |
| 播放返回 403 | 区分 `VlcRelay` 本地中继校验与上游拒绝。接口、封面和 Spider 请求走 `AiiHttp`，两通道共用系统网络和 `Outbound` 请求头，分别核对域名、有效期和站方要求 |

报告中保留错误阶段和状态码，脱敏请求参数、Cookie 和媒体链接。缺夹具时写明零断言，未连接设备时写明未实播。
