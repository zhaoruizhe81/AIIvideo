import QRCode from 'qrcode'
import { getSource, siteUrl } from '../../../lib/library'

export default defineEventHandler(async event => {
  const item = getSource(getRouterParam(event, 'id')!)
  const url = siteUrl(item.id)
  if (!url) throw createError({ statusCode: 503, message: '尚未设置 HTTPS 源地址' })
  const png = await QRCode.toBuffer(url, { type: 'png', margin: 4, scale: 12, errorCorrectionLevel: 'M' })
  setResponseHeaders(event, {
    'Content-Type': 'image/png',
    'Content-Disposition': `inline; filename="AIIvideo-${item.id}.png"`,
    'Cache-Control': 'no-store',
  })
  return png
})
