# AIIvideo Android 构建与测试

从仓库根目录执行 `cd work/android`，下文命令都在这个目录运行。改代码前查[模块划分](../../docs/模块划分.md)，发版与维护见[开发说明](../../docs/开发说明.md)。

## 首次构建

准备 JDK 17、Android SDK Platform 36、Build Tools 35.0.0、Python 3 和 Node.js。使用仓库的 Gradle 8.11.1 Wrapper 与 Android Gradle 插件 8.10.1。在 `local.properties` 中填写 `sdk.dir`，例如 `sdk.dir=/Users/master/Library/Android/sdk`，按本机 SDK 绝对路径替换。`scripts/build.sh` 会检查这个文件，单设 `ANDROID_HOME` 仍会报缺文件。

```bash
./scripts/build.sh check    # 编译 debug Java、处理资源、合并 assets
./scripts/build.sh debug    # 生成调试包
```

APK 位于 `app/build/outputs/apk/debug/` 或 `app/build/outputs/apk/release/`，仅构建 `arm64-v8a`。调页面按[真机 WebView 调试](../../docs/真机WebView调试.md)安装 debug 包。

## 按改动选择检查

```bash
./scripts/build.sh jscheck                          # 转译后检查错误钩子、首启、动效、详情续播、媒体库、设置和更新
./gradlew :app:testDebugUnitTest --tests '*Library*Test'
./scripts/build.sh test                             # 强制重跑 JVM 单测，再做 jscheck
node ../../skill/aiivideo-source/examples/check.js   # 用合成数据验证脚本接口
```

- **前端**从 `app/src/main/assets/app.html` 进入。改站点模板时编辑 `site-default.json`，`genWebConfig` 会在同目录生成 `site-web.js`。`transpileAssets` 将前端输出到 `app/build/generated/assets/webview/`。APK 只打包这份产物，页面与源码不一致时先核对生成目录，再重新打包安装。不要手改生成文件或把源码目录再加入 `sourceSets`。
- **JVM 单测**看汇总中的失败和跳过数，分项结果在 `app/build/test-results/testDebugUnitTest/`。保留 `app/build.gradle.kts` 的 `org.json:json` 测试依赖，Android 测试桩会让 JSON 断言失真。
- **本地数据**的 Room 和桥接测试使用 Robolectric，首次执行需联网获取 Android 测试依赖。覆盖升级时核对旧片单迁移、切源隔离、逐集续播和备份合并。
- **Spider 离线回归**使用[教学示例](../../skill/aiivideo-source/examples/)。具体站点的脚本、配置和回放样本独立维护，Android 编译和单测不读取外部资料。另有站点工作区时按[验收与排错](../../skill/aiivideo-source/references/verify.md)核对实际断言数。

## 启动与播放基准

[性能基准](../../docs/性能基准.md)列出测试环境、设备覆盖、采集命令和每轮数据。直接运行 `node scripts/benchmark-summary.js` 可离线复算仓库中的结果，无需连接设备。实测使用空白模拟器、debug 包和本机合成 MP4，单独记录冷启动、普通与限速起播、连续上滑、持续播放。与下方页面切换回归分开运行。

## 跨作品刷视频回归

准备一台未配置内容源的专用 Android 14 ARM64 调试设备，安装 debug 包。主机需有 `adb`、Node.js 22.4 或更新版、带 libx264 的 FFmpeg 和 Python 3（Pillow 10.1 或更新版）。使用竖屏、系统默认长按时长和空闲的调试端口。

```bash
HG_SERIAL=emulator-5562 HG_CDP_PORT=9356 python3 -B scripts/android-feed-check.py --output "$TMPDIR/aii-feed"
```

脚本会重启并在结束时停止应用。它在本机生成 24 部有独立片号、底色和秒数编码的无声 MP4，临时通过 `adb reverse` 供设备读取。只在 WebView 内存中替换搜索、详情和逐集地址。每页 8 部，连续上滑 20 次，逐次采样屏幕色块和应用 PSS，再检查隐藏、撤销、回滑、进入详情和返回。返回位置从视频中的六个黑白格解码，允许与保存值相差 2 秒。

输出目录含缩略图和 `frames.json`。`--dwell` 控制各次采样后停留的秒数，默认 1.1。用 `--start 21` 可直接检查隐藏、回滑以及播放和暂停两种状态下的详情往返，此时预先装入全部作品，跳过连续上滑与续页验证。

