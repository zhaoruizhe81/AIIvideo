"""用小文件验证两条路径的内容和节流预算，无需模拟器、FFmpeg 或外网。"""

from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from types import SimpleNamespace
import unittest


spec = spec_from_file_location('media', Path(__file__).with_name('benchmark-media.py'))
media = module_from_spec(spec)
spec.loader.exec_module(media)


class MediaTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.body = bytes(range(256)) * 25
        server = ThreadingHTTPServer(('127.0.0.1', 0), media.MediaHandler)
        self.addCleanup(server.server_close)
        server.media = Path(temp.name) / 'sample.mp4'
        server.media.write_bytes(self.body)
        Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
        self.addCleanup(server.shutdown)
        self.conn = HTTPConnection(*server.server_address, timeout=3)
        self.addCleanup(self.conn.close)

    def request(self, byte_range=None, profile='normal', method='GET'):
        headers = {} if byte_range is None else {'Range': byte_range}
        self.conn.request(method, f'/{profile}/sample.mp4', headers=headers)
        response = self.conn.getresponse()
        return response.status, response.headers, response.read()

    def test_single_range(self):
        for header, start, end in [('bytes=5-19', 5, 20), ('bytes=-10', 6390, 6400),
                                   ('bytes=500-', 500, 6400), ('bytes=5555-9999', 5555, 6400)]:
            with self.subTest(header=header):
                status, headers, data = self.request(header)
                self.assertEqual((status, data), (206, self.body[start:end]))
                self.assertEqual(headers['Content-Range'], f'bytes {start}-{end - 1}/6400')
                self.assertEqual(int(headers['Content-Length']), end - start)
        self.assertEqual(self.request('bytes=5-19', method='HEAD')[2], b'')

    def test_invalid_range(self):
        for header in ['bytes=6400-', 'bytes=-0', 'bytes=4-3', 'bytes=1-5,8-9', 'bytes=-']:
            with self.subTest(header=header):
                status, headers, data = self.request(header)
                self.assertEqual((status, headers['Content-Range'], data), (416, 'bytes */6400', b''))

    def test_delay_budget(self):
        # 使用虚拟时钟，避免把宿主机的调度抖动计入断言。
        waits = []
        self.addCleanup(setattr, media, 'delay', media.delay)
        self.addCleanup(setattr, media, 'time', media.time)
        media.delay = waits.append
        media.time = SimpleNamespace(monotonic=lambda: sum(waits))
        self.assertEqual(self.request()[2], self.body)
        self.assertEqual(waits, [])
        self.assertEqual(self.request(profile='slow')[2], self.body)
        self.assertEqual(waits[0], 0.250)
        self.assertAlmostEqual(sum(waits[1:]), len(self.body) / 64000)
        waits.clear()
        status, headers, data = self.request('bytes=100-1800', profile='slow')
        self.assertEqual((status, headers['Content-Range'], data), (206, 'bytes 100-1800/6400', self.body[100:1801]))
        self.assertEqual(waits[0], 0.250)
        self.assertAlmostEqual(sum(waits[1:]), 1701 / 64000)


if __name__ == '__main__':
    unittest.main()
