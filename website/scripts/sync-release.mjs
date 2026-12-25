import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import { isDeepStrictEqual } from 'node:util'

const source = new URL('../../android-update-v3.json', import.meta.url)
const target = new URL('../shared/release.json', import.meta.url)
const text = readFileSync(source, 'utf8')
const manifest = JSON.parse(text)
const { versionName, tag, apk, size, sha256, urls } = manifest
const url = `https://github.com/zhaoruizhe81/AIIvideo/releases/download/${tag}/${apk}`
if (!/^\d+\.\d+\.\d+$/.test(versionName) || Number(versionName.split('.')[0]) < 3 ||
    tag !== `v${versionName}` || apk !== `AIIvideo-${tag}-release.apk` ||
    !Array.isArray(urls) || urls[0] !== url || !Number.isSafeInteger(size) || size <= 0 ||
    !/^[a-f0-9]{64}$/i.test(sha256) || typeof manifest.notes !== 'string') {
  throw Error('请检查 android-update-v3.json 的版本、下载地址、大小、摘要和更新说明')
}
const current = existsSync(target) && JSON.parse(readFileSync(target, 'utf8'))
if (!isDeepStrictEqual(current, manifest)) {
  if (process.argv.includes('--check')) throw Error('官网备用清单已过期，请在 website 下运行 npm run sync:release')
  writeFileSync(target, text)
}
console.log(`官网备用版本 ${tag}，${size} 字节`)
