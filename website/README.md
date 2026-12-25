# AIIvideo 官网与资源库

首页展示 Android 真机界面和横竖两版《光迹》。访客可免登录浏览资源库、下载已发布的源包、扫描动态码，或在下载中心取 APK。只有管理员可以上传和发布资源。

首页首屏先显示 `public/cinema/dawn.webp`。访客播放、拖动进度或进入全屏时，`TrailerPlayer.vue` 才按屏幕方向选择 36 秒的宣传片。替换影片时请同时核对横竖版时长和播放器时间轴。首页下方的真机预览使用 `DeviceFrame.vue`，使用指南中的高亮位置对应 `import.jpg`，换图后需要检查三种导入方式。

从 `website/` 运行 `npm start`，容器沿用 `/site` 工作目录。`/trailer/` 从 `.output/public/cinema/` 分段读取两版视频。反向代理需要透传 `Range` 请求头和 `206` 响应，确保手机端首次拖动也能跳到指定画面。`npm run test:api` 会校验片头、片尾和越界请求。

## 本地运行

在 `website/` 下使用 Node.js 24.15+ 的 24.x 版本或 Node.js 26。服务使用 Node 内置 SQLite。

```bash
npm ci
npm run init-admin
npm run build
npm start
```

首次运行 `init-admin` 会将随机密码写入本目录 `.env`。已有文件时跳过这一步，脚本会拒绝覆盖。打开 [官网](http://127.0.0.1:3000/)、[资源库](http://127.0.0.1:3000/library) 或 [资源管理](http://127.0.0.1:3000/admin)，后台登录使用 `AII_ADMIN_PASSWORD` 的值。密码不足 16 个字符时禁用登录。修改密码后重启，已有会话失效。登录最长保留 8 小时。

开发时可用 `npm run dev -- --port 3179`。默认开发和生产进程使用同一数据目录，测试上传请单独指定 `AII_DATA_DIR`。

## 发布与更新内容源

1. 在资源管理页选择「新建资源」并上传一个 [`.aiisource` 文件](../docs/源文件格式.md)，最大 4 MiB。网站检查包结构、大小和摘要，解析元数据，不执行包内脚本。重复文件会被拦截。
2. 检查草稿中的作者、版本、脚本 ID 和域名。发布前自行检查代码、访问权限、可分发性和配置中的凭据。公开下载会提供原始文件，校验通过不代表脚本可信或内容可播放。
3. 填写展示名称、分类和简介，选择版本并确认发布。到资源库按名称或域名查找，进入详情核对下载摘要。不超过 128 KiB 的包支持 BC-UR 动态码和 GIF。较大文件在配置 HTTPS 后显示在线二维码，扫码指向当前发布版本的单站配置，也可以下载原文件。
4. 更新时选择已有资源作为上传目标，脚本 ID 需一致。新版本先进入草稿，当前版本继续提供下载。选旧版发布可回退，曾经发布的版本仍可在版本历史下载。下架会同时关闭该资源的详情、下载和市场入口，再次发布后历史版本恢复可见。

## 部署与市场订阅

`AII_PUBLIC_URL` 留空时，上传、发布、下载、扫码均可用，`/api/market.json` 返回 503。要供 Android 订阅，在 `.env` 写入正式站点的 HTTPS 根地址，如 `AII_PUBLIC_URL=https://video.example.org`。不要附加路径。配置后请从该域名登录后台，管理写入会检查来源，登录 Cookie 只经 HTTPS 传输。

```bash
docker compose up -d --build
```

Compose 映射到 `127.0.0.1:3000`，与本地 `npm start` 二选一。在外层反向代理配置 HTTPS、保留主机名和请求体长度，允许至少 5 MiB 请求体。后台需要完整的 `Content-Length`，请让代理缓冲上传。不要缓存 `/api/` 或 `/admin`。会话保存在进程内，按单实例运行。

打开资源库复制 `https://你的域名/api/market.json`，在 Android「我的 → 设置 → 源市场」添加。市场只列出各资源当前发布的配置。应用可能复用同 ID 的旧脚本，更新脚本时请下载新版源文件并重新导入。详见[源市场清单](../docs/源市场清单.md)。

## 数据与维护

- 本地默认保存到 `.data/library.sqlite`，可通过 `AII_DATA_DIR` 指定独立目录。Docker 使用 `library` 命名卷，容器内路径 `/data`，与本地目录分开。资源元数据和原始包均在数据库中。
- 停止服务后备份整个数据目录或命名卷，保留 SQLite 的附属文件。恢复时将备份放回原位置，检查服务用户的读写权限后启动。删除命名卷会丢失所有上传记录。单独保管 `.env`。
- 下载中心读取 GitHub 最新正式版并检查版本、文件名、下载地址、大小和摘要。查询成功后缓存 10 分钟，网络异常时沿用上次结果或 `shared/release.json`。更新[根目录 3.x 更新清单](../android-update-v3.json)后运行 `npm run sync:release`，一并提交生成文件。仓库内 `npm run dev` 和 `npm run build` 自动同步。Docker 仅包含官网目录，使用 CI 核对过的生成文件。

## 验证

```bash
npm run check:release
npm run check
npm test
npm run build
npm run test:api
docker compose config --quiet
```

接口测试使用独立临时库和构建产物，覆盖管理登录、上传校验、草稿隔离、发布、市场、版本切换、重启和下架。真实播放仍需在 Android 端单独验证。
