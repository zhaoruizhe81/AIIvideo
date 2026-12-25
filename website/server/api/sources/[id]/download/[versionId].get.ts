import { publicFile } from '../../../../lib/library'

export default defineEventHandler(event => {
  const { raw, sha256 } = publicFile(getRouterParam(event, 'id')!, getRouterParam(event, 'versionId')!)
  setResponseHeaders(event, {
    'Content-Type': 'application/octet-stream',
    'Content-Disposition': `attachment; filename="AIIvideo-${sha256.slice(0,12)}.aiisource"`,
    'Content-Length': raw.length,
    'Cross-Origin-Resource-Policy': 'same-origin',
  })
  return raw
})
