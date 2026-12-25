import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { spawn, execFileSync } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { createServer } from 'node:net'

async function productionServer(t) {
  const dir = mkdtempSync(join(tmpdir(), 'aii-web-'))
  const password = randomBytes(24).toString('hex')
  const origin = 'https://watch.example.org'
  const probe = createServer().listen(0, '127.0.0.1')
  await once(probe, 'listening')
  const port = String(probe.address().port)
  probe.close()
  await once(probe, 'close')
  let child
  async function stop() {
    if (!child || child.exitCode !== null || child.signalCode) return
    const closed = once(child, 'exit')
    child.kill()
    await closed
  }
  t.after(async () => { await stop(); rmSync(dir, { recursive: true, force: true }) })
  async function start() {
    child = spawn(process.execPath, ['--import', './test/offline-github.mjs', '.output/server/index.mjs'], {
      env: { ...process.env, AII_ADMIN_PASSWORD: password, AII_DATA_DIR: dir, AII_PUBLIC_URL: origin,
        NITRO_HOST: '127.0.0.1', NITRO_PORT: port }, stdio: ['ignore','pipe','inherit'],
    })
    await new Promise((resolve, reject) => {
      child.stdout.on('data', data => { if (data.toString().includes('Listening')) resolve() })
      child.once('exit', () => reject(Error('请先运行 npm run build')))
    })
  }
  function pack(version, name = '教学') {
    const target = join(dir, `${name}-${version}.aiisource`)
    execFileSync('python3', ['../work/android/scripts/pack-source.py', '../skill/aiivideo-source/examples/demo.json', target,
      '--name', name, '--version', version, '--script', '../skill/aiivideo-source/examples/demo.js'])
    return readFileSync(target)
  }
  await start()
  let cookie = ''
  async function call(path, status = 200, body, extra = {}) {
    const form = body instanceof FormData
    const response = await fetch(`http://127.0.0.1:${port}/api/${path}`, {
      method: !body ? 'GET' : path.startsWith('admin/sources/') ? 'PATCH' : 'POST',
      headers: { 'x-aii-admin': '1', cookie, origin, ...(!form && body && { 'content-type': 'application/json' }), ...extra },
      body: form ? body : JSON.stringify(body),
    })
    if (response.status !== status) assert.fail(`${path}: ${response.status} ${await response.text()}`)
    if (response.headers.has('set-cookie')) cookie = response.headers.get('set-cookie').split(';')[0]
    if (response.headers.get('content-type')?.includes('application/json')) return response.json()
    return response
  }
  async function upload(raw, id, status) {
    const data = new FormData()
    data.append('file', new Blob([raw]), 'demo.aiisource')
    if (id) data.append('id', id)
    return call('admin/upload', status, data)
  }
  return { port, origin, password, start, stop, pack, call, upload, get cookie() { return cookie } }
}

