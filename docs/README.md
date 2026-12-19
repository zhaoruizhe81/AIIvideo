# AIIvideo 文档

安装与使用见[项目首页](../README.md)。按任务查阅维护指南。

| 要做的事 | 从这里开始 |
|---|---|
| 本地构建、运行单测、检查 APK | [Android 工程](../work/android/README.md) |
| 找代码入口、确认改动范围 | [模块划分](模块划分.md) · [刷视频接口契约](刷视频模式-roadmap.md#接口契约) |
| 调页面、检查 JS 桥 | [真机 WebView 调试](真机WebView调试.md) |
| 排查接口、封面、播放分片的网络差异 | [出站请求的两条通道](出站请求的两条通道.md) |
| 验收播放、发布 APK、排查自更新 | [开发说明](开发说明.md) |
| 维护服务端 | [账号与同步](../server/account/README.md) · [管理后台](../server/admin/README.md) · [埋点与统计](../server/track/README.md) |

## 内容源

1. 按[站点配置参考](站点配置参考.md)填写 JSON。单站示例见 [samples/spiders](samples/spiders/)。
2. 需要脚本时看 [Spider 接入规范](spider-接入规范.md)。按同名文件对照 [JS 实现](../work/android/app/src/test/resources/spiders/)，在 Android 工程运行离线回归。
3. 分发多个源时看[源市场清单](源市场清单.md)。清单只列出可选源，不能作为单站配置使用。

## 资料归档

[历史记录](history/)保留当时的实现与结论，包括 [2026 年 10 月开发日志](history/2026-10-31-开发日志.md)和[已停用的前端热更新](history/2026-10-19-前端热更新.md)。

源维护脚本在 [work/scripts](../work/scripts/)，图标源文件在 [brand](brand/)。AGE 播放层的[协议笔记与离线工具](agedm-播放层逆向/)单独保留。

旧版资料包括[网络图](history/network-flow.png)、[验收截图](history/shots/)、[单站配置快照](history/sources/)、[设计预览](history/design/home-mock.html)和[发布帖](history/posts/)。原 `server/p91/` 已[停服归档](history/p91/)，旧服务与现行统计服务都使用端口 8092。

新排查记录放在 `history/YYYY-MM-DD-主题.md`，长期有效的结论写回对应指南。首页图片放在 [screenshots](screenshots/)，保留已有源码引用的历史路径。
