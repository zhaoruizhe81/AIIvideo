"""把单站配置和可选的 Spider 脚本打包为 .aiisource v1。"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import zipfile


def read(path, limit):
    with path.open('rb') as stream:
        data = stream.read(limit + 1)
    if len(data) > limit or not data.decode('utf-8').strip() or b'\0' in data:
        raise ValueError(f'{path} 过大、为空或包含空字符')
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('site', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--script', type=Path)
    parser.add_argument('--name', required=True)
    parser.add_argument('--version', default='1')
    parser.add_argument('--author', default='')
    args = parser.parse_args()
    if args.output.suffix != '.aiisource':
        parser.error('输出文件应以 .aiisource 结尾')
    manifest = dict(format='aiisource', formatVersion=1, name=args.name.strip(),
                    version=args.version.strip(), author=args.author.strip())
    for key in ('name', 'version', 'author'):
        label = manifest[key]
        if (key == 'name' and not label) or len(label.encode('utf-16-le')) > 256 or any(
                ord(c) < 32 or ord(c) == 127 or 0x202a <= ord(c) <= 0x202e or 0x2066 <= ord(c) <= 0x2069 for c in label):
            parser.error(f'{key} 无效')
    try:
        site = read(args.site, 1024 * 1024)
        config = json.loads(site.decode('utf-8'))
        if not isinstance(config, dict) or not isinstance(config.get('web'), dict):
            parser.error('请选择含 web 的单站配置')
        if bool(config['web'].get('spider')) != bool(args.script):
            parser.error('web.spider 和 --script 必须同时提供或同时省略')
        manifest['siteSha256'] = hashlib.sha256(site).hexdigest()
        if args.script:
            script = read(args.script, 2 * 1024 * 1024)
            manifest['spiderSha256'] = hashlib.sha256(script).hexdigest()
        output = io.BytesIO()
        with zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED) as archive:
            archive.writestr('manifest.json', json.dumps(manifest, ensure_ascii=False))
            archive.writestr('site.json', site)
            if args.script:
                archive.writestr('spider.js', script)
        with args.output.open('xb') as dest:
            dest.write(output.getbuffer())
    except (ValueError, OSError) as error:
        parser.error(str(error))
    print(f'{args.output}  {output.tell()} 字节')


if __name__ == '__main__':
    main()
