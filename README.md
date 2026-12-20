<p align="center"><img src="docs/screenshots/icon.svg" alt="AIIvideo" width="88"></p>

<h1 align="center">AIIvideo</h1>

<p align="center">
<a href="https://github.com/zhaoruizhe81/AIIvideo/releases/latest"><img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-D69C04?style=flat-square&logo=android&logoColor=white"></a>
<a href="https://github.com/zhaoruizhe81/AIIvideo/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/zhaoruizhe81/AIIvideo?style=flat-square&color=D69C04&label=Release&logo=github&logoColor=white"></a>
<a href="LICENSE"><img alt="License GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-D69C04?style=flat-square&logo=gnu&logoColor=white"></a>
</p>

<p align="center"><b>一个安卓播放器壳。内容源由你决定。</b></p>

<p align="center">装完是空的 —— 不自带任何内容，第一次打开停在「设置源」。</p>

## 首页

轮播、分类胶囊、精选推荐，形状全部由源配置决定。换一个源就换一套界面，没有哪个入口是被硬留下来的。

<p align="center"><img src="docs/screenshots/home.jpg" alt="首页：轮播、分类胶囊、精选推荐"></p>

## 添加内容源

首次打开直接进入首页。可以先浏览「我的」、调整设置或恢复备份。准备好后，在首页或「我的 → 设置 → 内容源」导入 `.aiisource` 文件，核对名称、作者、域名和脚本后确认安装。也可以填写在线配置地址。

也可以扫码或从相册选择二维码图片、GIF。静态码指向 HTTPS 源配置或清单，动态码通过 BC-UR 喷泉码传输完整单站源文件，漏帧时可继续扫描恢复。进入「内容源」可导出当前源或向另一部手机展示二维码。配置可能含访问令牌，分享前请检查。制作方法见[源文件与二维码](docs/源文件格式.md)。

接口、封面和视频都使用设备的系统网络。旧配置中的 `net.proxy` 不再生效。

## 竖屏播放流

上下滑切集，左右划拖进度（一屏宽约 120 秒，拖动中中央显示目标位置），两条轴不抢。横屏只旋转播放区，滚动容器不动；倍速、画面翻转、断点续播都在。


## 详情与选集

单集、多集、多线路都能画出来。点进详情直接起播，不用来回跳。


## 点赞、收藏与观看历史

点赞和收藏互相独立。片单、每集播放进度和搜索记录都保存在本机 SQLite，按内容源分开。切回原来的源就能继续看。应用没有账号系统和云同步。

从旧版升级时，应用会一次性合并本机匿名记录和当前账号的本机记录。其他账号的旧记录保留在原位置，不会自动导入。没有来源标记的记录归入首次迁移时使用的源。

换机前在「我的 → 设置 → 本机数据」导出 JSON 备份，在新设备添加相同的源并恢复。备份包含所有源的片单、进度和搜索记录，不含源配置、视频或播放偏好。恢复时按时间合并。文件为明文，最大 16 MiB，请妥善保管。

## 搜索历史

点击搜索框、还没输入的时候浮出一块「搜索历史」：胶囊点一下拿那个词重搜，右上角
「清空」要确认。上限 20 条、最近在前、去重不分大小写；面板宽度跟搜索框现量对齐。
清除内容缓存会保留搜索记录。

## 安装

在运行 Android 8.0 及以上的 arm64 设备上，从 [Releases](https://github.com/zhaoruizhe81/AIIvideo/releases/latest) 下载并安装 APK。

配置从哪来：自己写一份，或者用别人分享的。格式看 [站点配置参考](docs/站点配置参考.md) —— 完整字段表、响应形状、三道校验的报错对照，以及一份能直接抄的最小配置。

要自己写一个内容源（爬虫）见 [Spider 接入规范](docs/spider-接入规范.md) —— 配置字段、JS 侧的 `net`/`netAll` 契约、七个能力的返回形状、盾后站点怎么声明、90 秒预算和 4MB 上限这些硬约束，以及一份能跑的最小源和常见故障对照表。

**恢复出厂设置会清除所有来源的本地记录、缓存和内容源。** 需要保留片单时请先导出备份。

## 许可与致谢

- 源码以 [GPL-3.0](LICENSE) 许可证开源。
- 应用外壳基于一个已有的安卓应用改造。早期以补丁集形式维护，2026-10-17 起是独立的 Gradle 源码工程。
- 「壳 + 自带源」这个交互范式来自 [TVBox](https://github.com/o0HalfLife0o/TVBoxOSC) 一系。

## 开发

[Android 构建与测试](work/android/README.md) · [维护与发版](docs/开发说明.md) · [全部文档](docs/README.md)
