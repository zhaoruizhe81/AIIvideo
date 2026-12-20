"""离线验证二维码像素、包结构、分片边界和播放控件。"""
import base64
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
import zipfile

from PIL import Image, ImageSequence
import zxingcpp

import qr


CHECK_UR = '''
const assert = require('node:assert/strict');
const { UR, MultipartEncoder, MultipartDecoder } = require('@blockchaincommons/uniform-resources');
const { cbor } = require('@blockchaincommons/dcbor');
const { raw, parts, drop } = JSON.parse(require('node:fs').readFileSync(0, 'utf8'));
const expected = UR.from('bytes', cbor(new Uint8Array(Buffer.from(raw, 'base64'))));
const k = Math.ceil(expected.cbor.toData().length / 300);
if (k === 1) {
  assert.deepEqual(parts, [expected.toQRString()]);
} else {
  assert.equal(parts.length, k * 2);
  const decoder = new MultipartDecoder();
  const encoder = new MultipartEncoder(expected, 300);
  let i = 0;
  for (const reference of encoder) {
    assert.equal(parts[i], reference.toUpperCase());
    if (!decoder.done && !(drop && i < k && i % 10 === 0)) decoder.add(parts[i].toLowerCase());
    if (++i === k && drop) assert.equal(decoder.done, false);
    if (i === parts.length) break;
  }
  assert.ok(decoder.done && decoder.result.equals(expected));
}
'''


def check_ur(parts, raw, drop=False):
    data = dict(parts=parts, raw=base64.b64encode(raw).decode('ascii'), drop=drop)
    subprocess.run(['node', '-e', CHECK_UR], cwd=qr.NODE_DIR, input=json.dumps(data), text=True, check=True)


def package(script=None, extra=None, streaming=False, **fields):
    site = b'{"web":{"spider":"demo"}}' if script else b'{"web":{}}'
    manifest = dict(format='aiisource', formatVersion=1, name='示例', siteSha256=hashlib.sha256(site).hexdigest())
    if script:
        manifest['spiderSha256'] = hashlib.sha256(script).hexdigest()
    manifest.update(fields)
    buf = io.BytesIO()
    if streaming:
        # 模拟 Android ZipOutputStream 在条目末尾写数据描述符。
        def no_seek(*args):
            raise io.UnsupportedOperation()
        buf.seek = no_seek
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as archive:
        # 固定条目时间，避免 ZIP 摘要随时钟改变，影响喷泉码的混合分片选择。
        def write(name, data):
            archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)
        write('site.json', site)
        write('manifest.json', json.dumps(manifest))
        if script:
            write('spider.js', script)
        if extra:
            write(extra, 'extra')
    return buf.getvalue()


class QrTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name) / 'demo'
        self.path = self.base.with_suffix('.aiisource')

    def decode(self, image):
        barcode = zxingcpp.read_barcode(image.convert('L'))
        self.assertIsNotNone(barcode)
        self.assertEqual(barcode.ec_level, 'M')
        return barcode.bytes.decode()

    def check_legacy(self, parts, raw):
        count = (len(raw) + 299) // 300
        self.assertEqual(len(parts), count)
        for i, text in enumerate(parts):
            tag, digest, number, total, payload = text.split(':')
            self.assertEqual([tag, digest, number, total],
                             ['AIIQR1', hashlib.sha256(raw).hexdigest(), str(i + 1), str(count)])
            self.assertRegex(payload, r'^[a-zA-Z0-9_-]+$')
            self.assertEqual(base64.urlsafe_b64decode(payload + '=='), raw[i * 300:i * 300 + 300])

    def test_bounds(self):
        for size in (1, 297, 298, 300, 301, 600, 76800, 131072):
            raw = b'\xff' * size
            self.check_legacy(list(qr.frames(raw, legacy=True)), raw)
            parts = list(qr.frames(raw))
            self.assertLessEqual(len(parts), 874)
            check_ur(parts, raw, drop=size >= 76800)
            if size == 131072:
                longest = max(parts, key=len)
                self.assertEqual(self.decode(qr.image(longest, 17)), longest)
        for size in (0, 131073):
            with self.assertRaisesRegex(ValueError, '文件导入'):
                list(qr.frames(bytes(size)))

    def test_invalid(self):
        qr.validate(package())
        qr.validate(package(streaming=True))
        damaged = bytearray(package())
        damaged[14] ^= 1
        for bad in (damaged, package()[:-1], package(extra='../test'), package(formatVersion=True),
                    package(name=' '), package(siteSha256='0' * 64), package(spiderSha256=''),
                    package(b'\xff'), package(b'x' * 2097153)):
            with self.assertRaises(ValueError):
                qr.validate(bad)

    def test_static(self):
        url = 'https://example.org/demo.json?id=0123&v=1'
        qr.generate(url, str(self.base), 400)
        with Image.open(self.base.with_suffix('.png')) as img:
            self.assertEqual(img.format, 'PNG')
            self.assertEqual(self.decode(img), url)
        limit = 'https://x/' + '中' * 679 + 'a'
        for good in (limit, 'https://xn--fsqu00a.org:65535/源.json', 'https://[::1]:1/a%20b.json'):
            qr.check_url(good)
        for bad in ('http://example.org', 'HTTPS://example.org', 'https://', 'https://a b', limit + 'a',
                    'https://例子.org', 'https://user@x', 'https://@x', 'https://x:0', 'https://x:65536',
                    'https://x:bad', 'https://x/%zz', 'https://x/\u200b', 'https://x/\n', 'https://x/\x7f',
                    'https://x/{}', 'https://x/a#b#c', 'https://bad_host', 'https://999.1.1.1'):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                qr.generate(bad, str(self.base), 400)

    def test_existing_html(self):
        self.path.write_bytes(package())
        html = self.base.with_suffix('.html')
        html.write_bytes(b'old')
        with self.assertRaises(FileExistsError):
            qr.generate(str(self.path), None, 400)
        self.assertEqual(html.read_bytes(), b'old')
        self.assertFalse(self.base.with_suffix('.gif').exists())

    def test_legacy(self):
        raw = package()
        self.path.write_bytes(raw)
        subprocess.run([sys.executable, qr.__file__, '--legacy', str(self.path)], check=True)
        with Image.open(self.base.with_suffix('.gif')) as gif:
            self.check_legacy([self.decode(frame) for frame in ImageSequence.Iterator(gif)], raw)

    def test_pixels_and_controls(self):
        raw = package(b'throw Error("</script>");\n' + b'//' + b''.join(
            hashlib.sha256(str(i).encode()).hexdigest().encode() for i in range(320)))
        self.path.write_bytes(raw)
        subprocess.run([sys.executable, qr.__file__, str(self.path)], check=True)
        with Image.open(self.base.with_suffix('.gif')) as gif:
            self.assertEqual(gif.info['loop'], 0)
            parts = []
            for frame in ImageSequence.Iterator(gif):
                self.assertEqual(frame.size, (372, 372))
                self.assertEqual(frame.info['duration'], 400)
                parts.append(self.decode(frame))
        check_ur(parts, raw, drop=True)
        page = self.base.with_suffix('.html').read_text(encoding='utf-8')
        script = page.split('<script>')[1].split('</script>')[0]
        urls = re.findall(r'data:image/png;base64,([A-Za-z0-9+/=]+)', script)
        self.assertEqual([self.decode(Image.open(io.BytesIO(base64.b64decode(s)))) for s in urls], parts)
        harness = '''
const assert = require('node:assert/strict');
const elements = {speed: {value: '400'}};
const document = {getElementById: id => elements[id] ??= {}};
let tick, delay;
function setInterval(fn, ms) { tick = fn; delay = ms; return 1; }
function clearInterval() { tick = null; }
'''
        checks = '''
assert.equal(delay, 400);
tick(); assert.equal(elements.qr.src, framesData[1]);
elements.play.onclick(); assert.equal(tick, null);
elements.speed.value = '650'; elements.speed.oninput(); assert.equal(tick, null);
elements.back.onclick(); elements.back.onclick(); assert.equal(elements.qr.src, framesData.at(-1));
elements.play.onclick(); assert.equal(delay, 650);
elements.forward.onclick(); assert.equal(tick, null); assert.equal(elements.qr.src, framesData[0]);
'''
        subprocess.run(['node'], input=harness + script + checks, text=True, check=True)


if __name__ == '__main__':
    unittest.main()