test('正式服务 · 草稿隔离、上线、升级、回退、重启与下架', { timeout: 30000 }, async t => {
  const server = await productionServer(t)
  const { port, origin, password, start, stop, pack, call, upload } = server
  const one = pack('1'), two = pack('2')
  const manifest = JSON.parse(readFileSync('../android-update-v3.json', 'utf8'))
  const release = await call('release')
  assert.deepEqual(release, { version: manifest.versionName, size: manifest.size, sha256: manifest.sha256,
    url: manifest.urls[0], notes: manifest.notes })
  assert.equal(new URL(release.url).pathname.split('/').pop(), manifest.apk)
  const home = await fetch(`http://127.0.0.1:${port}/`)
  assert.equal(home.status, 200)
  const main = (await home.text()).match(/<main\b[^>]*>([\s\S]*?)<\/main>/)?.[1] || ''
  for (const expected of [manifest.tag, '/cinema/dawn.webp', 'href="/download"', 'href="/library"', 'href="/guide"']) {
    assert.ok(main.includes(expected), `首页正文缺少 ${expected}`)
  }
  assert.match(main, /<video\b[^>]*preload="none"/)
  assert.doesNotMatch(main, /\.mp4\b/)
  for (const asset of ['dawn.webp', 'light-trace.mp4', 'light-trace-vertical.mp4']) {
    const media = await fetch(`http://127.0.0.1:${port}/cinema/${asset}`, { method: 'HEAD' })
    assert.equal(media.status, 200, asset)
    assert.ok(Number(media.headers.get('content-length')) > 0, asset)
    if (!asset.endsWith('.mp4')) continue
    const url = `http://127.0.0.1:${port}/trailer/${asset}`
    const data = readFileSync(`public/cinema/${asset}`)
    const size = data.length
    for (const [range, start, end] of [['0-1', 0, 1], [`${size-32}-`, size-32, size-1], ['-8', size-8, size-1]]) {
      const part = await fetch(url, { headers: { range: `bytes=${range}` } })
      assert.equal(part.status, 206)
      assert.equal(part.headers.get('content-range'), `bytes ${start}-${end}/${size}`)
      assert.deepEqual(Buffer.from(await part.arrayBuffer()), data.subarray(start, end + 1))
    }
    const invalid = await fetch(url, { headers: { range: `bytes=${size}-` } })
    assert.equal(invalid.status, 416)
    assert.equal(invalid.headers.get('content-range'), `bytes */${size}`)
  }
  const page = await fetch(`http://127.0.0.1:${port}/download`)
  assert.equal(page.status, 200)
  const html = await page.text()
  for (const expected of [manifest.tag, manifest.sha256, `href="${release.url}"`, (manifest.size / 1048576).toFixed(1)]) {
    assert.ok(html.includes(expected), `下载页缺少 ${expected}`)
  }
  await call('admin/sources', 401)
  await call('admin/login', 403, { password }, { origin: 'https://bad.example.org' })
  await call('admin/login', 401, { password: 'wrong' })
  await call('admin/login', 200, { password })
  assert.equal((await call('admin/session')).authenticated, true)
  await upload(Buffer.from('bad'), null, 422)
  const first = await upload(one)
  const { id } = first
  const edit = `admin/sources/${id}`
  const publish = publishedVersionId => call(edit, 200, { publishedVersionId })
  const v1 = first.versions[0].id
  const item = `sources/${id}`
  const link = `${item}/download/${v1}`
  const site = `market/${id}/site.json`
  const qr = `${item}/qr.png`
  await upload(one, id, 409)
  await call(edit, 200, { name: '演示', category: '教学', description: '例子' })
  assert.deepEqual(await call('sources'), [])
  for (const path of [item, link, site, qr]) await call(path, 404)
  await publish(v1)
  assert.equal((await call(item)).siteUrl, `${origin}/api/${site}`)
  const png = await call(qr)
  assert.match(png.headers.get('content-type'), /^image\/png/)
  const code = Buffer.from(await png.arrayBuffer())
  assert.equal(code.subarray(0, 8).toString('hex'), '89504e470d0a1a0a')
  assert.equal((await call('market-url')).url, `${origin}/api/market.json`)
  assert.deepEqual((await call('market.json')).sources, [{ name: '演示', desc: '例子', url: `${origin}/api/${site}` }])
  const script = (await call(site)).web.spider
  assert.equal(script, `${origin}/api/market/${id}/${v1}/demo.js`)
  const path = script.slice(`${origin}/api/`.length)
  const js = await call(path)
  assert.match(js.headers.get('content-type'), /^text\/plain/)
  assert.equal(js.headers.get('x-content-type-options'), 'nosniff')
  assert.equal(await js.text(), readFileSync('../skill/aiivideo-source/examples/demo.js', 'utf8'))
  assert.deepEqual(Buffer.from(await (await call(link)).arrayBuffer()), one)
  const v2 = (await upload(two, id)).versions[0].id
  assert.equal((await call(item)).versions.length, 1)
  await call(`${item}/download/${v2}`, 404)
  await publish(v2)
  assert.deepEqual(Buffer.from(await (await call(qr)).arrayBuffer()), code)
  assert.equal((await call(item)).versions.length, 2)
  await publish(v1)
  await stop()
  await start()
  assert.equal((await call(item)).publishedVersionId, v1)
  await call('admin/sources', 401)
  await call('admin/login', 200, { password })
  await publish(null)
  for (const url of [item, link, `${item}/download/${v2}`, site, path, qr]) await call(url, 404)
  assert.deepEqual((await call('market.json')).sources, [])
  const old = server.cookie
  await call('admin/logout', 200, {})
  await call('admin/sources', 401, undefined, { cookie: old })
})

