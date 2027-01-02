#!/usr/bin/env python3
"""在专用空白调试设备上实刷跨作品列表，按视频内色块验片。需 adb、Node、ffmpeg 和 Pillow。"""
import argparse
import io
import json
import os
import re
import runpy
import subprocess
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from http.server import ThreadingHTTPServer
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).resolve().parent
PKG = 'com.huangguo.mobile'
media = runpy.run_path(str(HERE / 'benchmark-media.py'))
MediaHandler = media['MediaHandler']


class Videos(MediaHandler):
    def media_file(self, path):
        return self.server.files.get(path.replace('/slow/', '/normal/'))

    def throttle(self, deadline, size):
        if not self.server.shared:
            return super().throttle(deadline, size)
        # 共同预约发送时刻，空闲时不累计可突发的额度。锁外等待，避免阻塞统计。
        with self.server.lock:
            # 允许补偿一块（25 ms）的调度延迟，避免逐块累计误差。
            now = time.monotonic()
            last = self.server.next_chunk
            due = (now if now - last > 0.025 else last) + size / 64000
            self.server.next_chunk = due
        media['delay'](due - time.monotonic())
        return due

    def write_chunk(self, chunk):
        super().write_chunk(chunk)
        with self.server.lock:
            self.server.sent[self.path] = self.server.sent.get(self.path, 0) + len(chunk)

    def log_request(self, code='-', size='-'):
        if self.server.shared:
            print(f'{time.monotonic()-self.server.started:.2f}s {self.path} {code} {self.headers.get("Range")}', flush=True)
        file = self.media_file(self.path.partition('?')[0])
        if code == 416 and file and self.headers.get('Range') == f'bytes={file.stat().st_size}-':
            return  # VLC 在文件末尾探测下一个字节。
        if int(code) >= 400:
            print('媒体请求失败', code, self.path, self.headers.get('Range'), flush=True)


