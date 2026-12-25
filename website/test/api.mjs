import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { spawn, execFileSync } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { createServer } from 'node:net'

test('正式服务 · 草稿隔离、上线、升级、回退、重启与下架', { timeout: 30000 }, async t => {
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
  function pack(version) {
    const target = join(dir, `${version}.aiisource`)
    execFileSync('python3', ['../work/android/scripts/pack-source.py', '../skill/aiivideo-source/examples/demo.json', target,
      '--name', '教学', '--version', version, '--script', '../skill/aiivideo-source/examples/demo.js'])
    return readFileSync(target)
  }
  const one = pack('1'), two = pack('2')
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
  const old = cookie
  await call('admin/logout', 200, {})
  await call('admin/sources', 401, undefined, { cookie: old })
})
