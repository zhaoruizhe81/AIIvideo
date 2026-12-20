"""把本地 .aiisource 转为循环 GIF 和离线 HTML，或把 HTTPS 地址转为 PNG。"""
import argparse
import base64
from contextlib import ExitStack
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import subprocess
import unicodedata
import zipfile
import zlib
from urllib.parse import urlsplit

import qrcode
from qrcode.exceptions import DataOverflowError
from qrcode.util import MODE_ALPHA_NUM, QRData


LIMIT = 131072
CHUNK = 300
NODE_DIR = Path(__file__).resolve().parents[3] / 'work/android/.build/qr-node'
UR_ENCODER = '''
const { UR, UREncoder } = require('@ngraveio/bc-ur');
const ur = UR.fromBuffer(require('node:fs').readFileSync(0));
const encoder = new UREncoder(ur, Number(process.argv[1]), 0, 10);
const k = encoder.fragmentsLength;
for (let i = 0; i < (k === 1 ? 1 : 2 * k); i++) {
  console.log(encoder.nextPart().toUpperCase());
}
'''
ENTRIES = {'manifest.json': 16384, 'site.json': 1048576, 'spider.js': 2097152}


def frames(raw, legacy=False):
    if not 1 <= len(raw) <= LIMIT:
        raise ValueError('二维码仅支持 1 到 131072 字节，大包请使用文件导入')
    if not legacy:
        if not (NODE_DIR / 'node_modules/@ngraveio/bc-ur').is_dir():
            raise RuntimeError('请按 references/qr.md 安装本地 @ngraveio/bc-ur 依赖')
        result = subprocess.run(['node', '-e', UR_ENCODER, str(CHUNK)], cwd=NODE_DIR,
                                input=raw, capture_output=True)
        if result.returncode:
            raise RuntimeError(result.stderr.decode(errors='replace'))
        yield from result.stdout.decode('ascii').splitlines()
        return
    digest = hashlib.sha256(raw).hexdigest()
    total = (len(raw) + CHUNK - 1) // CHUNK
    for i in range(total):
        part = raw[i * CHUNK:(i + 1) * CHUNK]
        payload = base64.urlsafe_b64encode(part).decode('ascii').rstrip('=')
        yield f'AIIQR1:{digest}:{i + 1}:{total}:{payload}'


def check_depth(value, depth=0):
    if isinstance(value, (list, dict)):
        if depth >= 64:
            raise ValueError('源配置嵌套过深')
        for item in value.values() if isinstance(value, dict) else value:
            check_depth(item, depth + 1)


def check_local(raw, info, stop):
    # Android 读本地头，Python 读中央目录，两处方法、长度和校验值必须相符。
    start = info.header_offset
    flags, method, crc, size, length, names, extra = struct.unpack_from('<HH4xIIIHH', raw, start + 6)
    end = start + 30 + names + extra + info.compress_size
    expected = (info.CRC, info.compress_size, info.file_size)
    if flags & 8:
        if raw[end:end + 4] == b'PK\x07\x08':
            end += 4
        crc, size, length = struct.unpack_from('<III', raw, end)
        end += 12
    if (end != stop or flags != info.flag_bits or method != info.compress_type or
            (crc, size, length) != expected):
        raise ValueError('ZIP 本地条目与中央目录不符')


