#!/usr/bin/env python3
"""本机播放基准服务。/normal/片名.mp4 和 /slow/片名.mp4 共用同一份合成视频。"""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import select
import subprocess
import tempfile
import time


def prepare(path):
    if path.is_file() and path.stat().st_size:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    # 在同一文件系统内生成后再替换，避免下次启动读到半成品。
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        clip = Path(tmp) / "clip.mp4"
        movie = Path(tmp) / "movie.mp4"
        ffmpeg = ["ffmpeg", "-nostdin", "-loglevel", "error"]
        subprocess.run(ffmpeg + [
            "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24", "-t", "12", "-an",
            "-c:v", "libx264", "-preset", "veryfast", "-g", "24", "-sc_threshold", "0",
            "-b:v", "240k", "-maxrate", "240k", "-bufsize", "360k", clip,
        ], check=True)
        # 原片加 59 次循环，直接复制视频流，保留每秒一个关键帧。
        subprocess.run(ffmpeg + [
            "-stream_loop", "59", "-i", clip, "-c", "copy", "-movflags", "+faststart", movie,
        ], check=True)
        movie.replace(path)


def byte_range(header, size):
    """解析单段 Range，返回包含两端的字节位置。"""
    if header is None:
        return 0, size - 1
    match = re.fullmatch(r"bytes=([0-9]*)-([0-9]*)", header.strip(), re.I)
    if not match:
        raise ValueError
    first, last = match.groups()
    if first:
        start = int(first)
        end = min(int(last), size - 1) if last else size - 1
    else:
        start, end = max(0, size - int(last)), size - 1
    if start > end:
        raise ValueError
    return start, end


def delay(seconds):
    # macOS 后台进程的 sleep 可能多等约 200 ms，空 poll 的超时更稳定。
    if seconds > 0:
        if hasattr(select, "poll"):
            select.poll().poll(seconds * 1000)
        else:
            time.sleep(seconds)


class MediaHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def handle(self):
        try:
            super().handle()
        except ConnectionError:
            # VLC 拖动进度或切换视频时会主动断开旧连接。
            pass

    def log_request(self, *args):
        # 避免频繁跳转时访问日志塞满调用方的管道。
        pass

    def do_HEAD(self):
        self.do_GET()

    def media_file(self, path):
        return self.server.media

    def write_chunk(self, chunk):
        self.wfile.write(chunk)

    def throttle(self, deadline, size):
        # 每个连接独立计时，按 512 kbit/s 发送，避免累积调度误差。
        deadline += size / 64000
        delay(deadline - time.monotonic())
        return deadline

    def do_GET(self):
        path = self.path.partition("?")[0]
        if path == "/health":
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if not re.fullmatch(r"/(normal|slow)/.+\.mp4", path):
            self.send_error(404)
            return

        slow = path.startswith("/slow/")
        if slow:
            delay(0.250)
        media = self.media_file(path)
        if media is None:
            self.send_error(404)
            return
        size = media.stat().st_size
        header = self.headers.get("Range")
        try:
            start, end = byte_range(header, size)
        except ValueError:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        remaining = end - start + 1
        self.send_response(206 if header else 200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(remaining))
        if header:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "HEAD":
            return

        with media.open("rb") as stream:
            stream.seek(start)
            deadline = time.monotonic()
            while remaining:
                chunk = stream.read(min(remaining, 1600 if slow else 65536))
                if not chunk:
                    self.close_connection = True
                    return
                if slow:
                    deadline = self.throttle(deadline, len(chunk))
                self.write_chunk(chunk)
                remaining -= len(chunk)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18765)
    parser.add_argument("--file", type=Path, help="MP4 缓存路径，文件不存在时自动合成",
                        default=Path(tempfile.gettempdir()) / "aii-perf-720.mp4")
    args = parser.parse_args()
    prepare(args.file)
    with ThreadingHTTPServer(("127.0.0.1", args.port), MediaHandler) as server:
        server.media = args.file
        print(f"ready http://127.0.0.1:{server.server_port} {args.file}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