def color(number):
    return tuple(44 + (number // scale % 3) * 79 for scale in (1, 3, 9))


def make_videos(folder, audio=False):
    files = {}
    # 用黑白方格在视频中编码整秒，避免把传给播放器的起点误当作实际解码位置。
    clock = ','.join(f"drawbox=x={54+32*b}:y=246:w=20:h=20:c=white:t=fill:enable='mod(floor(t/{2**b}),2)'"
                     for b in range(6))
    for n in range(1, 25):
        image = Image.new('RGB', (288, 512), color(n))
        draw = ImageDraw.Draw(image)
        for b in range(6):
            draw.rectangle((54+32*b, 246, 73+32*b, 265), fill='black')
        draw.text((144, 188), f'{n:02}', anchor='mm', font=ImageFont.load_default(size=98),
                  fill='white', stroke_width=2, stroke_fill='black')
        target = folder / f'card-{n}.mp4'
        image.save(folder / 'card.png')
        subprocess.run(['ffmpeg', '-nostdin', '-loglevel', 'error', '-loop', '1', '-framerate', '12',
                        '-i', folder / 'card.png', '-f', 'lavfi', '-i', 'testsrc2=size=144x72:rate=12',
                        *(['-f', 'lavfi', '-i', 'anullsrc=r=44100:cl=stereo'] if audio else []),
                        '-filter_complex', 'overlay=72:320,' + clock, '-t', '45',
                        *(['-c:a', 'aac'] if audio else ['-an']), '-c:v', 'libx264', '-preset', 'ultrafast',
                        '-g', '12', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', target], check=True)
        files['/normal/' + target.name] = target
    return files


def run(*args):
    return subprocess.check_output(args, timeout=45, text=True).strip()


def adb(*args):
    return run('adb', '-s', os.environ['HG_SERIAL'], *args)


def ui(*args):
    return run('node', HERE / 'ui.js', *args)


def tap_text(label):
    adb('shell', 'uiautomator', 'dump', '/data/local/tmp/aii-feed.xml')
    tree = ET.fromstring(adb('shell', 'cat', '/data/local/tmp/aii-feed.xml'))
    for node in tree.iter('node'):
        if label in node.get('text', '') or label in node.get('content-desc', ''):
            x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
            adb('shell', 'input', 'tap', str((x1+x2)//2), str((y1+y2)//2))
            return
    raise RuntimeError(f'未找到按钮 {label}')


def screen():
    png = subprocess.check_output(['adb', '-s', os.environ['HG_SERIAL'], 'exec-out', 'screencap', '-p'], timeout=15)
    return Image.open(io.BytesIO(png)).convert('RGB')


def read_clock(image):
    w, h = image.size
    scale = min(w / 288, h / 512)
    bits = [image.getpixel((round(w/2 + (32*b - 80)*scale), h//2)) for b in range(6)]
    if any(max(pixel) > 30 and min(pixel) <= 225 for pixel in bits):
        raise RuntimeError(f'画面时间码不可读，色块 {bits}')
    return sum(1 << b for b, pixel in enumerate(bits) if min(pixel) > 225)


def check_frame(n, output, resume_ms=None, *, measure=False):
    deadline = time.monotonic() + 18
    while True:
        image = screen()
        w, h = image.size
        pixels = [image.getpixel((w * x // 10, h * 54 // 100)) for x in (3, 5, 7)]
        if all(max(abs(a - b) for a, b in zip(pixel, color(n))) < 22 for pixel in pixels):
            if measure:
                return read_clock(image)
            if resume_ms is not None:
                seconds = read_clock(image)
                if abs(seconds*1000-resume_ms) > 2000:
                    raise RuntimeError(f'返回预览位置不符，期望 {resume_ms} ms，画面 {seconds} 秒')
                print(f'返回首张匹配截图显示 {seconds} 秒', flush=True)
            if output:
                image.thumbnail((360, 800))
                image.save(output / f'{n:02}.png')
            return w, h
        if time.monotonic() > deadline:
            if output:
                image.save(output / 'failed.png')
            raise RuntimeError(f'期望作品 {n} 色块 {color(n)}，实际 {pixels}')
        time.sleep(0.15)


def check_return(w, h, output):
    x, y = str(w//2), str(h//2)
    adb('shell', 'input', 'swipe', x, y, x, y, '850')
    tap_text('本次隐藏')
    check_frame(22, None)
    adb('shell', 'input', 'swipe', x, y, x, y, '850')
    tap_text('撤销上次隐藏')
    check_frame(22, None)
    adb('shell', 'input', 'swipe', x, str(h//6), x, str(h*5//6), '275')
    check_frame(21, None)
    print('隐藏、撤销与回滑画面匹配', flush=True)
    check_detail(False)
    # 等上一轮进入播放器的控制条收起，再点击唤出，避免点击发生在窗口切换动画内。
    time.sleep(3.6)
    adb('shell', 'input', 'tap', x, y)
    # 播放时计时器持续更新，uiautomator 等待界面空闲时控制条可能已经消失。
    time.sleep(0.3)
    image = screen()
    if output:
        image.save(output / 'controls.png')
    gold = []
    for row in range(h*4//5, h):
        r, g, b = image.getpixel((w//2, row))
        if r > 220 and g > 155 and b < 135:
            gold.append(row)
    if len(gold) < w//24:
        raise RuntimeError('未找到控制栏中央播放键')
    adb('shell', 'input', 'tap', x, str((gold[0]+gold[-1])//2))
    check_detail(True)


def check_detail(paused):
    time.sleep(2)
    tap_text('看全集')
    ui('wait', '.detail-page', '--timeout', '10000')
    saved = json.loads(ui('eval', '''(() => {
      const {id, position, paused, hidden} = state.feedReturnContext;
      return {id, position, paused, hidden};
    })()'''))
    if saved['id'] != 'card-21' or saved['position'] < 1000 or saved['paused'] != paused or saved['hidden']:
        raise RuntimeError(f'详情快照不匹配 {saved}')
    adb('shell', 'input', 'keyevent', 'BACK')
    if paused:
        time.sleep(1)
        tap_text('点按继续播放')
    check_frame(21, None, saved['position'])
    print(f'进入详情和返回画面匹配，暂停 {paused}，记录预览点 {saved["position"]} ms', flush=True)


def exercise(server, args, profile='normal', saver=False):
    port = server.server_port
    adb('shell', 'am', 'force-stop', PKG)
    adb('shell', 'am', 'start', '-W', '-n', PKG + '/.MainActivity')
    ui('wait', '.source-welcome', '--timeout', '20000')
    pid = adb('shell', 'pidof', PKG)
    # 只替换合成源数据。续页、地址解析、桥、中继、播放器和手势均走应用实现。
    started = ui('eval', '''(() => {
      if (!HGSetup.unconfigured) return false;
      HGSetup.unconfigured = false;
      HGFeedPlayer.resetEpisodeUrls();
      if (COMPARE) HGFeedPrefs.dataSaver = () => SAVER;
      document.body.classList.remove('no-source');
      const page = p => ({items: Array.from({length:8}, (_,i) => {
        const n = (p-1)*8+i+1;
        return {id:'card-'+n, title:'作品 '+n, episodeCount:8};
      }), nextPage:p<3?p+1:null});
      const original = api;
      api = async (kind, params, ...rest) => {
        if (kind==='episode') return {url:'http://127.0.0.1:PORT/PROFILE/'+params.id+'.mp4'+(COMPARE?'?case=SAVER':'')};
        if (kind==='search') return page(params.page);
        if (kind==='detail') return {...params, title:'作品 '+params.id.slice(5), episodes:[{number:1}]};
        return original(kind, params, ...rest);
      };
      state.search = START_CARD === 1 ? page(1) : {items: [1,2,3].flatMap(p => page(p).items), nextPage:null};
      state.query = '作品';
      openFeedFrom('search','card-START_CARD');
      return true;
    })()'''.replace('PORT', str(port)).replace('START_CARD', str(args.start))
        .replace('PROFILE', profile).replace('COMPARE', json.dumps(args.compare)).replace('SAVER', json.dumps(saver)))
    if started != 'true':
        raise RuntimeError('需要未配置源的调试设备')
    if args.compare:
        check_frame(1, None)
        first = time.monotonic()
        if server.shared:
            print(f'{first-server.started:.2f}s 首张匹配画面', flush=True)
        samples = []
        for elapsed in (8, 20):
            time.sleep(max(0, first + elapsed - time.monotonic()))
            seconds = check_frame(1, None, measure=True)
            with server.lock:
                sent = {path: size for path, size in server.sent.items()
                        if path.startswith(f'/{profile}/') and path.endswith('?case=' + json.dumps(saver))}
            current = sum(size for path, size in sent.items() if '/card-1.mp4?' in path)
            other = sum(sent.values()) - current
            print(f'{profile} 省流量 {saver}，{elapsed} 秒时画面 {seconds} 秒，当前片 {current} B，其他片 {other} B', flush=True)
            if not current or (saver and other):
                raise RuntimeError(f'省流量对照异常 {sent}')
            samples.append({'elapsed': elapsed, 'videoSeconds': seconds, 'currentBytes': current, 'otherBytes': other})
        return {'profile': 'shared' if server.shared else profile, 'dataSaver': saver, 'samples': samples}
    result = []
    for n in range(args.start, 22):
        if n > args.start:
            adb('shell', 'input', 'swipe', str(w//2), str(h*5//6), str(w//2), str(h//6), '275')
        w, h = check_frame(n, args.output)
        info = adb('shell', 'dumpsys', 'meminfo', PKG)
        result.append(int(re.search(r'TOTAL PSS:\s+(\d+)', info).group(1)))
        print(f'作品 {n} 画面匹配，PSS {result[-1]} KiB', flush=True)
        time.sleep(args.dwell)
    log = adb('logcat', '-d', '--pid=' + pid, '-s', 'HG.Vlc:D')
    events = [line for line in log.splitlines() if 'feed-frame ' in line or 'feed-snap ' in line]
    if args.output:
        (args.output / 'frames.json').write_text(json.dumps({'pssKiB': result, 'events': events}, indent=2))
    print(f'连续上滑 {len(result)-1} 次，峰值 {max(result)/1024:.1f} MiB，纹理日志 {sum("feed-frame " in s for s in events)} 条')
    check_return(w, h, args.output)
    if args.interactive:
        input('保留本机视频服务供交互检查，按回车结束。')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--start', type=int, default=1, choices=(1, 21), help='从 21 开始只测隐藏、回滑与详情往返，不测续页')
    parser.add_argument('--dwell', type=float, default=1.1)
    parser.add_argument('--interactive', action='store_true')
    parser.add_argument('--compare', action='store_true', help='仅对照普通和限速路径开启省流量前后的媒体正文发送量')
    parser.add_argument('--shared', action='store_true', help='仅对照所有连接共享 512 kbit/s 时的默认和省流量策略')
    parser.add_argument('--silent-aac', action='store_true', help='保持画面不变，加入交错封装的静音 AAC 轨道')
    args = parser.parse_args()
    if args.shared and args.compare:
        parser.error('共享带宽对照与独立连接对照需分开运行')
    args.compare = args.compare or args.shared
    if args.compare and (args.start != 1 or args.interactive):
        parser.error('对照测试从首部开始，独立运行')
    if not os.getenv('HG_SERIAL') or args.dwell < 0:
        parser.error('指定 HG_SERIAL 和非负的停留时间')
    if args.output:
        args.output.mkdir(parents=True, exist_ok=True)
    os.environ['HG_PKG'] = PKG
    os.environ.setdefault('HG_CDP_PORT', '9356')
    os.environ.setdefault('HG_CDP_TIMEOUT', '20000')
    setting = 'secure immersive_mode_confirmations'
    original = adb('shell', 'settings get ' + setting)
    with tempfile.TemporaryDirectory() as work, ThreadingHTTPServer(('127.0.0.1', 0), Videos) as server:
        server.files = make_videos(Path(work), args.silent_aac)
        server.shared = args.shared
        server.started = time.monotonic()
        server.next_chunk = 0
        server.sent = {}
        server.lock = threading.Lock()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        address = f'tcp:{server.server_port}'
        adb('reverse', '--no-rebind', address, address)
        try:
            adb('shell', 'settings put ' + setting + ' confirmed')
            if args.compare:
                profiles = ('slow',) if args.shared else ('normal', 'slow')
                results = [exercise(server, args, profile, saver)
                           for profile in profiles for saver in (False, True)]
                if args.output:
                    report = 'shared.json' if args.shared else 'compare.json'
                    if args.silent_aac:
                        report = report.replace('.json', '-aac.json')
                    (args.output / report).write_text(json.dumps(results, indent=2))
                for case in results:
                    early, late = case['samples']
                    if late['videoSeconds'] <= early['videoSeconds'] or (case['profile'] == 'normal' and any(
                            abs(s['videoSeconds'] - s['elapsed']) > 2 for s in case['samples'])):
                        raise RuntimeError(f'播放进度异常 {case}')
            else:
                exercise(server, args)
        finally:
            server.shutdown()
            adb('shell', 'am', 'force-stop', PKG)
            adb('reverse', '--remove', address)
            adb('shell', 'settings delete ' + setting if original == 'null' else
                'settings put ' + setting + " '" + original.replace("'", "'\\''") + "'")
            subprocess.run(['adb', '-s', os.environ['HG_SERIAL'], 'forward', '--remove', 'tcp:' + os.environ['HG_CDP_PORT']])


if __name__ == '__main__':
    main()
