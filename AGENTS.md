# AIIvideo

- 直接在 `main` 开发。文档、注释、提交说明用中文，提交标题沿用 `fix:`、`feat:`、`docs:`、`chore:`、`release:` 等前缀。
- 改代码前查 `docs/模块划分.md` 的文件归属与跨模块约定。现行文档从 `docs/README.md` 进入。`docs/history/` 是现场记录，源码有链接，保留路径和原结论。

## 项目技能

制作宣传视频时，先读 `skill/remotion-best-practices/SKILL.md`。未安装时参考 [Remotion 官方技能](https://github.com/remotion-dev/skills/blob/5aa7ec5dea3e3f8dcb97345393b05a4f43648e1a/skills/remotion-best-practices/SKILL.md) 和 [创建指南](https://github.com/remotion-dev/skills/blob/5aa7ec5dea3e3f8dcb97345393b05a4f43648e1a/skills/remotion-best-practices/remotion-create/REFERENCE.md)。修改《光迹》前看 [工程说明](work/promo/README.md)。

制作、修复或打包 AIIvideo 内容源时，先读项目内的 [aiivideo-source](skill/aiivideo-source/SKILL.md)，按其中的验证步骤区分离线断言和实际播放。

## Android 构建与验证

在 `work/android/` 运行下列命令。使用 JDK 17、Android SDK 36、Python 3 和 Node.js。`build.sh` 会检查 `local.properties` 是否存在，需在其中写 `sdk.dir=<SDK 绝对路径>`，只设 `ANDROID_HOME` 过不了脚本检查。

```bash
./scripts/build.sh check                           # 编译 Java、处理资源、合并 assets
./scripts/build.sh jscheck                         # 转译、ES2017 解析、错误钩子、页面交互和更新回归
./scripts/build.sh test                            # 强制重跑 JVM 单测，再做前端检查
./gradlew :app:testDebugUnitTest --tests '*Library*Test'
node scripts/spider-all-check.js --only yhdm --verbose  # 去掉 --only yhdm 跑全部源
./scripts/build.sh verify                          # 删除 app/build 和 .gradle，重测、打 release 包并检查 APK
```

- JVM 单测保留 `org.json:json` 真实现，Android 测试桩会让 JSON 断言失真。
- Spider 离线回归单独运行，读取 `app/src/test/resources/spiders/`。退出码 0 仍可能有未实现、未配置或缺夹具的项，核对目标列。接源看 `docs/spider-接入规范.md`。
- WebView 远程调试仅在可调试构建开启。用 `./scripts/build.sh debug` 出包，按 `docs/真机WebView调试.md` 转发 9333 后运行 `node scripts/ui.js targets`。`SERIAL=设备号 ./scripts/build.sh install` 装的是 arm64 release 包。

## 改动边界

- 前端入口在 `work/android/app/src/main/assets/app.html`。`genWebConfig` 从 `site-default.json` 生成同目录的 `site-web.js`，随后 `transpileAssets` 转译到 `app/build/generated/assets/webview/`。APK 只打包后者，别手改产物或把源码目录再加进 `sourceSets`。
- `MainActivity.java` 内部类 `Bridge` 暴露 `AndroidHost.request(id, action, json)`。新指令加到 `BridgeCommands.registerCommands()`，线程调度归 `BridgeQueue`，保留 `dispatch()` 查表前对 `content-status` 的兼容应答。
- APK 更新地址集中在 `Endpoints.java`。接口与封面走 `AiiHttp`，播放中继走 `VlcRelay`，共用 `Outbound` 请求头和系统网络。详见 `docs/出站请求的两条通道.md`。
- 片单、逐集进度和搜索记录经 `AppStore` 存入 Room SQLite，按源身份隔离。保留字符串视频 ID，数据库操作放在后台。备份格式和旧数据迁移见 `LibraryData`。

## 发版

- `.github/workflows/android.yml` 做编译、JVM 单测和 APK 检查，发布仍需手动完成。缺少 `work/android/keystore.properties` 时 release 包未签名。保持 `applicationId` 为 `com.huangguo.mobile`，3.x 只用新签名，按 [发版清单](docs/开发说明.md#发版清单) 核对指纹。
- 改 `work/android/app/build.gradle.kts` 的 `versionCode`、`versionName` 后跑 `./scripts/build.sh verify`。前端热更已拆除，界面随 APK 发布。APK 只传 GitHub Release，不进 Git。
- 发布后更新并推送 `main` 根目录的 `android-update-v3.json`。旧签名通道 `android-update.json` 停在 2.1.0。`UpdateManager` 校验三段数字版本 `X.Y.Z`、标签 `vX.Y.Z`、文件名 `AIIvideo-vX.Y.Z-release.apk`、64 位十六进制 SHA-256 和正数 `size`。用最终签名包计算摘要和字节数。