def validate(raw):
    # Android 从本地条目顺序读取，要求中央目录及结束记录完整。
    end = raw.rfind(b'PK\x05\x06')
    tail = raw[end:]
    if (not raw.startswith(b'PK\x03\x04') or end < 0 or
            len(tail) != 22 + int.from_bytes(tail[20:22], 'little') or
            int.from_bytes(tail[12:16], 'little') + int.from_bytes(tail[16:20], 'little') != end):
        raise ValueError('请选择完整的 .aiisource 文件')
    files = {}
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        entries = sorted(archive.infolist(), key=lambda item: item.header_offset)
        if not entries or entries[0].header_offset != 0:
            raise ValueError('源文件起始条目无效')
        for index, info in enumerate(entries):
            name = info.orig_filename
            if name not in ENTRIES or name in files:
                raise ValueError('重复或未知条目')
            if info.flag_bits & 1 or info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError('仅支持未加密的存储或 Deflate 条目')
            if info.file_size > ENTRIES[name]:
                raise ValueError(f'{name} 过大')
            stop = entries[index + 1].header_offset if index + 1 < len(entries) else int.from_bytes(tail[16:20], 'little')
            check_local(raw, info, stop)
            data = archive.read(info)
            if len(data) != info.file_size or b'\0' in data or not data.decode('utf-8').strip():
                raise ValueError(f'{name} 内容无效')
            files[name] = data
    if (not {'manifest.json', 'site.json'} <= files.keys() or
            int.from_bytes(tail[10:12], 'little') != len(files)):
        raise ValueError('源文件条目不完整')
    manifest, site = (json.loads(files[key].decode('utf-8')) for key in ('manifest.json', 'site.json'))
    check_depth(manifest)
    check_depth(site)
    if (not isinstance(manifest, dict) or manifest.get('format') != 'aiisource' or
            type(manifest.get('formatVersion')) is not int or manifest['formatVersion'] != 1):
        raise ValueError('需要 .aiisource v1 清单')
    for key in ('name', 'version', 'author'):
        label = manifest.get(key, '')
        if (not isinstance(label, str) or (key == 'name' and not label.strip()) or
                len(label.strip().encode('utf-16-le')) > 256 or
                re.search(r'[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]', label.strip())):
            raise ValueError(f'清单 {key} 无效')
    if not isinstance(site, dict) or not isinstance(site.get('web'), dict):
        raise ValueError('缺少 web 配置')
    spider = site['web'].get('spider', '')
    if not isinstance(spider, str) or bool(spider.strip()) != ('spider.js' in files):
        raise ValueError('web.spider 和脚本不匹配')
    for name, key in [('site.json', 'siteSha256'), ('spider.js', 'spiderSha256')]:
        if (name in files) != (key in manifest) or (name in files and
                hashlib.sha256(files[name]).hexdigest() != manifest[key]):
            raise ValueError(f'{name} 摘要不匹配')


def image(text, version=None):
    code = qrcode.QRCode(version=version, error_correction=qrcode.constants.ERROR_CORRECT_M,
                         box_size=4 if version else 8, border=4)
    if text.startswith('UR:BYTES/'):
        text = QRData(text, mode=MODE_ALPHA_NUM)
    code.add_data(text, optimize=0)
    code.make(fit=version is None)
    return code.make_image().get_image()


PAGE = '''<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>AIIvideo · 扫码导入</title>
<style>
body{margin:0;background:#102529;color:#fff;font:16px system-ui;text-align:center}
main{padding:2vh 0}img{display:block;width:min(96vw,68vh,744px);margin:auto;image-rendering:pixelated}
button,input{vertical-align:middle;margin:4px;accent-color:#73e7d5}
button{font:inherit;padding:10px 16px;border:none;border-radius:8px;background:#defaf6;color:#102529}
#play{background:#73e7d5}p{margin:10px;font-variant-numeric:tabular-nums}
</style>
<main><img id="qr" alt="源文件二维码"><p id="count"></p>
<button id="back">上一帧</button><button id="play">暂停</button><button id="forward">下一帧</button>
<p><label>间隔 <input id="speed" type="range" min="100" max="3000" step="10" value="@ms@"></label>
<output id="delay"></output></p></main>
<script>
const framesData = @images@;
const get = id => document.getElementById(id);
let index = 0, timer, running = true;
function show(step) {
  index = (index + step + framesData.length) % framesData.length;
  get('qr').src = framesData[index];
  get('count').textContent = `第 ${index + 1} / ${framesData.length} 帧`;
}
function schedule(active) {
  clearInterval(timer);
  running = active;
  get('play').textContent = active ? '暂停' : '播放';
  const ms = Number(get('speed').value);
  get('delay').textContent = ms + ' ms';
  if (active) timer = setInterval(() => show(1), ms);
}
get('speed').oninput = () => schedule(running);
get('play').onclick = () => schedule(!running);
get('back').onclick = () => { schedule(false); show(-1); };
get('forward').onclick = () => { schedule(false); show(1); };
show(0);
schedule(true);
</script></html>'''


