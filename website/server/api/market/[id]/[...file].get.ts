import { publicUrl } from '../../../lib/auth'
import { publicFile } from '../../../lib/library'
import { parsePackage, marketSite } from '../../../lib/package'

export default defineEventHandler(event => {
  const origin = publicUrl()
  if (!origin) throw createError({ statusCode: 503, message: '尚未启用订阅' })
  const id = getRouterParam(event, 'id')!
  const file = getRouterParam(event, 'file')
  const version = file?.match(/^([a-f0-9-]{36})\/[^/]+\.js$/)?.[1]
  const source = publicFile(id, version)
  const parsed = parsePackage(source.raw)
  const scriptName = `${parsed.spiderId}.js`
  setResponseHeaders(event, {
    'Content-Security-Policy': "default-src 'none'; sandbox",
    'Cross-Origin-Resource-Policy': 'same-origin',
    'Content-Disposition': 'attachment',
  })
  if (file === 'site.json') return marketSite(parsed, `${origin}/api/market/${id}/${source.id}/${scriptName}`)
  if (parsed.script && file === `${source.id}/${scriptName}`) {
    setResponseHeader(event, 'Content-Type', 'text/plain; charset=utf-8')
    return parsed.script
  }
  throw createError({ statusCode: 404, message: '找不到脚本' })
})
