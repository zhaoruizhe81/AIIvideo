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

## 自带内容源

填一个地址接入一个站点：自建接口、苹果CMS 采集站，或者按适配器接的站，自动识别。不想用了删掉即可，应用本身不站队。

<p align="center"><img src="docs/screenshots/sources.jpg" alt="内容源管理、代理与恢复出厂设置"></p>

## 竖屏播放流

上下滑切集，左右划拖进度（一屏宽约 120 秒，拖动中中央显示目标位置），两条轴不抢。横屏只旋转播放区，滚动容器不动；倍速、画面翻转、断点续播都在。


## 详情与选集

单集、多集、多线路都能画出来。点进详情直接起播，不用来回跳。


## 收藏与观看历史

存在本机，**不登录也能用**。想跨设备同步再登录 —— 账号只服务于这一件事。

<p align="center"><img src="docs/screenshots/library.jpg" alt="我的：收藏与观看历史"></p>

## 搜索历史

点击搜索框、还没输入的时候浮出一块「搜索历史」：胶囊点一下拿那个词重搜，右上角
「清空」要确认。上限 20 条、最近在前、去重不分大小写；面板宽度跟搜索框现量对齐。
关键词存在本机，不进内容缓存 —— 换源之后这些词还在，「恢复出厂设置」会一起清掉。

## 网络代理

内置一个代理核心。粘一条分享链接就能用，也可以存一个订阅地址；认 vmess / vless /
trojan / shadowsocks / hysteria2 这几种。节点自己填，应用不预置任何一条。

测速会逐个连接节点，显示往返耗时，连接失败的节点标红。内容源可以指定需要代理的域名，其余域名直连。

## 安装

在运行 Android 8.0 及以上的 arm64 设备上，从 [Releases](https://github.com/zhaoruizhe81/AIIvideo/releases/latest) 下载并安装 APK。首次打开时填入源配置地址。

配置从哪来：自己写一份，或者用别人分享的。格式看 [站点配置参考](docs/站点配置参考.md) —— 完整字段表、响应形状、三道校验的报错对照，以及一份能直接抄的最小配置。

要自己写一个内容源（爬虫）见 [Spider 接入规范](docs/spider-接入规范.md) —— 配置字段、JS 侧的 `net`/`netAll` 契约、七个能力的返回形状、盾后站点怎么声明、90 秒预算和 4MB 上限这些硬约束，以及一份能跑的最小源和常见故障对照表。

设置里的「恢复出厂设置」会退出登录、清掉片单/缓存/内容源/代理，重启落回「设置源」那一屏。账号和云端片单不动，重新登录就回来。

## 许可与致谢

- 源码以 [GPL-3.0](LICENSE) 许可证开源。
- 应用外壳基于一个已有的安卓应用改造。早期以补丁集形式维护，2026-10-17 起是独立的 Gradle 源码工程。
- 「壳 + 自带源」这个交互范式来自 [TVBox](https://github.com/o0HalfLife0o/TVBoxOSC) 一系。

## 开发

[Android 构建与测试](work/android/README.md) · [维护与发版](docs/开发说明.md) · [全部文档](docs/README.md)
