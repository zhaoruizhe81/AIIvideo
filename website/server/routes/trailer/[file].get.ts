import { createReadStream } from 'node:fs'
import { stat } from 'node:fs/promises'
import { resolve } from 'node:path'

// Nitro 静态服务会忽略 Range，移动浏览器首次拖动时可能只能定位到片头。
export default defineEventHandler(async event => {
  const file = getRouterParam(event, 'file')
  if (file !== 'light-trace.mp4' && file !== 'light-trace-vertical.mp4') {
    throw createError({ statusCode: 404 })
  }
  const path = resolve(import.meta.dev ? 'public' : '.output/public', 'cinema', file)
  const { size } = await stat(path)
  const range = getHeader(event, 'range')?.match(/^bytes=(\d*)-(\d*)$/i)
  let start = 0, end = size - 1
  setHeader(event, 'Accept-Ranges', 'bytes')
  if (range && (range[1] || range[2]) && !getHeader(event, 'if-range')) {
    start = range[1] ? Number(range[1]) : Math.max(0, size - Number(range[2]))
    if (range[1] && range[2]) end = Math.min(end, Number(range[2]))
    if (start > end) {
      setHeader(event, 'Content-Range', `bytes */${size}`)
      return sendNoContent(event, 416)
    }
    setResponseStatus(event, 206)
    setHeader(event, 'Content-Range', `bytes ${start}-${end}/${size}`)
  }
  setHeader(event, 'Content-Type', 'video/mp4')
  setHeader(event, 'Content-Length', end - start + 1)
  return sendStream(event, createReadStream(path, { start, end }))
})
