import { isUtf8 } from 'node:buffer'
import { createHash } from 'node:crypto'
import { crc32, inflateRawSync } from 'node:zlib'

type Config = Record<string, unknown>
const MiB = 1024 * 1024
const limits = new Map([['manifest.json', 16384], ['site.json', MiB], ['spider.js', 2 * MiB]])
const badZip = '源文件 ZIP 结构不完整或存在冲突'
const hostname = /^[a-z0-9.*-]{1,253}$/i

function check(ok: unknown, message = badZip): asserts ok {
  if (!ok) throw new Error(message)
}

// 忽略时间戳等附加信息，禁止用扩展字段重新解释路径、大小或加密方式。
function checkExtra(extra: Buffer) {
  let i = 0
  while (i < extra.length) {
    check(i + 4 <= extra.length && ![1, 0x7075, 0x9901].includes(extra.readUInt16LE(i)))
    i += 4 + extra.readUInt16LE(i + 2)
  }
  check(i === extra.length)
}

function inflate(data: Buffer, size: number): Buffer {
  try {
    // 同时限制真实输出和输入消耗，避免伪造小尺寸或在流结束后夹带数据。
    const result = inflateRawSync(data, { maxOutputLength: size, info: true }) as unknown as {
      buffer: Buffer, engine: { bytesWritten: number }
    }
    check(result.engine.bytesWritten === data.length)
    return result.buffer
  } catch {
    throw new Error('源文件解压失败或条目超出声明大小')
  }
}

function unzip(raw: Buffer) {
  check(Buffer.isBuffer(raw) && raw.length <= 4 * MiB, '请选择不超过 4 MiB 的源文件')
  let end = raw.length - 22
  const min = Math.max(0, end - 65535)
  while (end >= min && (raw.readUInt32LE(end) !== 0x06054b50 || end + 22 + raw.readUInt16LE(end + 20) !== raw.length)) end--
  check(end >= min && raw.readUInt32LE(end + 4) === 0)
  const count = raw.readUInt16LE(end + 10)
  const directory = raw.readUInt32LE(end + 16)
  check((count === 2 || count === 3) && raw.readUInt16LE(end + 8) === count, '源文件条目数量错误')
  check(directory + raw.readUInt32LE(end + 12) === end)

  const entries = []
  const names = new Set<string>()
  let pos = directory
  for (let i = 0; i < count; i++) {
    check(pos + 46 <= end && raw.readUInt32LE(pos) === 0x02014b50)
    const nameEnd = pos + 46 + raw.readUInt16LE(pos + 28)
    const extraEnd = nameEnd + raw.readUInt16LE(pos + 30)
    const next = extraEnd + raw.readUInt16LE(pos + 32)
    check(next <= end && raw.readUInt16LE(pos + 34) === 0)
    const name = raw.toString('latin1', pos + 46, nameEnd)
    const limit = limits.get(name)
    check(limit && !names.has(name), '源文件包含重复或未知条目')
    names.add(name)
    checkExtra(raw.subarray(nameEnd, extraEnd))
    const attrs = raw.readUInt32LE(pos + 38)
    check(!(attrs & 0x10) && [0, 8].includes(attrs >>> 28), '源文件只允许普通文件')
    const flags = raw.readUInt16LE(pos + 8)
    const method = raw.readUInt16LE(pos + 10)
    check((method === 0 || method === 8) && !(flags & ~(method === 8 ? 0x80e : 0x800)),
      '源文件只支持未加密的存储或 Deflate 压缩')
    const size = raw.readUInt32LE(pos + 24)
    check(size > 0 && size <= limit, '源文件条目为空或过大')
    entries.push({ name, size, flags, method, offset: raw.readUInt32LE(pos + 42),
      header: raw.subarray(pos + 6, pos + 16), sizes: raw.subarray(pos + 16, pos + 28) })
    pos = next
  }
  check(pos === end && names.has('manifest.json') && names.has('site.json'), '源文件缺少清单或站点配置')

  // Android 顺序读取本地头。按偏移排序后要求整个区间连续、无重叠，两个视角必须看到相同条目。
  entries.sort((a, b) => a.offset - b.offset)
  const files = new Map<string, Buffer>()
  check(entries[0]?.offset === 0)
  for (const [i, entry] of entries.entries()) {
    const { name, size, flags, method, offset, header, sizes } = entry
    const boundary = entries[i + 1]?.offset ?? directory
    check(offset + 30 <= boundary && boundary <= directory && raw.readUInt32LE(offset) === 0x04034b50)
    check(header.equals(raw.subarray(offset + 4, offset + 14)))
    const nameEnd = offset + 30 + raw.readUInt16LE(offset + 26)
    const start = nameEnd + raw.readUInt16LE(offset + 28)
    const stop = start + sizes.readUInt32LE(4)
    check(stop <= boundary && raw.toString('latin1', offset + 30, nameEnd) === name)
    checkExtra(raw.subarray(nameEnd, start))
    const local = raw.subarray(offset + 14, offset + 26)
    if (flags & 8) {
      // ZipOutputStream 先写零占位，随后写带可选签名的 CRC 和长度描述符。
      check(local.every(byte => byte === 0) || local.equals(sizes))
      check(boundary - stop === 12 || (boundary - stop === 16 && raw.readUInt32LE(stop) === 0x08074b50))
      check(sizes.equals(raw.subarray(boundary - 12, boundary)))
    } else {
      check(stop === boundary && local.equals(sizes))
    }
    const data = raw.subarray(start, stop)
    const bytes = method === 8 ? inflate(data, size) : data
    check(bytes.length === size && crc32(bytes) === sizes.readUInt32LE(0), '源文件条目长度或 CRC 校验失败')
    check(isUtf8(bytes) && !bytes.includes(0), '源文件应为不含空字符的 UTF-8 文本')
    files.set(name, bytes)
  }
  return files
}

