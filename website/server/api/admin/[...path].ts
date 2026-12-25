import { authenticated, configured, guardWrite, login, logout } from '../../lib/auth'
import { addVersion, editSource, sources } from '../../lib/library'

export default defineEventHandler(async event => {
  const path = getRouterParam(event, 'path')
  const method = event.method
  if (method === 'GET' && path === 'session') return { configured: configured(), authenticated: authenticated(event) }
  if (method !== 'GET') guardWrite(event, path === 'upload' ? 4 * 1024 * 1024 + 16384 : 16384)
  if (method === 'POST' && path === 'login') return login(event, (await readBody(event))?.password)
  if (!authenticated(event)) throw createError({ statusCode: 401, message: '请先登录管理后台' })
  if (method === 'POST' && path === 'logout') return logout(event)
  if (method === 'GET' && path === 'sources') return sources(true)
  if (method === 'POST' && path === 'upload') {
    const parts = await readMultipartFormData(event) || []
    const file = parts.find(p => p.name === 'file')
    if (!file?.filename?.toLowerCase().endsWith('.aiisource') || parts.filter(p => p.filename).length !== 1) {
      throw createError({ statusCode: 400, message: '请选择一个 .aiisource 文件' })
    }
    return addVersion(file.data, parts.find(p => p.name === 'id')?.data.toString())
  }
  const id = path?.match(/^sources\/([a-f0-9-]{36})$/)?.[1]
  if (method === 'PATCH' && id) {
    const body = await readBody(event)
    if (!body || typeof body !== 'object' || Array.isArray(body)) throw createError({ statusCode: 400, message: '请提交有效的资源信息' })
    return editSource(id, body)
  }
  throw createError({ statusCode: 404, message: '管理操作不存在' })
})
