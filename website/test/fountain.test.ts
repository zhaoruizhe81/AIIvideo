import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { test } from 'node:test'
import { createFountain, fountainGif } from '../app/utils/fountain.ts'

// 独立基准来自 skill/aiivideo-source/scripts/qr.py 的 '\n'.join(frames(raw))，包含所有冗余帧。
const vectors = [
  [297, 1, '6394abd4e603e4db4e5dce5420a717106b29d6bee3e32e5de03ed5310d12ccba'],
  [298, 4, '709973fa166cfb8dd517345d791eb94a25d05cfa5b781fe0b6ccc9d7a6f06b96'],
  [76799, 514, '9349e5571e4658c1afc6da792e7cbfb99bf63934409e1e18914c80b2a1189321'],
  [131072, 874, '475c14dd088200364c5cfdef074d2ec48639541e8fe7c240eb2f5a1fc7f911cb'],
] as const

for (const [length, count, hash] of vectors) {
  test(`${length} 字节整轮帧文本与 qr.py 相符`, async () => {
    const source = await createFountain(Uint8Array.from({ length }, (_, i) => i * 17 + 29))
    assert.equal(source.count, count)
    const frames = Array.from({ length: count }, (_, i) => source.text(i))
    assert.equal(createHash('sha256').update(frames.join('\n')).digest('hex'), hash)
    const pixels = source.frame(count - 1)
    assert.equal(pixels.length, 93 ** 2)
    assert.ok(pixels.every((dark, i) => !dark || (i % 93 >= 4 && i % 93 < 89 && i >= 4 * 93 && i < 89 * 93)))
    assert.equal(pixels[4 * 93 + 4], 1)
  })
}

test('空文件和超限文件在编码前报错', async () => {
  await assert.rejects(createFountain(new Uint8Array()), RangeError)
  await assert.rejects(createFountain(new Uint8Array(131073)), RangeError)
})

test('GIF 以原始速度无限循环，包含完整原始帧和冗余帧', async () => {
  const source = await createFountain(new Uint8Array(298))
  const gif = await fountainGif(source, new AbortController().signal, () => {})
  assert.equal(gif.type, 'image/gif')
  const data = Buffer.from(await gif.arrayBuffer())
  assert.equal(data.toString('ascii', 0, 6), 'GIF89a')
  assert.equal(data.readUInt16LE(6), 372)
  assert.equal(data.readUInt16LE(8), 372)
  const stream = data.toString('latin1')
  assert.ok(stream.includes('NETSCAPE2.0\x03\x01\x00\x00\x00'))
  assert.equal(stream.match(/\x21\xf9\x04.\x28\x00.\x00\x2c/gs)?.length, 4)
  assert.equal(data.at(-1), 0x3b)
})

test('离开页面中断生成，后续帧停止编码', async () => {
  const source = await createFountain(new Uint8Array(8192))
  const controller = new AbortController()
  await assert.rejects(fountainGif(source, controller.signal, () => controller.abort()), { name: 'AbortError' })
})
