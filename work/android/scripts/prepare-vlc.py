"""只改构建副本的代理属性名。遇到上游版本或 ABI 变化时停止，重新核对后再升级。"""
import hashlib
from pathlib import Path
import sys
from zipfile import ZipFile, ZIP_DEFLATED

LIB = 'jni/arm64-v8a/libvlc.so'
EXPECTED = '4d5bb84df69c876da7dbc13555b9243bfc77666b2893a56252eb15af033774c4'


def prepare(source, dest):
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix('.tmp')
    with ZipFile(source) as src, ZipFile(tmp, 'w', ZIP_DEFLATED, compresslevel=1) as out:
        data = src.read(LIB)
        if hashlib.sha256(data).hexdigest() != EXPECTED:
            raise ValueError('libVLC 版本变化，请重新核对 Android 的代理实现')
        for name in (b'http.proxyHost\0', b'http.proxyPort\0'):
            if data.count(name) != 1:
                raise ValueError('代理属性不唯一')
            data = data.replace(name, b'vlcx' + name[4:])
        out.writestr(LIB, data)
        for item in src.namelist():
            if item == LIB or (item.startswith('jni/') and not item.startswith('jni/arm64-v8a/')):
                continue
            out.writestr(item, src.read(item))
    tmp.replace(dest)


if __name__ == '__main__':
    prepare(Path(sys.argv[1]), Path(sys.argv[2]))
