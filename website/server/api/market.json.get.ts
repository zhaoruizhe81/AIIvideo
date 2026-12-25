import { publicUrl } from '../lib/auth'
import { siteUrl, sources } from '../lib/library'

export default defineEventHandler(() => {
  const origin = publicUrl()
  if (!origin) throw createError({ statusCode: 503, message: '站点尚未设置 HTTPS 订阅地址' })
  return { sources: sources().map(item => ({
    name: item.name, desc: item.description.slice(0, 160), url: siteUrl(item.id),
  })) }
})