function object(value: unknown): value is Config {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

function json(bytes: Buffer, manifest = false): Config {
  const text = bytes.toString('utf8')
  let quoted = false, depth = 0
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (quoted && c === '\\') i++
    else if (c === '"') quoted = !quoted
    else if (!quoted && (c === '{' || c === '[')) check(++depth <= 64, '源配置嵌套过深')
    else if (!quoted && (c === '}' || c === ']')) depth--
  }
  let value: unknown
  try {
    // Android 区分整数 1 与 1.0、1e0。只在小清单里检查数字原文。
    value = JSON.parse(text, manifest ? (key, item, context?: { source?: string }) =>
      key === 'formatVersion' && context?.source !== '1' ? null : item : undefined)
  } catch {
    throw new Error('源清单或站点配置的 JSON 格式错误')
  }
  check(object(value), '源清单和站点配置必须是 JSON 对象')
  return value
}

function label(value: unknown, required = false) {
  if (value === undefined && !required) return ''
  check(typeof value === 'string', '源信息缺失或格式错误')
  const s = value.trim()
  check((!required || s) && s.length <= 128 && !/[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]/.test(s),
    '源信息为空、过长或包含控制字符')
  return s
}

function https(value: string) {
  const error = '请使用不带用户凭据的有效 HTTPS 地址'
  check(/^https:\/\/[^/?#]+/i.test(value) && !/[\s\\\x00-\x1f\x7f]/.test(value)
    && !/^https:\/\/[^/?#]*@/i.test(value) && URL.canParse(value), error)
  return new URL(value)
}

function scriptId(value: unknown) {
  if (value === undefined) return ''
  check(typeof value === 'string', 'web.spider 应填写脚本 ID 或 HTTPS 地址')
  let id = value.trim()
  if (!id) return ''
  if (/^https:\/\//i.test(id)) {
    const path = https(id).pathname
    let end = path.length
    while (end && path[end - 1] === '/') end--
    id = path.slice(path.lastIndexOf('/', end - 1) + 1, end).replace(/\.js$/i, '')
  }
  check(/^[a-z0-9][a-z0-9_-]{0,31}$/.test(id), '脚本 ID 无效')
  return id
}

// 按 SpiderStore 的规则跳过注释、引号和正则。只读取字面量，不加载脚本。
function* tokens(src: string): Generator<string, void> {
  const token = /\s+|\/\/[^\n]*|\/\*|[\w$]+|[\s\S]/y
  while (token.lastIndex < src.length) {
    const start = token.lastIndex
    const word = token.exec(src)![0]
    if (word === '/*') {
      const end = src.indexOf('*/', token.lastIndex)
      if (end < 0) return
      token.lastIndex = end + 2
      continue
    }
    if (/^\s|^\/\//.test(word)) continue
    let prev = start - 1
    if (word === '/') while (prev >= 0 && /\s/.test(src.charAt(prev))) prev--
    const regex = word === '/' && (prev < 0 || '([{,;:=!&|?+-*%~^<>'.includes(src.charAt(prev)))
    if (!regex && word !== '"' && word !== "'" && word !== '`') {
      yield word
      continue
    }
    let inClass = false
    while (token.lastIndex < src.length) {
      const c = src[token.lastIndex++]
      if (c === '\\') token.lastIndex++
      else if (regex && c === '[') inClass = true
      else if (regex && c === ']') inClass = false
      else if (regex && c === '\n') return
      else if (!inClass && c === word) break
    }
    yield src.slice(start, token.lastIndex)
  }
}

function spiderHosts(script: string, id: string, hosts: Set<string>) {
  const stream = tokens(script)
  const take = () => stream.next().value ?? ''
  const literal = (s: string) => /^(['"`])([^'"`]*)\1$/.exec(s)?.[2]
  let word = take()
  while (word && !(word === '__spiderSite' && take() === '=' && take() === '{')) word = take()
  check(word, '未找到脚本的 __spiderSite 声明')
  let depth = 1, hasId = false, hasAbi = false, key = true
  let insideHosts = false
  let candidate: string | undefined
  while ((word = take())) {
    if (insideHosts && depth === 2) {
      if (word === ',' || word === ']') {
        if (candidate && hostname.test(candidate)) hosts.add(candidate)
        candidate = undefined
        insideHosts = word === ','
      } else {
        if (candidate !== undefined || literal(word) === undefined) insideHosts = false
        candidate = literal(word)
      }
    }
    if (word === '}' || word === ']' || word === ')') depth--
    if (depth === 0) break
    if (word === '{' || word === '[' || word === '(') depth++
    const field = key && depth === 1
    key = depth === 1 && word === ','
    if (!field) continue
    if (literal(word) === 'requires') word = 'requires'
    if (!['id', 'requires', 'hosts'].includes(word)) continue
    check(take() === ':', '脚本元信息写法无效')
    if (word === 'hosts') {
      insideHosts = take() === '['
      if (insideHosts) depth++
      candidate = undefined
      continue
    }
    const value = take()
    if (word === 'id') {
      check(!hasId && literal(value) === id, '脚本 ID 与站点配置不一致')
      hasId = true
    } else if (word === 'requires') {
      const abi = literal(value)?.trim()
      const minimum = abi?.match(/^>=\s*(\d+)$/)?.[1]
      check(!hasAbi && (abi === '' || Number(minimum) <= 1), '脚本 ABI 声明无效或需要新版应用')
      hasAbi = true
    }
    const end = take()
    if (end === '}') break
    check(end === ',', '脚本 ID 和 ABI 必须使用字符串字面量')
    key = true
  }
  check(hasId, '脚本缺少有效的 ID 声明')
}

function validateSite(site: Config, web: Config, id: string) {
  check(!['sources', 'urls', 'sites', 'spider'].some(key => Object.hasOwn(site, key)), '请选择仅在 web 中声明脚本的单站配置')
  if (site.origin !== undefined && site.origin !== '') {
    check(typeof site.origin === 'string' && /^https:\/\/[^/?#]+\/?$/.test(site.origin), 'origin 必须是 HTTPS 根地址')
    https(site.origin)
  }
  if (!id) {
    const paths = web.paths
    check(object(paths) && typeof paths.home === 'string' && paths.home.trim(), '接口源缺少 web.paths.home')
    check(object(web.categories) && Object.keys(web.categories).length, '接口源缺少 web.categories')
    if (!site.origin) {
      check(paths.home.startsWith('https://') && typeof paths.detail === 'string' && paths.detail.startsWith('https://'),
        '未配置 origin 时首页和详情必须使用 HTTPS 绝对地址')
      for (const path of Object.values(paths)) {
        if (typeof path === 'string' && path && !path.startsWith('@')) https(path)
      }
    }
  }
  if (object(web.categories)) {
    for (const [slug, value] of Object.entries(web.categories)) {
      if (slug.startsWith('_')) continue
      check((typeof value === 'number' || typeof value === 'string') && !['', '0'].includes(String(value).trim()),
        'web.categories 中存在无效分类')
    }
  }
  if (object(web.fields)) {
    for (const [role, keys] of Object.entries(web.fields)) {
      check(role.startsWith('_') || (Array.isArray(keys) && keys.length), 'web.fields 中的候选字段列表无效')
    }
  }
  if (object(web.shapes)) {
    const actions = ['home', 'list', 'detail', 'episode', 'search', 'category', 'recommend', 'newest', 'tags', 'tag-list']
    for (const [action, spec] of Object.entries(web.shapes)) {
      if (action.startsWith('_') || action === 'envelope') continue
      check(actions.includes(action) && object(spec), 'web.shapes 中存在无效动作')
      for (const [key, value] of Object.entries(spec)) {
        check(key.startsWith('_') || (typeof value === 'string' && value.length)
          || (object(value) && Array.isArray(value.div) && value.div.length === 2), 'web.shapes 中的字段映射无效')
      }
    }
  }
  if (site.cover !== undefined) {
    check(object(site.cover), '封面配置无效')
    const { mode, allowedHosts, key, iv } = site.cover
    check(mode === undefined || mode === 'auto' || mode === 'plain' || mode === 'aes-cbc', '封面模式无效')
    if (mode === 'aes-cbc') check(typeof key === 'string' && key && typeof iv === 'string' && iv, '封面配置缺少密钥或 IV')
    if (allowedHosts !== undefined) {
      check(Array.isArray(allowedHosts) && allowedHosts.length && allowedHosts.every(host =>
        typeof host === 'string' && hostname.test(host) && !host.startsWith('*') && !host.endsWith('*')
        && host.indexOf('*') === host.lastIndexOf('*')), '封面域名列表无效')
    }
  }
}

export function parsePackage(raw: Buffer): {
  name: string, author: string, version: string, spiderId: string, hosts: string[], site: Config, script: string | null
} {
  const files = unzip(raw)
  const manifest = json(files.get('manifest.json')!, true)
  check(manifest.format === 'aiisource' && manifest.formatVersion === 1, '暂不支持此源文件版本')
  const config = files.get('site.json')!
  const js = files.get('spider.js')
  const digest = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex')
  check(digest(config) === manifest.siteSha256 && (js ? digest(js) === manifest.spiderSha256
    : !Object.hasOwn(manifest, 'spiderSha256')), '源文件 SHA-256 摘要校验失败')
  const name = label(manifest.name, true), author = label(manifest.author), version = label(manifest.version)
  const site = json(config)
  delete site.__url
  check(object(site.web), '缺少单站配置 web 对象')
  const spiderId = scriptId(site.web.spider)
  check(Boolean(spiderId) === Boolean(js), 'web.spider 与包内脚本必须同时提供或同时省略')
  validateSite(site, site.web, spiderId)
  const script = js?.toString('utf8') ?? null
  const hosts = new Set<string>()
  if (script !== null) spiderHosts(script, spiderId, hosts)
  for (const list of [object(site.http) && site.http.hosts, object(site.cover) && site.cover.allowedHosts]) {
    if (Array.isArray(list)) {
      for (const host of list) if (typeof host === 'string' && hostname.test(host)) hosts.add(host)
    }
  }
  return { name, author, version, spiderId, hosts: [...hosts], site, script }
}

export function marketSite(parsed: ReturnType<typeof parsePackage>, scriptUrl: string): Config {
  const { site, spiderId } = parsed
  if (!spiderId) return site
  const url = https(scriptUrl)
  check(url.pathname.endsWith(`/${spiderId}.js`), '市场脚本地址的文件名与脚本 ID 不一致')
  return { ...site, web: { ...site.web as Config, spider: scriptUrl } }
}
