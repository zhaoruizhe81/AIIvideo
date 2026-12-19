# AIIvideo Android 构建与测试

从仓库根目录执行 `cd work/android`，下文命令都在这个目录运行。改代码前查[模块划分](../../docs/模块划分.md)，发版与维护见[开发说明](../../docs/开发说明.md)。

## 首次构建

准备 JDK 17、Android SDK Platform 36、Python 3 和 Node.js。在 `local.properties` 中填写 `sdk.dir`，例如 `sdk.dir=/Users/master/Library/Android/sdk`，按本机 SDK 绝对路径替换。`scripts/build.sh` 会检查这个文件，单设 `ANDROID_HOME` 仍会报缺文件。

```bash
./scripts/build.sh check    # 编译 debug Java、处理资源、合并 assets
./scripts/build.sh debug    # 生成调试包
```

APK 位于 `app/build/outputs/apk/debug/` 或 `app/build/outputs/apk/release/`，仅构建 `arm64-v8a`。调页面按[真机 WebView 调试](../../docs/真机WebView调试.md)安装 debug 包。

## 按改动选择检查

```bash
./scripts/build.sh jscheck                          # 转译、ES2017 解析、错误钩子、收藏和更新回归
./gradlew :app:testDebugUnitTest --tests '*NetRouteTest'
./scripts/build.sh test                             # 强制重跑 JVM 单测，再做 jscheck
node scripts/spider-all-check.js --only yhdm --verbose
```

- **前端**从 `app/src/main/assets/app.html` 进入。改站点模板时编辑 `site-default.json`，`genWebConfig` 会在同目录生成 `site-web.js`。`transpileAssets` 将前端输出到 `app/build/generated/assets/webview/`。APK 只打包这份产物，页面与源码不一致时先核对生成目录，再重新打包安装。不要手改生成文件或把源码目录再加入 `sourceSets`。
- **JVM 单测**看汇总中的失败和跳过数，分项结果在 `app/build/test-results/testDebugUnitTest/`。保留 `app/build.gradle.kts` 的 `org.json:json` 测试依赖，Android 测试桩会让 JSON 断言失真。
- **Spider 离线回归**需单独运行，夹具在 `app/src/test/resources/spiders/`。去掉 `--only yhdm` 可检查全部源。退出码 0 也要核对目标能力列，`—` 未实现、`⊘` 未配置、`⚠` 缺夹具都不算通过验证。接源见 [Spider 接入规范](../../docs/spider-接入规范.md)。

## 发布包与设备检查

```bash
./scripts/build.sh build            # 构建 release，也是无参数时的默认动作
./scripts/build.sh verify           # 删除 app/build 和 .gradle，重跑测试、前端检查，构建并检查 release APK
SERIAL=设备号 ./scripts/build.sh install
```

缺少 `keystore.properties` 时 release APK **未签名**。`verify` 检查包内容，发布前仍需确认签名。覆盖安装须沿用原签名和包名 `com.huangguo.mobile`。

`install` 会重新构建 release、覆盖安装、强停应用、清空 logcat，再冷启动检查进程和崩溃记录，截图存到 `.build/`。需要保留旧日志时先导出。多设备时显式指定 `SERIAL`，默认取第一台在线设备。
