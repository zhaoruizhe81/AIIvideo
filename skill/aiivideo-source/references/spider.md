# AIIvideo Spider 操作参考（ABI 1）

需要解析 HTML、串联请求或计算播放地址时使用 Spider。先用同一部影片跑通 `home → detail → play`，再补分类、搜索和翻页。以[单站配置](../examples/demo.json)和[完整脚本](../examples/demo.js)为起点，示例中的 `example.org` 只用于离线回放。

## 声明脚本与配置

脚本用 UTF-8，最大 2 MiB。安装器按文本读取元信息。文件顶层直接给 `__spiderSite` 赋对象字面量，把四项元信息写在开头，避免变量、计算属性和模块导出。下面仅展示声明位置，交付前补齐能力。

```js
__spiderSite = {
  id: 'demo',
  name: '潮汐观察站',
  version: 1,
  requires: '>=1',
  hosts: ['example.org']
};
```

- `id` 匹配 `^[a-z0-9][a-z0-9_-]{0,31}$`。本地包的 `web.spider` 填同一 ID。若填 HTTPS 脚本地址，路径末段去掉 `.js` 后应与 ID 一致。`requires` 用 `>=N` 声明最低 ABI，当前为 1。
- `hosts` 列出脚本实际请求的每个小写主机名，精确匹配，省略协议、端口和路径。运行时在调用前取快照。站点 JSON 顶层 `hosts` 指定 DNS 优先地址，不能扩展脚本权限。封面域写入 `cover.allowedHosts`，播放清单、分片等取流域核对 `http.hosts`。
- 配置了 Spider 后，内容动作走脚本。站点 `origin` 可省略，填写时用 HTTPS 根地址。要读 `web.api`，同时写 `web.spiderArgs: ["api"]`，函数内读 `args.api`。前端只从合并后的 `web` 复制声明的键，跳过 `undefined`、`null` 和空字符串，保留 `0` 和 `false`。同名配置会覆盖动作参数，避开 `ref`、`page` 等键。运行时移除以 `__` 开头的顶层参数。

## 按动作实现函数

能力写成对象方法 `async detail(ctx, args) { … }`，也可同步返回。宿主按普通函数调用，别依赖 `this`。直接返回可序列化的对象，省去外层 `ok`、`payload` 或 REST 信封。`__meta` 由宿主枚举对象上的函数，辅助函数放在对象外，未支持的能力直接省略。

| 前端动作 | 脚本方法 | 转发配置前的 `args` | 返回内容 |
|---|---|---|---|
| `home` | `home` | `{}` | `{items}`，前 8 张用作轮播 |
| `category` | `category` | `{slug, page}`，优先取动作的 `id` | 分页卡片 |
| `search` | `search` | `{keyword, page}`，`keyword` 来自 `query` | 分页卡片 |
| `tags` | `tags` | `{}` | `{items: [{name, slug, group}]}` |
| `tag-list` | `tagList` | `{slug, label, page}`，优先取 `slug`，其次 `id` | 分页卡片 |
| `detail` | `detail` | `{ref}`，即字符串影片 ID | 卡片和剧集 |
| `episode` | `play` | `{ref, ep, line}`，集号默认 1，线路默认空串 | 播放地址或原因 |
| `recommend`、`newest` | 同名方法 | 原动作参数，通常为 `{page}` | 当前模型未接通，见下文 |
| 卡片校正 | `reconcile` | 直接传 `{ids}`，最多 30 个去重 ID，跳过 `spiderArgs` | `{items: [{id, title, cover}]}` |

缺少 `tags` 时，前端可从 `web.ui.categoryIds`、`categoryLabels` 或 `web.categories` 生成标签。缺少 `tagList` 且已实现 `category` 时，前端把标签的 `slug` 和页码交给分类。自定义标签应给出稳定 `slug`，缺省用 `name`，缺少 `group` 时归入 `other`。

**精选与最新的限制**。`app-api.js` 能把 `recommend`、`newest` 转给脚本，但 `HGModel.fromBridge` 尚未注册这两个能力，返回分页对象仍会报未知能力。首页直接从 `home.items` 生成各区块。单独验证「更多」入口，勿凭脚本单测判定已接通。

## 列表与分页

卡片至少给稳定非空的字符串 `id`、`title` 和 HTTPS 绝对地址 `cover`。保留前导零和字母，先检查缺失值再转字符串。站内相对封面路径在脚本里补全。按需附加 `description`、`tags`（字符串数组）、`score`、`category`、`badge`、`episodeCount`、`duration`、`playAt`。

分页返回 `{items, page, hasMore}`。页码从 1 开始，把 `args.page` 映射到站点实际页码或偏移量，搜索词按目标接口要求编码一次。按总页数或明确的下一页标志计算布尔值，只有 `hasMore === true` 才会请求 `page + 1`。字符串 `"false"` 用 `Boolean()` 转换也会得到真值。末页返回 `false`，无匹配时返回 `{items: [], page, hasMore: false}`。首页只取 `items`，不靠 `home` 翻页。