单独加 `--compare` 可在普通和限速路径上各跑一次默认策略和省流量策略。每轮从第一部开始，首次匹配画面后第 8 秒和第 20 秒读取时间码。`compare.json` 按当前片和其他片统计本机 HTTP 服务累计写出的媒体正文，包含重复请求，不含协议头。限速路径每次请求延迟 250 毫秒，每个连接独立限速 512 kbit/s。省流量开关只在测试进程内覆盖，不更改设备上的设置。限速时若两次采样之间没有进展，脚本会保留结果并报错。

用 `--shared` 替代 `--compare` 可让当前作品和预热请求共用 512 kbit/s，输出 `shared.json`。再用 `--shared --silent-aac` 对照含静音 AAC 音轨的 MP4，输出 `shared-aac.json`。两轮使用相同画面，适合检查媒体封装对首帧后等待的影响。静音样片不能验证是否串音。

`feed-frame` 记录从吸附到播放器允许显示纹理的耗时，预热命中时纹理可能在吸附前就已就绪。此项不代表手指离屏到用户看见画面的延迟。音频、真实源和实际移动网络仍需分别验证。

## Android 页面切换性能回归

使用同一台未配置源、停在首页的 ARM64 测试模拟器。建议以 `-read-only -no-snapshot -gpu host` 启动，保持分辨率、动画倍率和宿主负载一致。安装 debug 包，打开系统动画，确保 `adb` 在 PATH 中，使用带全局 WebSocket 的 Node.js 22.4 或更新版。脚本会重启应用、重置应用帧统计、占用并释放指定转发端口。测试片单只在当前 WebView 内存中生成。

```bash
export HG_SERIAL=emulator-5562 HG_CDP_PORT=9356
adb -s "$HG_SERIAL" install -r /path/to/before.apk
HG_BASELINE=1 node scripts/android-motion.js > /tmp/aii-before.json
adb -s "$HG_SERIAL" install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
node scripts/android-motion.js /tmp/aii-before.json > /tmp/aii-after.json
```

单独运行 `node scripts/android-motion.js` 也会检查节点复用、追加、返回位置、取消手势、搜索和列表校正。默认预热一次，再往返 6 次「300 条收藏 → 设置 → 返回」，每步停留 600 毫秒。`HG_ROUNDS` 可设为 3 至 30。测量结束后才执行滚动等功能检查。`HG_BASELINE=1` 仅用于录入旧包，允许旧包缺少节点复用和分批加载。

把同一版本各轮结果单独保存后，可离线运行 `node scripts/android-motion.js --summary run1.json run2.json run3.json`。各耗时和元素数量取各轮中位数，复用次数与帧数求和，卡顿率按总帧数计算。新旧包分别汇总。测试数据使用无封面记录，图片调度由 `node scripts/cover-check.js` 单独验证。

`nodes` 是首屏内容元素数，`reused` 是首张卡片保持同一节点的返回次数。`js50/90` 是同步导航耗时，`raf90` 是 WebView 帧回调间隔，`p50/90` 来自 Android `dumpsys gfxinfo`，单位均为毫秒。`janky/frames` 可计算卡顿比例。比较时检查环境和往返次数，节点增加超过 10%、同步中位数超过基线的 1.25 倍再加 4 毫秒，或 Android P90 超过基线的 1.3 倍再加 16 毫秒，脚本以非零退出。这些阈值用于提示复测。模拟器受宿主负载影响，建议交替测三轮，另在真机验收手势和观感。

比较基线时，卡顿率增加超过 5 个百分点或 Android P50 增加超过 16 毫秒会在标准错误流单独告警。即使退出码为零也要检查帧稳定性。

## 发布包与设备检查

```bash
./scripts/build.sh build            # 构建 release，也是无参数时的默认动作
./scripts/build.sh verify           # 删除 app/build 和 .gradle，重跑测试、前端检查，构建并检查 release APK
SERIAL=设备号 ./scripts/build.sh install
```

缺少 `keystore.properties` 时 release APK **未签名**。`verify` 检查包内容，发布前仍需核对 [3.x 证书指纹](../../docs/开发说明.md#发版清单)。3.x 与 2.x 使用不同签名、相同包名 `com.huangguo.mobile`，无法跨这两代正式版覆盖安装。

`install` 会重新构建 release、覆盖安装、强停应用、清空 logcat，再冷启动检查进程和崩溃记录，截图存到 `.build/`。需要保留旧日志时先导出。多设备时显式指定 `SERIAL`，默认取第一台在线设备。
