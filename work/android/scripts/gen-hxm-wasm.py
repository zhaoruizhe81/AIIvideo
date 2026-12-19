#!/usr/bin/env python3
"""把 AGE动漫 播放层的 wasm 转成 assets/hxm/hxm.wasm.js。

    python3 gen-hxm-wasm.py <jx.wuzhoupai.com.wasm>

运行会覆盖 Android 工程中的 app/src/main/assets/hxm/hxm.wasm.js。
sha256 记在 docs/agedm-播放层逆向/harness/wasm.sha256。
"""
import base64
import hashlib
import pathlib
import sys

HEAD = """/* 用 work/android/scripts/gen-hxm-wasm.py <wasm> 生成，请勿手改。
 * 原始文件摘要见 docs/agedm-播放层逆向/harness/wasm.sha256。
 */
"""


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__)
        return 2

    src = pathlib.Path(sys.argv[1])
    raw = src.read_bytes()
    dest = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/assets/hxm/hxm.wasm.js"
    dest.write_text(HEAD + "window.HXM_WASM_B64 = '" + base64.b64encode(raw).decode() + "';\n")

    print(f"wasm {len(raw)} 字节  sha256 {hashlib.sha256(raw).hexdigest()[:16]}…")
    print(f"→ {dest}  {dest.stat().st_size} 字节")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
