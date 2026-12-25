import fallback from '../../shared/release.json'

const repo = 'zhaoruizhe81/AIIvideo'
const github = `https://github.com/${repo}`
const initial = { version: fallback.versionName, url: fallback.urls[0]!, sha256: fallback.sha256, size: fallback.size, notes: fallback.notes }
let cached = initial
let expires = 0
let refreshing: Promise<void> | undefined

async function refresh() {
  const result = await $fetch<{tag_name: string, assets: {name: string, size: number, digest: string, browser_download_url: string}[], body: string}>(
    `https://api.github.com/repos/${repo}/releases/latest`, { timeout: 3500, retry: 0, headers: { 'User-Agent': 'AIIvideo-website' } },
  )
  const tag = result.tag_name
  if (!/^v\d+\.\d+\.\d+$/.test(tag) || Number(tag.slice(1).split('.')[0]) < 3) throw Error('版本无效')
  const name = `AIIvideo-${tag}-release.apk`
  const asset = result.assets.find(a => a.name === name)
  const url = `${github}/releases/download/${tag}/${name}`
  if (!asset || asset.browser_download_url !== url || !/^sha256:[a-f0-9]{64}$/.test(asset.digest) || !(asset.size > 0)) throw Error('安装包信息不完整')
  cached = { version: tag.slice(1), url, sha256: asset.digest.slice(7), size: asset.size,
    notes: tag === fallback.tag ? fallback.notes : (result.body || '').split('\n').filter(line => !line.includes('```')).join('\n').slice(0, 4000) }
  expires = Date.now() + 600_000
}

export default defineEventHandler(async () => {
  if (Date.now() >= expires && !refreshing) {
    refreshing = refresh().catch(() => { expires = Date.now() + 60_000 }).finally(() => { refreshing = undefined })
  }
  if (refreshing) await Promise.race([refreshing, new Promise(resolve => setTimeout(resolve, 400))])
  return cached
})
