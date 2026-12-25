export const fountainLimit = 128 * 1024
export const fountainDelay = 400
const border = 4
const scale = 4

export async function createFountain(bytes: Uint8Array) {
  if (!bytes.length || bytes.length > fountainLimit) throw new RangeError('动态码支持 1 至 131072 字节')

  const [{ cbor }, { MultipartEncoder, UR }, { default: QRCode }] = await Promise.all([
    import('@blockchaincommons/dcbor'), import('@blockchaincommons/uniform-resources'), import('qrcode'),
  ])
  const ur = UR.from('bytes', cbor(bytes))
  const encoder = new MultipartEncoder(ur, 300)
  // 与 qr.py 一致，单片没有序号，多片播完原始片再播等量冗余片。
  const count = encoder.partCount === 1 ? 1 : encoder.partCount * 2
  const texts: string[] = []
  const frames: Uint8Array[] = []

  function text(index: number) {
    if (!Number.isInteger(index) || index < 0 || index >= count) throw new RangeError('帧序号越界')
    while (texts.length <= index) {
      texts.push(count === 1 ? ur.toQRString() : encoder.nextPart().toUpperCase())
    }
    return texts[index]!
  }

  // 播放和导出共用含静区的黑白点阵，最多缓存 874 × 93² 字节。
  function frame(index: number) {
    const cached = frames[index]
    if (cached) return cached
    const { size, data } = QRCode.create([{ mode: 'alphanumeric', data: text(index) }], {
      version: 17, errorCorrectionLevel: 'M',
    }).modules
    const width = size + border * 2
    const pixels = new Uint8Array(width * width)
    for (let y = 0; y < size; y++) {
      pixels.set(data.subarray(y * size, (y + 1) * size), (y + border) * width + border)
    }
    frames[index] = pixels
    return pixels
  }

  return { count, text, frame }
}

type GifWriter = {
  writeFrame(pixels: Uint8Array, width: number, height: number, options: {
    palette?: number[][], delay: number, repeat: number, colorDepth: number
  }): void
  finish(): void
  bytesView(): Uint8Array<ArrayBuffer>
}

export async function fountainGif(
  source: Awaited<ReturnType<typeof createFountain>>,
  signal: AbortSignal,
  progress: (percent: number) => void,
) {
  signal.throwIfAborted()
  // @ts-expect-error gifenc 1.0.3 未附类型，浏览器默认导出工厂，Node 默认导出模块对象。
  const { default: encoder } = await import('gifenc')
  signal.throwIfAborted()
  const makeGif: () => GifWriter = typeof encoder === 'function' ? encoder : encoder.GIFEncoder
  const gif = makeGif()
  const palette = [[255, 255, 255], [0, 0, 0]]
  const width = Math.sqrt(source.frame(0).length) * scale
  const pixels = new Uint8Array(width * width)
  let deadline = performance.now() + 8
  for (let i = 0; i < source.count; i++) {
    signal.throwIfAborted()
    const frame = source.frame(i)
    // 只保留一帧放大后的索引图，整行复制，避免 RGBA 量化及插值。
    let cell = 0
    for (let row = 0; row < pixels.length; row += width * scale) {
      for (let x = row; x < row + width; x += scale) pixels.fill(frame[cell++]!, x, x + scale)
      for (let y = 1; y < scale; y++) pixels.copyWithin(row + y * width, row, row + width)
    }
    gif.writeFrame(pixels, width, width, {
      palette: i === 0 ? palette : undefined, colorDepth: 2, repeat: 0, delay: fountainDelay,
    })
    if (performance.now() >= deadline && i + 1 < source.count) {
      progress(Math.floor((i + 1) * 100 / source.count))
      await new Promise(resolve => setTimeout(resolve, 0))
      deadline = performance.now() + 8
    }
  }
  gif.finish()
  return new Blob([gif.bytesView()], { type: 'image/gif' })
}
