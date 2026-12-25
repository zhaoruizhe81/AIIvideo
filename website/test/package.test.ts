import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { test } from 'node:test'
import { crc32, deflateRawSync } from 'node:zlib'
import { marketSite, parsePackage } from '../server/lib/package.ts'

const rest = { origin: 'https://example.org', web: { paths: { home: '/home' }, categories: { movie: 1 } } }
const demo = { web: { spider: 'demo' } }
const js = `__spiderSite = { id: 'demo', requires: '>=1', hosts: ['api.example.org'] }`
const MiB = 1024 * 1024
type Member = [string, Buffer]

function members(site: unknown = rest, script?: string | Buffer, meta: object = {}): Member[] {
  const config = Buffer.isBuffer(site) ? site : Buffer.from(JSON.stringify(site, null, 2) + '\r\n')
  const sha = (data: Buffer | string) => createHash('sha256').update(data).digest('hex')
  const manifest = { format: 'aiisource', formatVersion: 1, name: ' 示例 ', siteSha256: sha(config),
    spiderSha256: script === undefined ? undefined : sha(script), ...meta }
  const entries: Member[] = [['manifest.json', Buffer.from(JSON.stringify(manifest))], ['site.json', config]]
  if (script !== undefined) entries.push(['spider.js', Buffer.from(script)])
  return entries
}

// 保留原始文件名与顺序，构造重复路径、Android 数据描述符和可逐字节修改的头部。
function zip(entries: Member[], mode: 'store' | 'deflate' | 'android' = 'deflate') {
  const parts: Buffer[] = [], directory: Buffer[] = []
  let offset = 0
  for (const [path, data] of entries) {
    const name = Buffer.from(path)
    const compressed = mode === 'store' ? data : deflateRawSync(data)
    const header = Buffer.alloc(30)
    header.writeUInt32LE(0x04034b50)
    header.writeUInt16LE(20, 4)
    header.writeUInt16LE(mode === 'android' ? 0x808 : 0, 6)
    header.writeUInt16LE(mode === 'store' ? 0 : 8, 8)
    header.writeUInt32LE(crc32(data), 14)
    header.writeUInt32LE(compressed.length, 18)
    header.writeUInt32LE(data.length, 22)
    header.writeUInt16LE(name.length, 26)
    const central = Buffer.alloc(46)
    central.writeUInt32LE(0x02014b50)
    central.writeUInt16LE(20, 4)
    header.copy(central, 6, 4)
    central.writeUInt32LE(offset, 42)
    directory.push(central, name)
    const descriptor = Buffer.alloc(mode === 'android' ? 16 : 0)
    if (mode === 'android') {
      descriptor.writeUInt32LE(0x08074b50)
      header.copy(descriptor, 4, 14, 26)
      header.fill(0, 14, 26)
    }
    parts.push(header, name, compressed, descriptor)
    offset += header.length + name.length + compressed.length + descriptor.length
  }
  const index = Buffer.concat(directory)
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(entries.length, 8)
  end.writeUInt16LE(entries.length, 10)
  end.writeUInt32LE(index.length, 12)
  end.writeUInt32LE(offset, 16)
  return Buffer.concat([...parts, index, end])
}