## 从详情还原播放参数

`detail` 用 `args.ref` 查影片，返回同一张卡片并加 `episodes: [{no: 1, ref: 'ebb'}, {no: 3, ref: 'flood'}]`。`no` 用真实正整数集号，可附 `title`。`episodeCount` 填实际总集数，省略时按返回条数计算。示例共 2 集，最大集号为 3。可给 `lines: [{line: 'default', name: '默认线路'}]`，省略时前端补默认线路。

前端只查当前同 ID 的详情。先按集号匹配，未命中再取数组第 `ep - 1` 项。以影片 `007-A`、请求第 3 集为例，`play` 收到的 `args.ep` 均为 `3`。

| 命中项的 `ref` | `args.ref` |
|---|---|
| 与影片 ID 相同 `007-A` | `007-A` |
| 已带影片前缀 `007-A:flood` | `007-A:flood` |
| 局部标识 `flood` | `007-A:flood` |
| 无同片详情、无命中项或标识为空 | `007-A:ep3` |

`play` 单独执行时也要能定位剧集。建议局部标识使用不含冒号的稳定键，并避开保留格式 `epN`。只有键内没有冒号时才适合按最后一个冒号拆分。遇到裸 ID 或 `epN`，重新查详情并按集号定位。跳号时还要核对标识与 `args.ep`，例如请求第 2 集可能按位置拿到第 3 集的 `flood`，应返回缺集原因，避免误播。

- 单线路返回 `{url, episodeNumber}`，`url` 为实际 HTTP(S) 媒体地址。多线路按 `args.line` 选择，返回 `alts: [{line, name, url}]`，其中包含所选 `url`，线路键与详情一致。
- 已确认不可播时省略 `url`，返回如 `{reason: 'missing-episode', note: '没有这一集'}`。地址和原因互斥。相对路径、密文、`blob:` 不能当作媒体直链。

## 上下文、请求与错误

每次调用按独立环境编写，跨调用所需的信息放在稳定 ID 和剧集标识中，必要时重新请求。离线沙箱没有 DOM，脚本不要依赖浏览器页面、Node 模块或全局缓存。宿主限制直接联网，使用 `ctx.net`。`ctx.call(op, args)` 已解析桥返回值，只有响应正文需要按站点格式再解析。

| 操作 | 用法和限制 |
|---|---|
| 单次请求 | `await ctx.net({url})` 等价于 `ctx.call('net', {url})`。仅 HTTPS，默认 `GET`，支持 `POST`。运行时也接受 `HEAD`，实际走 GET 取正文路径，别依赖仅取响应头的语义。单次超时参数 15 秒，正文超过 4 MiB 报错。 |
| 请求参数 | `headers` 传键值对象，`body` 传字符串。表单默认 `format: 'form'`，`charset` 默认 UTF-8，用于响应解码和表单非 ASCII 字符编码。JSON 请求用 `format: 'json'` 和 `body: JSON.stringify(data)`，发送编码为 UTF-8。 |
| Cookie | `keep: ['sid']` 只回传点名且收到的 Cookie，访问前检查 `r.cookies`。后续请求按需显式传 `headers.Cookie`，不要假设跨调用保留。 |
| 批量请求 | `await ctx.call('netAll', {requests, concurrency: 8})`。每项参数同 `net`，只处理前 30 项，更多时分批。并发默认和上限均为 8。按输入顺序逐项检查 `results[i].ok`，普通单项失败保留原位。桥是同步的，`Promise.all` 包裹多次 `net` 仍会串行。 |
| 调试 | `ctx.log({msg: '卡片数 ' + items.length})`，设备上用 `adb logcat -s HG.Spider` 查看。日志和错误保留动作、主机、路径、正文长度，去掉凭据和签名参数。 |

单次成功返回 `{ok: true, status: 200, body}`，`200` 是宿主统一值。非 2xx 或请求异常通常返回 `{ok: false, error}`，可能没有 `status`。先检查 `ok`，再检查预期正文和结构。网络错误、解析失败、必要字段缺失用 `throw new Error(...)` 说明失败环节。正常空搜索和已知不可播分别走空列表与 `reason`，避免误报站点故障。

前端普通能力整次预算 90 秒，`__meta` 为 15 秒。跨进程回复序列化后最多 `700 × 1024` 个 UTF-16 代码单元，只回传页面需要的字段。使用 `web.shield` 时，由宿主处理页面回填，脚本仍需声明请求主机。回填正文单页上限 `512 × 1024`、合计 `700 × 1024` 个 UTF-16 代码单元，整次调用可能重跑。

## 自检

在技能目录运行 `node examples/check.js`。对照[离线断言](../examples/check.js)替换为脱敏响应，逐项检查字符串 ID、跳号与缺集、裸 ID、带前缀的标识、`epN`、末页、空搜索和请求失败。示例手工构造播放参数，只模拟 `ctx.net`。使用批量请求时另补乱序完成和单项失败的夹具。设备验收再检查真实选集参数、媒体请求、首帧和切线，离线返回地址只证明解析结果。