def animate(parts, gif, html, ms):
    images = []

    def render():
        for text in parts:
            # 固定版本，避免播放时定位点和画布跳动。
            frame = image(text, 17)
            png = io.BytesIO()
            frame.save(png, 'PNG')
            images.append('data:image/png;base64,' + base64.b64encode(png.getvalue()).decode('ascii'))
            yield frame

    stream = render()
    next(stream).save(gif, 'GIF', save_all=True, append_images=stream, loop=0, duration=ms, optimize=False)
    page = PAGE.replace('@ms@', str(ms)).replace('@images@', json.dumps(images))
    html.write(page.encode('utf-8'))


def check_url(source):
    if len(source.encode('utf-8')) > 2048:
        raise ValueError('地址超过 2048 字节，请缩短地址或使用文件导入')
    if (not source.startswith('https://') or source.count('#') > 1 or
            any(c.isspace() or unicodedata.category(c) in ('Cc', 'Cf') for c in source) or
            re.search(r'[<>"{}|\\^`]|%(?![0-9A-Fa-f]{2})', source)):
        raise ValueError('请输入合法的 https:// 地址')
    url = urlsplit(source)
    if (not url.hostname or not url.netloc.isascii() or url.username is not None or
            url.port == 0 or '[' in url.path or ']' in url.path):
        raise ValueError('请检查主机名、端口和路径，国际化域名请用 Punycode')
    if url.netloc.startswith('['):
        if ':' not in url.hostname or not re.fullmatch(r'\[[^]]+\](?::[0-9]*)?', url.netloc):
            raise ValueError('IPv6 地址无效')
    else:
        labels = url.hostname.removesuffix('.').split('.')
        if any(not re.fullmatch(r'[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?', part) for part in labels):
            raise ValueError('主机名无效')
        if len(labels) > 1 and not labels[-1][0].isalpha():
            if len(labels) != 4 or any(not s.isdigit() or int(s) > 255 for s in labels):
                raise ValueError('IPv4 地址或域名无效')


def generate(source, prefix, ms, legacy=False):
    if '://' in source:
        check_url(source)
        paths = [Path((prefix or 'source-url') + '.png')]
        parts = None
    else:
        path = Path(source)
        if path.suffix != '.aiisource':
            raise ValueError('请选择 .aiisource 文件或 HTTPS 地址')
        with path.open('rb') as src:
            raw = src.read(LIMIT + 1)
        parts = list(frames(raw, legacy))
        validate(raw)
        paths = [Path((prefix or str(path.with_suffix(''))) + ext) for ext in ('.gif', '.html')]
    with ExitStack() as rollback:
        with ExitStack() as streams:
            outputs = []
            for path in paths:
                outputs.append(streams.enter_context(path.open('xb')))
                rollback.callback(path.unlink, missing_ok=True)
            if parts is None:
                image(source).save(outputs[0], 'PNG')
            else:
                animate(parts, *outputs, ms)
        rollback.pop_all()
    if parts:
        print(f'{len(raw)} 字节，{len(parts)} 帧，每轮 {len(parts) * ms / 1000:g} 秒')
    print(*paths, sep='\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', help='.aiisource 路径或 HTTPS 地址')
    parser.add_argument('-o', '--prefix', help='输出路径前缀，自动添加扩展名')
    parser.add_argument('--ms', type=int, default=400, help='每帧毫秒数，默认 400')
    parser.add_argument('--legacy', action='store_true', help='为旧版应用生成 AIIQR1 动态码')
    args = parser.parse_args()
    if not 100 <= args.ms <= 3000 or args.ms % 10:
        parser.error('每帧间隔应为 100 到 3000 毫秒，按 10 毫秒递增')
    try:
        generate(args.source, args.prefix, args.ms, args.legacy)
    except (OSError, ValueError, zipfile.BadZipFile, zlib.error, struct.error, RuntimeError, DataOverflowError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
