<h1 align="center">
  <a href="#宣传片"><img src="docs/screenshots/cinema/light-trace.jpg" width="100%" alt="AIIvideo · 把影院装进口袋。点击定位到下方的《光迹》播放器"></a>
</h1>

<p align="center">
  <strong><a href="https://aiivideo.149.104.21.177.sslip.io/">官方网站</a></strong>　·　<strong><a href="https://aiivideo.149.104.21.177.sslip.io/library">资源库</a></strong>　·　<strong><a href="https://github.com/zhaoruizhe81/AIIvideo/releases/latest">下载 APK</a></strong>
</p>

<p align="center">
  <a href="#宣传片">宣传片</a>　·　<a href="#添加内容源">添加内容源</a>　·　<a href="#备份与换机">备份与换机</a>　·　<a href="#性能与兼容性">性能与兼容性</a>　·　<a href="docs/README.md">开发文档</a>
</p>

<p align="center">
  <a href="https://github.com/zhaoruizhe81/AIIvideo/releases/latest"><img alt="最新发布版" src="https://img.shields.io/github/v/release/zhaoruizhe81/AIIvideo?style=flat-square&amp;color=ffca45&amp;label=Release&amp;logo=github"></a>
  <img alt="Android 8.0 及以上，arm64-v8a" src="https://img.shields.io/badge/Android_8.0%2B-arm64--v8a-303239?style=flat-square&amp;logo=android&amp;logoColor=white">
  <a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-303239?style=flat-square"></a>
</p>

**AIIvideo 是一款可自选内容源的 Android 开源播放器。** 从首页接着看上次那一集，或上下滑动切集。喜欢、收藏和逐集进度按源分开保存在手机上，无需注册账号。

