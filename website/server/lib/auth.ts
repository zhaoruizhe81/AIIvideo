import { createHash, randomBytes, timingSafeEqual } from 'node:crypto'
import type { H3Event } from 'h3'

const cookie = 'aii_admin'
const sessions = new Map<string, number>()
const failures = new Map<string, { attempts: number, until: number }>()
const digest = (value: string) => createHash('sha256').update(value).digest()
const key = (event: H3Event) => digest(getCookie(event, cookie) || '').toString('hex')
export const configured = () => (process.env.AII_ADMIN_PASSWORD?.length ?? 0) >= 16
export const authenticated = (event: H3Event) => configured() && (sessions.get(key(event)) || 0) > Date.now()

export function publicUrl() {
  const raw = process.env.AII_PUBLIC_URL
  if (!raw) return ''
  const url = new URL(raw)
  if (url.protocol !== 'https:' || url.pathname !== '/' || url.username || url.password || url.search || url.hash) {
    throw createError({ statusCode: 500, message: '请正确配置 HTTPS 站点地址' })
  }
  return url.origin
}

export function guardWrite(event: H3Event, maxBytes: number) {
  const origin = getHeader(event, 'origin')
  const expected = publicUrl() || getRequestURL(event).origin
  if (getHeader(event, 'x-aii-admin') !== '1' || (origin && origin !== expected) || getHeader(event, 'sec-fetch-site') === 'cross-site') {
    throw createError({ statusCode: 403, message: '请在本站管理页操作' })
  }
  const size = Number(getHeader(event, 'content-length'))
  if (!Number.isSafeInteger(size) || size < 0 || size > maxBytes || getHeader(event, 'transfer-encoding')) {
    throw createError({ statusCode: 413, message: '请检查请求长度。单个源包上限 4 MiB，裁剪后的封面上限 1 MiB。' })
  }
}

export function login(event: H3Event, password: unknown) {
  if (!configured()) throw createError({ statusCode: 503, message: '请先配置至少 16 位管理密码' })
  const now = Date.now()
  for (const [k, v] of failures) if (v.until <= now) failures.delete(k)
  for (const [k, expiry] of sessions) if (expiry <= now) sessions.delete(k)
  const ip = getRequestIP(event) || 'local'
  const record = failures.get(ip) || { attempts: 0, until: now + 300_000 }
  if (record.attempts >= 8) throw createError({ statusCode: 429, message: '连续登录失败，请稍后再试' })
  if (typeof password !== 'string' || !timingSafeEqual(digest(password), digest(process.env.AII_ADMIN_PASSWORD!))) {
    record.attempts++
    failures.set(ip, record)
    throw createError({ statusCode: 401, message: '管理密码不正确' })
  }
  failures.delete(ip)
  sessions.delete(key(event))
  const token = randomBytes(32).toString('base64url')
  sessions.set(digest(token).toString('hex'), now + 8 * 3600_000)
  setCookie(event, cookie, token, { path: '/api/admin', httpOnly: true, sameSite: 'strict', secure: !!publicUrl() || getRequestURL(event).protocol === 'https:', maxAge: 8 * 3600 })
  return { authenticated: true }
}

export function logout(event: H3Event) {
  sessions.delete(key(event))
  deleteCookie(event, cookie, { path: '/api/admin' })
  return { authenticated: false }
}
