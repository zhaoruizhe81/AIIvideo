# 纯接口与公共配置

从 [rest.json](../examples/rest.json) 起步。先替换域名与路径，再根据实际响应修改映射。示例使用虚构站点，在仓库根目录运行 `node skill/aiivideo-source/examples/check-rest.js` 可用应用的 `adapters.js` 离线回放。复制测试时同步调整样本和预期值。

## 一、从一次请求确定配置

| 观察到的内容 | 应填写的位置 | 常见误差 |
|---|---|---|
| 所有相对路径共用的入口 | 顶层 `origin`，如 `https://example.org` | 路径 `/api` 应放进每条路径。入口禁带用户信息、查询和片段 |
| 不同域名的接口 | `web.paths` 中直接写绝对 HTTPS 地址 | 省略 origin 时显式写绝对 home、detail 和全部已用路径，防止继承的相对路径失效 |
| 分类菜单及服务端筛选值 | `web.categories`，例如 `{"nature":7}` | 前端用 `nature` 查出 7，空值或 0 会丢失筛选。分类名和服务端 ID 分开核对 |
| 封面为相对路径 | `web.coverOrigin` | 图片基址可能不同于 API 域名 |
| 普通图片、独立图床 | 顶层 `cover.mode` 填 `plain`，`cover.allowedHosts` 列准确的主机名 | 不要把 Spider 的网络白名单当作封面配置 |
| 站方要求固定请求头 | 顶层 `headers` 按需写 `Referer`、`User-Agent` | 不要打包用户凭据，接口与媒体请求都要核实 |

纯接口源需要 `web.paths.home` 和非空 `web.categories`。不要声明 `web.spider`，否则内容动作会优先分派给脚本。配置会合并默认值，遗漏某条路径不保证该功能关闭。只修改源文件，不编辑应用默认配置或生成物。

## 二、按动作填写路径

使用 `/` 起始的相对路径或 `https://` 地址。花括号内大小写固定，传原值给模板，不要提前编码两次。

| 动作 | 可用参数与检查点 |
|---|---|
| `home` | 首页通常无参，确认返回对应分区 |
| `detail`、`episode` | `{id}` 保留前导零和字母，播放再传 `{episode}` 实际集号 |
| `category` | `{cateId}` 来自分类表。键不存在时不会发请求 |
| `search`、`tag-list` | `{keyword}` 依次取 query、keyword、label、slug，`{slug}` 只取原 slug |
| `recommend`、`newest` 及分页列表 | `{page}` 从 1 开始，`{size}` 在第一页用 `firstPageSize`，其后用 `pageSize` |
| `tags` | 标签集合，核对分组和标签页参数 |

## 三、从外到内映射响应

1. **信封**。默认响应 `{"data":{...}}`。若接口直接返回对象，设 `web.shapes.envelope` 为 `""`。若外层是 `{"result":{...}}`，填 `"result"`。它作用于整个源，多个动作采用不同信封时考虑 Spider。
2. **结构**。在 `web.shapes` 下按表配置路径。支持 `video.name` 这样的点路径。不要塞 JS 表达式。
3. **字段**。`web.fields` 的键是应用角色，值为按优先级排列的候选字段数组，例如 `"title":["name","title"]`。保留合法的数字 0。列表和详情尽量使用一致的 ID。

| 位置 | 默认读取 | 教学接口如何对应 |
|---|---|---|
| `home` | `featured`、`latest`、`cate_rec[].videos` | `picks` 和 `recent` 分别作推荐与最新 |
| `list` | `items`、`pagination.page`、`pagination.pages` | `rows`、`page`，用 `{"div":["total","$pageSize"]}` 向上取整求总页数。13 条每页 12 条应有两页 |
| `detail` | 根对象和 `episodes` | `root` 设 `film` 后，`episodes` 填 `parts`，不要再写 `film.parts` |
| `tags` | `categories` | 按响应中的实际分组路径映射 |
| `fields` | `id`、`title`、`cover`、`episodeNumber`、`source` 等角色 | 分别取 `code`、`name`、`poster`、`number`、`stream` |

播放动作应返回可直接读取的媒体地址。若只有网页地址或需多步调用，转读 [Spider 编写契约](spider.md)。完成后按 [打包流程](package.md) 生成双文件包。
