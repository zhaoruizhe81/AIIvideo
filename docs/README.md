# AIIvideo 文档

安装与使用见[项目首页](../README.md)。按任务查阅维护指南。

| 要做的事 | 从这里开始 |
|---|---|
| 本地构建、运行单测、检查 APK | [Android 工程](../work/android/README.md) |
| 查首屏、起播、切集内存与设备覆盖 | [性能基准与复测方法](性能基准.md) · [原始记录](benchmarks/) |
| 评估跨作品竖滑、首帧与续页 | [刷视频模式优化方案](刷视频模式优化方案.md) |
| 找代码入口、确认改动范围 | [模块划分](模块划分.md) · [刷视频接口契约](刷视频模式-roadmap.md#接口契约) |
| 调页面、检查 JS 桥 | [真机 WebView 调试](真机WebView调试.md) |
| 排查接口、封面、播放分片的网络差异 | [出站请求的两条通道](出站请求的两条通道.md) |
| 验收播放、发布 APK、排查自更新 | [开发说明](开发说明.md) |
| 维护本地数据 | [存储、迁移与备份](模块划分.md#4-本地片单与备份) |

## 内容源

1. 按[站点配置参考](站点配置参考.md)填写 JSON。纯接口示例见 [rest.json](../skill/aiivideo-source/examples/rest.json)。
2. 需要脚本时看 [Spider 接入规范](spider-接入规范.md)，对照[教学配置](../skill/aiivideo-source/examples/demo.json)与[脚本](../skill/aiivideo-source/examples/demo.js)运行[离线回放](../skill/aiivideo-source/examples/check.js)。
3. 打包 `.aiisource` 文件，或制作静态地址码、离线动态码，见[源文件格式与二维码分享](源文件格式.md)。
4. 分发多个源时看[源市场清单](源市场清单.md)。清单只列出可选源，不能作为单站配置使用。

## 资料归档

[历史记录](history/)保留当时的实现与结论，包括 [2026 年 10 月开发日志](history/2026-10-31-开发日志.md)和[已停用的前端热更新](history/2026-10-19-前端热更新.md)。

通用维护工具在 [work/scripts](../work/scripts/)，图标源文件在 [brand](brand/)。具体站点的 Spider、配置、采集样本及逆向笔记独立存放，主工程构建不依赖这些资料。

旧版资料包括[网络图](history/network-flow.png)、[验收截图](history/shots/)、[设计预览](history/design/home-mock.html)和[发布帖](history/posts/)。

新排查记录放在 `history/YYYY-MM-DD-主题.md`，长期有效的结论写回对应指南。首页图片放在 [screenshots](screenshots/)，保留已有源码引用的历史路径。
