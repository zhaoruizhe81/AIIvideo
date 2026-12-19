# 真机 WebView 调试

`MainActivity` 只在应用带 `FLAG_DEBUGGABLE` 时开启 WebView 远程调试。使用 debug 包，`./scripts/build.sh install` 装的是 release。构建环境见 [Android 构建与测试](../work/android/README.md)。

## 安装并连接

从仓库根目录进入 `work/android`。确保 `adb` 在 `PATH` 中，手机已开启 USB 调试并授权。`ui.js` 需要 Node.js 全局 `WebSocket`，下方检查应输出 `function`。

```bash
cd work/android
node -p 'typeof WebSocket'
adb devices
export HG_SERIAL='替换为状态为 device 的设备号'
./scripts/build.sh debug
adb -s "$HG_SERIAL" install -r "$(cat .build-last-apk)"
adb -s "$HG_SERIAL" shell am start -n com.huangguo.mobile/.MainActivity
node scripts/ui.js targets
```

`debug` 成功后立即安装，后续构建会覆盖 `.build-last-apk`。若报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，检查已装包与调试包的签名。两者共用包名，签名不同时可换测试机，卸载原包会清除应用数据。

确认 `targets` 输出里有 URL 包含 `app.html` 的 `page`。空列表也可能退出 0。[ui.js](../work/android/scripts/ui.js) 每次运行都会查当前 PID，把本机 `9333` 转发到 `webview_devtools_remote_<PID>`。执行页面命令时优先选 `app.html`，找不到就选第一个带调试地址的页面。

## 验证页面与桥

```bash
node scripts/ui.js eval 'location.href'
node scripts/ui.js wait '#content' --timeout 8000
node scripts/ui.js assert '#content' --count 1
node scripts/ui.js text '#content'
node scripts/ui.js eval 'typeof bridgeCall'
node scripts/ui.js eval 'bridgeCall("app-version", {})'
```

`typeof bridgeCall` 应返回 `function`。`eval` 会等待 Promise，版本查询应返回 `version` 和 `debug: true`。这条只读指令可单独验证桥的往返。若报「未知请求」，核对 `app.js` 中的 `AndroidHost.request(id, action, json)` 和 `MainActivity.registerCommands()`。`content-status` 在 `dispatch()` 查表前单独应答。

`wait` 只等节点出现，`assert --count` 包括隐藏节点，`assert --text` 只查首个匹配节点的内文。断言失败退出 1。点击前确认控件已显示，例如设置按钮可见时执行 `node scripts/ui.js click '#header-settings'`。点击后再检查目标页面内容。原生播放器和系统弹窗需用 Android 的 UI 自动化工具检查。

## 排障与收尾

| 现象 | 检查方法 |
|---|---|
| 找不到进程或页面 | 用 `adb -s "$HG_SERIAL" shell pidof com.huangguo.mobile` 确认进程。应用重启后重跑 `targets`，等主页面加载完成再查 `location.href`。 |
| 连接失败或端口冲突 | 用 `adb forward --list` 核对设备和 PID。可先 `export HG_CDP_PORT=9334` 再重跑 `targets`，避免覆盖其他会话的转发。 |
| `Runtime.evaluate` 超时 | 单次调用默认 8000 毫秒，慢请求可先 `export HG_CDP_TIMEOUT=60000`。`wait --timeout` 控制等待节点的时长。 |
| 桥有返回但页面异常 | 对照 DOM 与 `adb -s "$HG_SERIAL" logcat -s 'AIIvideo:*'`。涉及写盘时重启后复查状态，崩溃记录用 `adb -s "$HG_SERIAL" logcat -b crash -d`。 |

需要手动连接调试器时，在 `targets` 成功后查看当前页面的 `webSocketDebuggerUrl`。进程或页面重建后重新获取地址。结束调试时移除本次转发。

```bash
curl -fsS "http://127.0.0.1:${HG_CDP_PORT:-9333}/json/list"
adb -s "$HG_SERIAL" forward --remove "tcp:${HG_CDP_PORT:-9333}"
```