> **2.x 用户请先读**　3.0 改用新签名，需要卸载旧版再安装。卸载会清空本机数据，请先[保存来源和记录](#备份与换机)。请从本仓库的 GitHub Releases 下载。

> 应用不内置片库。首次打开可以先浏览「我的」、调整外观或恢复备份。宣传片中的动态码仅用于演示。截图和使用说明对应当前仓库源码，已发布 APK 的功能以 [Release 说明](https://github.com/zhaoruizhe81/AIIvideo/releases) 为准。

## 宣传片

**《光迹》**　36 秒 · 1080p · 60 帧/秒。点击播放器中的扬声器图标，开启原创配乐。

https://github.com/user-attachments/assets/bdff2c2e-04d3-445f-9aaf-b53ecb2faae7

<details>
<summary><strong>展开观看竖屏版 · 9:16</strong></summary>

https://github.com/user-attachments/assets/3fa98eaa-2be7-4261-a9d7-29cf4319ffe2

</details>

## 添加内容源

首次使用时，先到[官网下载页](https://aiivideo.149.104.21.177.sslip.io/download)获取 APK，安装到 Android 8.0 及以上的 `arm64-v8a` 设备。打开[官网资源库](https://aiivideo.149.104.21.177.sslip.io/library)，选一个信任的内容源。在手机上可以直接下载源文件，在电脑上可以打开二维码供手机扫描。

首次打开 AIIvideo，在「添加你的片库」页面点「扫码添加（含相册）」或「导入 .aiisource 文件」。以后可以从 **我的 → 设置 → 内容源** 继续添加。详见[官网导入指南](https://aiivideo.149.104.21.177.sslip.io/guide)。

| 你拿到的是 | 在手机上怎么做 |
| --- | --- |
| **`.aiisource` 文件** | 选「导入源文件」，核对源名称、作者、访问域名和脚本，确认后切换到新源。 |
| **二维码图片或 GIF** | 选「扫码（含相册）」。可以对准另一块屏幕，也可以从相册选择原图，无需授予相机权限。 |
| **单个源的 HTTPS 链接** | 选「通过地址添加」，粘贴 `.json` 配置地址。 |
| **源市场订阅地址** | 在[资源库](https://aiivideo.149.104.21.177.sslip.io/library)点「复制地址」，粘贴到 **我的 → 设置 → 源市场**，点「使用这个市场」，再按需添加源。 |

<details>
<summary><strong>展开试扫动态二维码 · 离线传输演示</strong></summary>

<p align="center">
  <a href="docs/screenshots/cinema/fountain.gif"><img src="docs/screenshots/cinema/fountain.gif" width="320" alt="6 帧循环的 BC-UR 动态二维码，内容为 example.org 教学配置"></a>
</p>

用 AIIvideo 扫描上方动图，或下载 [GIF 原图](docs/screenshots/cinema/fountain.gif) 从相册识别。每轮约 3.9 秒，看到「二维码演示」预览即可取消。示例使用 [example.org 教学配置](skill/aiivideo-source/examples/rest.json)，仅用于体验传输，不提供可播放内容。

静态码保存的是配置或清单地址，确认后需要联网获取。动态码通过 BC-UR 喷泉码传输完整源文件，可以从中途开始扫。漏掉几帧时继续对准屏幕，等分片恢复完成后核对预览。

从相册导入请保留原始 GIF，单帧截图通常只含一部分数据。动态码最多传输 **128 KiB**，更大的包请直接传文件。文件和动态码均可离线导入，浏览和播放仍可能需要联网。

详见[源文件格式与二维码分享](docs/源文件格式.md)。

</details>

## 从首页到下一集

<p align="center">
  <a href="docs/screenshots/cinema/featured.jpg"><img width="31%" src="docs/screenshots/cinema/featured.jpg" alt="首页推荐炎炎消防队，下方可横滑继续观看"></a>&nbsp;
  <a href="docs/screenshots/cinema/episodes.jpg"><img width="31%" src="docs/screenshots/cinema/episodes.jpg" alt="教室危机详情，续播第 2 集或选择其他集数"></a>&nbsp;
  <a href="docs/screenshots/cinema/history.jpg"><img width="31%" src="docs/screenshots/cinema/history.jpg" alt="媒体库按影片展示集号、观看时间与进度条"></a>
</p>

<p align="center"><sub>Android 14 真机截图，点击可放大。片目和海报来自用户导入的 AGE 动漫源，片单和进度为演示数据。</sub></p>

- **接着看**　首页「继续观看」可横滑选择最近的影片。详情页标出上次看到的集数和进度，也可以直接选集。
- **竖屏播放**　追剧时上下滑动切集，刷视频模式下则切换影片。左右拖动可预览目标时间。播放器还支持倍速、横屏和画面翻转。
- **整理片单**　「喜欢」和「收藏」互相独立。在「我的」里搜索片名、批量整理记录，切回原来的源还能找到之前的进度。

### 横竖屏播放

<p align="center">
  <a href="docs/screenshots/cinema/portrait.jpg"><img width="16%" src="docs/screenshots/cinema/portrait.jpg" alt="竖屏播放，底部为进度、快退、暂停和倍速控件"></a>&nbsp;
  <a href="docs/screenshots/cinema/landscape.jpg"><img width="79%" src="docs/screenshots/cinema/landscape.jpg" alt="横屏播放，左右留出触控空间"></a>
</p>

<p align="center"><sub>播放截图取自本地播放的 <a href="https://media.w3.org/2010/05/bunny/trailer.mp4">Big Buck Bunny 预告片</a>，© 2008 Blender Foundation · <a href="https://creativecommons.org/licenses/by/3.0/">CC BY 3.0</a>。</sub></p>

### 刷视频选片（3.0.3 更新）

在「我的 → 设置 → 播放器」开启「刷视频模式」，点列表里的作品即可预览，上下滑动切换作品。点「看全集」进入详情，返回时会保留预览位置和暂停状态。想接着预览看，可以点「从预览处继续」。正常追剧仍按原进度续播。

长按画面可在本次列表隐藏作品，也可以撤销。在设置里可以按内容源开启省流量、设置片名过滤词或调整首页排序。搜索结果保留原顺序。详见[刷视频优化与测试记录](docs/刷视频模式优化方案.md)。

### 离线下载（3.0.2 起）

在详情页点「选集」旁的「下载」，勾选一集或多集。默认仅通过 Wi-Fi 下载视频，解析剧集地址仍需联网。内容源提供多档清晰度时可以选择画质。

打开「我的 → 我的下载」可暂停、继续或重试。点「管理」后可以按集删除，也可以先勾选一集，再点「选中整部」。切换或移除内容源后，已下载的剧集仍可从这里离线播放和续播。清理内容缓存会保留视频，恢复出厂设置或卸载应用会删除视频。

支持 MP4 和非加密 HLS 点播（TS、fMP4）。直播、加密清单和需要单独下载音轨或字幕的清单暂不支持。MP4 续传需要服务器支持分段请求并提供强 ETag，否则会从头下载。

## 备份与换机

**2.x 升级到 3.x** 请先另存源地址，截图或手动记下片单和进度。卸载会删除本机记录，3.x 不再提供旧账号登录和云同步。

**3.x 换机** 请分别保存内容源和观看记录。数据备份不包含源配置、视频或播放偏好。

| 需要保留 | 旧手机 | 新手机 |
| --- | --- | --- |
| 内容源 | 「设置 → 内容源 → 导出当前源」，多个源分别导出 | 导入对应的 `.aiisource` 文件 |
| 所有源的片单、逐集进度和搜索记录 | 「设置 → 本机数据管理 → 导出备份」 | 在「本机数据管理」中选「从文件恢复」，相同记录保留较新版本 |

源文件可能含访问令牌或私有地址。源文件和 JSON 备份均为明文，备份上限为 **16 MiB**。请妥善保管，恢复出厂设置前先确认两类文件都已保存。

<details>
<summary>查看内容源与设置界面</summary>

<p align="center">
  <a href="docs/screenshots/cinema/import.jpg"><img width="40%" src="docs/screenshots/cinema/import.jpg" alt="内容源管理，导出当前源或分享动态码"></a>&nbsp;
  <a href="docs/screenshots/cinema/preferences.jpg"><img width="40%" src="docs/screenshots/cinema/preferences.jpg" alt="设置中的本机数据管理、播放器和外观选项"></a>
</p>

</details>

<details>
<summary>记录上限与清理范围</summary>

- 3.x 的备份导入只恢复兼容的本机备份文件。保管好源文件和备份，后续 3.x 正式版使用同一签名覆盖升级。
- 每个源保留最近观看的 50 部影片和 20 条搜索词。搜索历史按时间倒序排列，忽略大小写去重。
- 清除内容缓存会保留搜索记录。**恢复出厂设置会删除全部内容源、片单、搜索历史、偏好和缓存，且不可撤销。**

</details>

## 性能与兼容性

2026-12-27 在两种 Android 14 ARM64 模拟器上实测本地 3.0.1 debug 开发构建。首屏取未添加内容源时的欢迎页，起播用同一段 360p H.264 无声测试片。耗时列出中位数。

| 测试项目 | 手机模拟器 · 1080 × 2400 | 平板模拟器 · 2560 × 1600 |
| --- | --- | --- |
| 欢迎页冷启动，各 10 次 | 2035.5 ms | 3063 ms |
| 本机起播，不限速 | 203.5 ms，成功 10/10 | 268.5 ms，成功 10/10 |
| 限速起播，输出就绪后等 3 秒 | 成功 0/10 | 成功 0/10 |
| 限速对照，输出就绪后等 12 秒 | 成功 3/3 | 成功 3/3 |
| 上滑 20 次，进程 PSS 采样峰值与退出集号 | 164.6 MiB，第 17 集 | 142.2 MiB，第 13 集。复测 142.9 MiB，第 18 集 |
| 持续播放 10 分钟 | 41 次采样进程一致，退出进度 600.4 秒 | 未测 |

<img src="docs/benchmarks/memory.svg" width="100%" alt="应用进程内存（PSS）变化曲线。上图对比手机和平板连续上滑 20 次的三轮采样，下图展示手机持续播放 10 分钟的采样。" />

起播耗时从请求发出计至 VLC 视频输出就绪。15 秒内就绪，按表中时间等待后退出，无错误且进度至少 1 秒才计为成功。不限速时也等 3 秒。限速条件为每连接 512 kbit/s、每请求延迟 250 ms。

**有两项未达预期。** 限速下，两种配置都收到了视频输出事件，但再等 3 秒退出时进度仍为零。延长等待的对照组单独统计。连续上滑从第 1 集开始，三轮都没到预期的第 21 集。此次未覆盖公网片源、实体设备或其他 Android 版本。

[完整数据与复测步骤](docs/性能基准.md) · [逐次采样记录](docs/benchmarks/)

## 制作内容源与参与开发

| 想做什么 | 参考资料 |
| --- | --- |
| 编写第一个源 | [站点配置参考](docs/站点配置参考.md) · [Spider 接入规范](docs/spider-接入规范.md) · [离线教学示例](skill/aiivideo-source/examples/) |
| 打包、分享或维护多个源 | [源文件与二维码](docs/源文件格式.md) · [源市场清单](docs/源市场清单.md) · [项目内制源 Skill](skill/aiivideo-source/SKILL.md) |
| 本地构建与调试 | [Android 工程](work/android/README.md) · [模块划分](docs/模块划分.md) · [真机 WebView 调试](docs/真机WebView调试.md) |
| 排查网络或发布新版 | [出站请求](docs/出站请求的两条通道.md) · [维护与发版](docs/开发说明.md) · [文档索引](docs/README.md) |
| 重新剪辑《光迹》 | [Remotion 工程与渲染步骤](work/promo/README.md) · [原创配乐乐谱](work/promo/music/score.yaml) |

接口、封面和视频都走设备的系统网络。旧源中的 `net.proxy` 配置已停用。

## 许可

本仓库的源码以 [GPL-3.0](LICENSE) 许可发布。官网与资源库服务单独维护，后续源码不再随本仓库发布。
