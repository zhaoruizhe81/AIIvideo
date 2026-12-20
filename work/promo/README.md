# AIIvideo《光迹》

36 秒产品宣传片。`AIIvideo` 是 1920 × 1080 横版，`Portrait` 是 1080 × 1920 竖版。两个版本均为 60 fps，采用同一首原创配乐，各自独立编排画面。中文用苹方，英文字标用 Helvetica Neue，在 macOS 上复现排版最准确。

从 GitHub 下载 MP4：[横版](https://raw.githubusercontent.com/zhaoruizhe81/AIIvideo/main/docs/screenshots/cinema/light-trace.mp4) · [竖版](https://raw.githubusercontent.com/zhaoruizhe81/AIIvideo/main/docs/screenshots/cinema/light-trace-vertical.mp4)。[首页播放器](../../README.md#宣传片)使用 GitHub 视频附件。替换成片时，重新上传附件，将生成的 `https://github.com/user-attachments/assets/…` 地址独占一段，前后各留空行。横版直接展示，竖版放在折叠区内。

## 预览和导出

在仓库的 `work/promo/` 目录执行以下命令。使用 Node.js 22.13 以上的 22.x 版本或 Node.js 24 及以上版本。首次从 Git 克隆后，用 Python 3 从仓库内的真机截图生成画面素材。独立工程压缩包已包含这些素材，可以跳过这一步。

```bash
python3 -m venv .venv
.venv/bin/python -m pip install numpy scipy pillow
.venv/bin/python prepare.py
```

配乐已包含在 `public/master.wav`。预览和渲染无需访问内容源。

```bash
npm ci
npm run dev
```

在 Studio 中选择横竖版或封面。需要改文字或动效时，编辑 `src/Composition.tsx` 和 `src/Portrait.tsx`。品牌标志、镜头光线、设备和山景的逐帧计算在 `src/Optics.tsx`，封面在 `src/Poster.tsx`。镜头时间可以在 Studio 中查看，逐帧计算的图形和部分文案需改源码。

```bash
npm run lint
npx remotion render AIIvideo out/AIIvideo-Light-Trace.mp4 --concurrency=3 --jpeg-quality=95 --crf=16 --audio-bitrate=256k --color-space=bt709
npx remotion render Portrait out/AIIvideo-Vertical.mp4 --concurrency=2 --jpeg-quality=95 --crf=16 --audio-bitrate=256k --color-space=bt709
npx remotion still Cover out/AIIvideo-Cover.png
npx remotion still CoverPortrait out/AIIvideo-Vertical-Cover.png
```

`verify.py` 使用 FFmpeg、FFprobe、Pillow 和 zxing-cpp 检查格式、音轨时长、完整解码及动态码原始分片。安装 FFmpeg 后可以直接检查 README 中的两个版本。

```bash
.venv/bin/python -m pip install zxing-cpp
.venv/bin/python verify.py ../../docs/screenshots/cinema/light-trace.mp4
.venv/bin/python verify.py ../../docs/screenshots/cinema/light-trace-vertical.mp4
```

## 素材和剪辑

| 时间 | 镜头 |
|---|---|
| 0–4 秒 | 光束勾出应用顶栏标志 |
| 4–10 秒 | 首页、选集和媒体库 |
| 10–16 秒 | 动态码传输教学源，切入内容源管理 |
| 16–22 秒 | 进度停在 04:30，回到第 2 集 |
| 22–28 秒 | 转屏后穿过画框，进入原创日出山景 |
| 28–32 秒 | 本地历史、喜欢与收藏 |
| 32–36 秒 | 品牌和项目地址 |

真机界面取自项目 `docs/screenshots/cinema/`。画面中的海报来自用户导入的 AGE 动漫源，应用不内置片库，观看记录为演示数据。动态码对应 README 的 example.org 教学配置，仅作传输演示。转屏时的控件为动画示意。`prepare.py` 在原仓库内读取截图并生成山景分层，需要 NumPy、SciPy 和 Pillow。独立工程包内已有生成结果。

《光迹》用 120 BPM、A 大调、18 小节写成。`music/score.yaml` 为 onbgm 乐谱，`public/master.wav` 为无损混音。修改乐谱后用 `onbgm render music/score.yaml -o out/score --json` 重制，再用产物 `song.wav` 更新 `public/master.wav`。