test('正式服务 · 资源库卡片 SSR', { timeout: 30000 }, async t => {
  const { port, origin, password, pack, call, upload } = await productionServer(t)
  await call('admin/login', 200, { password })

  async function publish(name, category) {
    const { id, versions } = await upload(pack('1', name))
    return call(`admin/sources/${id}`, 200, { category, publishedVersionId: versions[0].id })
  }

  let draft
  async function checkLibrary(query, expected) {
    // 访客请求不带管理会话。只从正文提取链接，脚本中仍会包含筛选前的全部公开资源。
    const url = new URL(`http://127.0.0.1:${port}/library`)
    url.search = new URLSearchParams(query).toString()
    const response = await fetch(url)
    assert.equal(response.status, 200, url.href)
    const html = await response.text()
    const main = html.match(/<main\b[^>]*>([\s\S]*?)<\/main>/)?.[1] || ''
    assert.ok(main.includes(`${origin}/api/market.json`), `${url.href} 缺少市场地址`)
    if (draft) {
      for (const value of [draft.id, draft.name, draft.versions[0].id]) {
        assert.ok(!html.includes(value), `${url.href} 泄露草稿 ${value}`)
      }
    }
    const links = Array.from(main.matchAll(/<a\b[^>]*\shref="([^"]+)"/g), match => match[1].split(/[?#]/)[0])
    const details = new Set(links.filter(path => path.startsWith('/library/')))
    assert.deepEqual(details, new Set(expected.map(item => `/library/${item.id}`)), `${url.href} 详情链接`)
    const downloads = new Set(links.filter(path => /^\/api\/sources\/[^/]+\/download\//.test(path)))
    const expectedDownloads = expected.map(item => `/api/sources/${item.id}/download/${item.publishedVersionId}`)
    assert.deepEqual(downloads, new Set(expectedDownloads), `${url.href} 直接下载链接`)
  }

  await t.test('空库显示市场地址', () => checkLibrary({}, []))
  draft = await upload(pack('1', '未发布星图'))
  await t.test('仅有草稿时没有公开资源', () => checkLibrary({}, []))
  const sea = await publish('深海潮汐', '自然')
  await t.test('单条发布显示详情和当前版本下载链接', () => checkLibrary({}, [sea]))
  const city = await publish('古城街巷', '人文')
  await t.test('多条发布各自链接到对应资源', () => checkLibrary({}, [sea, city]))
  await t.test('按分类筛选', () => checkLibrary({ category: '自然' }, [sea]))
  await t.test('按关键词筛选', () => checkLibrary({ q: '街巷' }, [city]))
  await t.test('分类与关键词没有交集', () => checkLibrary({ category: '自然', q: '街巷' }, []))
  await t.test('搜索草稿关键词没有结果', () => checkLibrary({ q: '星图' }, []))
})

test('正式服务 · 自定义封面的权限、更新、持久化与恢复默认', { timeout: 30000 }, async t => {
  const { default: jpeg } = await import('jpeg-js')
  const server = await productionServer(t)
  const { port, password, pack, call, upload, stop, start } = server
  const base = `http://127.0.0.1:${port}`
  const guest = path => call(path, 200, undefined, { cookie: '' })
  await call('admin/login', 200, { password })
  const draft = await upload(pack('1', '林间晨雾'))
  const item = `sources/${draft.id}`
  const edit = `admin/${item}`
  const publishedVersionId = draft.versions[0].id
  assert.ok(!draft.coverUrl)

  function picture(shade, width = 1440, height = 720, comments = []) {
    return jpeg.encode({ width, height, data: Buffer.alloc(width * height * 4, shade), comments }, 85).data
  }
  // 用 JPEG 注释段补足文件长度，恰好 1 MiB 和超出 1 字节的图片具有相同的 base64 长度。
  const dark = picture(32)
  function boundary(extra) {
    const comments = Array(15).fill('x'.repeat(65536 - 4))
    comments.push('x'.repeat(65536 - 4 - dark.length + extra))
    const bytes = picture(32, 1440, 720, comments)
    assert.equal(bytes.length, 1024 * 1024 + extra)
    return bytes.toString('base64')
  }
  async function checkImage(url, status, shade, cookie = '') {
    const response = await fetch(base + url, { headers: cookie ? { cookie } : {} })
    assert.equal(response.status, status, url)
    const bytes = Buffer.from(await response.arrayBuffer())
    if (status !== 200) return
    assert.match(response.headers.get('content-type'), /^image\/jpeg\b/)
    const { width, height, data, comments } = jpeg.decode(bytes)
    assert.deepEqual([width, height], [1440, 720])
    assert.ok(!comments?.length, '封面保留了上传时的 JPEG 注释')
    assert.ok(Math.abs(data[0] - shade) <= 2, `${url} 返回了错误的封面`)
  }
  async function checkCard(expected) {
    const response = await fetch(`${base}/library`)
    assert.equal(response.status, 200)
    const html = await response.text()
    if (!expected) return assert.ok(!html.includes(draft.id), '未发布的资源出现在资源库')
    const card = html.match(/<article\b[^>]*>[\s\S]*?<\/article>/g)?.find(entry => entry.includes(`/library/${draft.id}`))
    assert.equal(card?.match(/<img\b[^>]*\ssrc="([^"]+)"/)?.[1], expected, '资源库卡片封面')
  }
  async function publicCover() {
    const { coverUrl } = await guest(item)
    assert.equal((await guest('sources'))[0].coverUrl, coverUrl)
    return coverUrl
  }

  const first = await call(edit, 200, { category: '自然', cover: boundary(0) })
  assert.match(first.coverUrl, /^\/api\/admin\//)
  await checkImage(first.coverUrl, 200, 32, server.cookie)
  await checkImage(first.coverUrl, 401)
  const draftUrl = first.coverUrl.replace('/api/admin/', '/api/')
  await checkImage(draftUrl, 404)
  await call(edit, 401, { cover: null }, { cookie: '' })
  assert.deepEqual(await guest('sources'), [])
  await call(item, 404, undefined, { cookie: '' })
  await checkCard()

  const published = await call(edit, 200, { publishedVersionId })
  assert.equal(published.coverUrl, first.coverUrl)
  const oldUrl = await publicCover()
  assert.match(oldUrl, /^\/api\/sources\//)
  assert.equal(oldUrl, draftUrl)
  await checkImage(oldUrl, 200, 32)
  await checkCard(oldUrl)

  const light = picture(208).toString('base64')
  const updated = await call(edit, 200, { cover: light, description: '晨光' })
  assert.match(updated.coverUrl, /^\/api\/admin\//)
  assert.notEqual(updated.coverUrl, first.coverUrl)
  const url = await publicCover()
  assert.match(url, /^\/api\/sources\//)
  assert.notEqual(url, oldUrl)
  await checkImage(first.coverUrl, 404, undefined, server.cookie)
  await checkImage(oldUrl, 404)
  await checkImage(updated.coverUrl, 200, 208, server.cookie)
  await checkImage(url, 200, 208)
  await checkCard(url)

  const invalid = {
    '非字符串': false, '空字符串': '', '非法 base64': `${light}!!!!`, '非图片': Buffer.from('文本').toString('base64'),
    '带前缀': `data:image/jpeg;base64,${light}`, '尺寸错误': picture(32, 16, 8).toString('base64'),
    '截断图片': dark.subarray(0, 128).toString('base64'), '超出 1 字节': boundary(1),
  }
  for (const [reason, cover] of Object.entries(invalid)) {
    await t.test(`拒绝${reason}并保留原资料`, async () => {
      await call(edit, 422, { name: '无效更名', publishedVersionId: null, cover })
      assert.deepEqual(await call('admin/sources'), [updated])
    })
  }
  await call(edit, 413, { cover: 'A'.repeat(2 * 1024 * 1024) })
  assert.deepEqual(await call('admin/sources'), [updated])
  assert.equal(await publicCover(), url)
  await checkImage(url, 200, 208)

  await stop()
  await start()
  assert.equal(await publicCover(), url)
  await checkImage(url, 200, 208)
  await checkImage(updated.coverUrl, 401, undefined, server.cookie)
  await call('admin/login', 200, { password })
  const hidden = await call(edit, 200, { publishedVersionId: null })
  assert.equal(hidden.coverUrl, updated.coverUrl)
  await checkImage(url, 404)
  await checkImage(hidden.coverUrl, 200, 208, server.cookie)
  await checkCard()

  await call(edit, 200, { publishedVersionId })
  const restored = await publicCover()
  await checkImage(restored, 200, 208)
  assert.ok(!(await call(edit, 200, { cover: null })).coverUrl)
  assert.ok(!(await publicCover()))
  await checkImage(hidden.coverUrl, 404, undefined, server.cookie)
  await checkImage(restored, 404)
  await checkCard('/cinema/forest.webp')
})