function invalid(raw: Buffer, reason = /[\u4e00-\u9fff]/) {
  assert.throws(() => parsePackage(raw), (error: unknown) => {
    assert.ok(error instanceof Error)
    assert.match(error.message, reason)
    assert.doesNotMatch(error.message, /secret|example\.org|\/Users\//i)
    return true
  })
}

test('纯接口源保留原配置，摘要按带缩进和换行的原始字节计算', () => {
  const parsed = parsePackage(zip(members(), 'store'))
  assert.deepEqual(parsed, { name: '示例', author: '', version: '', spiderId: '', hosts: [], site: rest, script: null })
  assert.deepEqual(marketSite(parsed, ''), rest)
  const absolute = { web: { paths: { home: 'https://example.org/home', detail: 'https://example.org/{id}' }, categories: { x: '甲' } } }
  assert.deepEqual(parsePackage(zip(members(absolute))).site, absolute)
})

test('只静态读取脚本元信息，按 Android 预览顺序合并域名，市场 URL 保留 ID', () => {
  const site = { web: { spider: 'https://old.example.org/demo.js?v=3', api: '/data' },
    http: { hosts: ['api.example.org', 'video.example.org'] }, cover: { allowedHosts: ['pic.*.org'] } }
  const script = `// __spiderSite = { id: 'fake' }
    const note = "__spiderSite = { id: 'fake' }";
    const re = /['"{}]/;
    throw Error('脚本不应执行');
    __spiderSite = { id: 'demo', name: '示例', requires: '>= 1',
      nested: { hosts: ['fake'] }, hosts: ['api.example.org', /* 注释 */ 'cdn.example.org'],
      home(){return {id:'other', hosts:['fake']}} }`
  const raw = zip(members({ ...site, __url: 'secret' }, script, { version: '2', author: ' 甲 ' }), 'android')
  const parsed = parsePackage(raw)
  assert.deepEqual(parsed, { name: '示例', author: '甲', version: '2', spiderId: 'demo', site, script,
    hosts: ['api.example.org', 'cdn.example.org', 'video.example.org', 'pic.*.org'] })
  const url = 'https://market.example.org/versions/123/demo.js?v=2'
  assert.deepEqual(marketSite(parsed, url), { ...site, web: { ...site.web, spider: url } })
  assert.deepEqual(parsed.site, site)
  for (const bad of ['http://example.org/demo.js', 'https://user:secret@example.org/demo.js', 'https://example.org/wrong.js']) {
    assert.throws(() => marketSite(parsed, bad), /HTTPS|ID/)
  }
})

test('大包接受 1 MiB 配置和 2 MiB 脚本，包含高压缩比的合法内容', () => {
  const site = Buffer.from(JSON.stringify(demo).padEnd(MiB))
  const script = `const data = '${'a'.repeat(2 * MiB - js.length - 17)}';\n${js}`
  assert.equal(script.length, 2 * MiB)
  for (const mode of ['store', 'deflate'] as const) {
    assert.equal(parsePackage(zip(members(site, script), mode)).script, script)
  }
})

test('压缩包和各成员都有上限，伪造小尺寸也会在解压时中止', () => {
  invalid(Buffer.alloc(4 * MiB + 1), /4 MiB/)
  invalid(zip(members(rest, undefined, { padding: 'x'.repeat(16384) })), /过大/)
  invalid(zip(members(Buffer.alloc(MiB + 1))), /过大/)
  invalid(zip(members(demo, js.padEnd(2 * MiB + 1))), /过大/)
  const bomb = zip([['manifest.json', Buffer.alloc(8 * MiB, 65)], ['site.json', Buffer.from('{}')]])
  const directory = bomb.readUInt32LE(bomb.length - 6)
  bomb.writeUInt32LE(64, 22)
  bomb.writeUInt32LE(64, directory + 24)
  invalid(bomb, /解压/)
})

test('拒绝重复、未知、嵌套路径、被截断的目录和不一致的本地头或描述符', () => {
  for (const path of ['site.json', '../site.json', '/site.json', 'dir/spider.js', 'secret.txt']) {
    invalid(zip([...members(), [path, Buffer.from('abc')]]), /重复或未知/)
  }
  const raw = zip(members())
  invalid(raw.subarray(0, -1))
  invalid(Buffer.alloc(0))
  const directory = raw.readUInt32LE(raw.length - 6)
  for (const pos of [6, 8, 14, 18, 22, 26, 30, directory + 42, directory + 46, raw.length - 6]) {
    const bad = Buffer.from(raw)
    bad[pos] = bad[pos]! ^ 1
    invalid(bad)
  }
  const android = zip(members(), 'android')
  android.writeUInt32LE(42, android.readUInt32LE(android.length - 6) - 4)
  invalid(android)
  const overlap = Buffer.from(raw)
  overlap.writeUInt32LE(0, directory + 46 + 'manifest.json'.length + 42)
  invalid(overlap)
})

test('即便两个头一致也要检查加密标记、压缩方法、CRC 和两份摘要', () => {
  for (const [field, value] of [[6, 1], [8, 12], [14, 123]] as const) {
    const bad = zip(members())
    bad.writeUInt16LE(value, field)
    bad.writeUInt16LE(value, bad.readUInt32LE(bad.length - 6) + field + 2)
    invalid(bad, /未加密|CRC/)
  }
  for (const meta of [{ siteSha256: '0'.repeat(64) }, { spiderSha256: 'secret' }, { spiderSha256: undefined }]) {
    invalid(zip(members(demo, js, meta)), /摘要/)
  }
  invalid(zip(members(rest, undefined, { spiderSha256: null })), /摘要/)
})

test('拒绝无效 UTF-8、空字符、嵌套过深、非法清单和错误的站点类型，错误不泄露原文', () => {
  const decimal = members()
  const manifest = decimal[0]!
  manifest[1] = Buffer.from(manifest[1].toString().replace('"formatVersion":1', '"formatVersion":1.0'))
  invalid(zip(decimal), /版本/)
  for (const meta of [{ formatVersion: '1' }, { format: 'secret' }, { name: ' ' }, { version: 1 },
    { author: null }, { author: '甲\u202e乙' }, { name: '🌊'.repeat(65) }]) invalid(zip(members(rest, undefined, meta)))
  for (const site of [Buffer.from([255]), Buffer.from('secret{'), Buffer.from('\0'), { ...rest, sources: [] },
    { ...rest, origin: 'http://secret.example.org' }, { ...rest, spider: 'demo' }, { web: [] }, { web: {} },
    { web: rest.web }, { ...rest, extra: JSON.parse('['.repeat(64) + ']'.repeat(64)) }]) invalid(zip(members(site)))
  invalid(zip(members(demo, Buffer.concat([Buffer.from(js), Buffer.from([255])]))), /UTF-8/)
})

test('检查 Android 分类、映射和封面规则，允许注释键与除法映射', () => {
  const web = { ...rest.web, shapes: { envelope: '', list: { pages: { div: ['count', '$size'] } } },
    fields: { _note: '说明', title: ['name'] } }
  assert.deepEqual(parsePackage(zip(members({ ...rest, web }))).site.web, web)
  for (const bad of [{ categories: { foo: 0 } }, { fields: { title: [] } }, { shapes: { foo: {} } },
    { shapes: { list: { pages: { div: ['count'] } } } }]) {
    invalid(zip(members({ ...rest, web: { ...web, ...bad } })), /分类|字段|动作/)
  }
  for (const cover of [{ mode: 'aes-cbc' }, { allowedHosts: ['*.org'] }, { allowedHosts: ['pic.*.*.org'] }]) {
    invalid(zip(members({ ...rest, cover })), /封面/)
  }
})

test('脚本、引用、字面量 ID 和 ABI 必须匹配', () => {
  invalid(zip(members(demo)))
  invalid(zip(members(rest, js)))
  for (const spider of ['Demo', 'http://example.org/demo.js', 'https://secret@example.org/demo.js', 'other', null]) {
    invalid(zip(members({ web: { spider } }, js)))
  }
  for (const script of [`/* ${js} */`, `__spiderSite = { nested: {id: 'demo'} }`,
    `__spiderSite = { id: 'demo' + 'x' }`, js.replace('>=1', '>=2'), js.replace("'>=1'", '2')]) {
    invalid(zip(members(demo, script)))
  }
})
