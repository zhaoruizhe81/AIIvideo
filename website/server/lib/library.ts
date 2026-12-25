import { DatabaseSync } from 'node:sqlite'
import { createHash, randomUUID } from 'node:crypto'
import { mkdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { decode, encode } from 'jpeg-js'
import { coverWidth, coverHeight, maxCoverBytes } from '../../shared/cover'
import type { SourceItem, SourceVersion } from '../../shared/types'
import { parsePackage, marketSite } from './package'
import { publicUrl } from './auth'

let connection: DatabaseSync | undefined
function database() {
  if (connection) return connection
  const dir = resolve(process.env.AII_DATA_DIR || '.data')
  mkdirSync(dir, { recursive: true, mode: 0o700 })
  const db = new DatabaseSync(resolve(dir, 'library.sqlite'))
  db.exec(`PRAGMA busy_timeout=5000; PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;
    CREATE TABLE IF NOT EXISTS sources (
      id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL DEFAULT '未分类',
      description TEXT NOT NULL DEFAULT '', current_id TEXT, modified INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS versions (
      id TEXT PRIMARY KEY, source_id TEXT NOT NULL REFERENCES sources(id),
      metadata TEXT NOT NULL, digest TEXT NOT NULL UNIQUE, package BLOB NOT NULL,
      released INTEGER NOT NULL DEFAULT 0);
    CREATE INDEX IF NOT EXISTS source_versions ON versions(source_id);
    CREATE TABLE IF NOT EXISTS covers (
      source_id TEXT PRIMARY KEY REFERENCES sources(id) ON DELETE CASCADE,
      digest TEXT NOT NULL, image BLOB NOT NULL);`)
  connection = db
  return db
}

function write<T>(action: (db: DatabaseSync) => T): T {
  const db = database()
  db.exec('BEGIN IMMEDIATE')
  try {
    const value = action(db)
    db.exec('COMMIT')
    return value
  } catch (error) {
    db.exec('ROLLBACK')
    throw error
  }
}

export function sources(admin = false, id?: string): SourceItem[] {
  const rows = database().prepare(`SELECT s.id,s.name,s.category,s.description,s.current_id,v.metadata,c.digest
    FROM sources s JOIN versions v ON v.source_id=s.id
    LEFT JOIN covers c ON c.source_id=s.id
    WHERE (? OR (s.current_id IS NOT NULL AND v.released=1)) AND (? IS NULL OR s.id=?)
    ORDER BY s.modified DESC,v.rowid DESC`).all(Number(admin), id ?? null, id ?? null)
  const items = new Map<string, SourceItem>()
  for (const row of rows) {
    const key = String(row.id)
    if (!items.has(key)) items.set(key, {
      id: key, name: String(row.name), category: String(row.category), description: String(row.description),
      coverUrl: row.digest ? `/api/${admin ? 'admin/' : ''}sources/${encodeURIComponent(key)}/cover/${row.digest}.jpg` : undefined,
      publishedVersionId: row.current_id as string | null, versions: [],
    })
    items.get(key)!.versions.push(JSON.parse(String(row.metadata)))
  }
  return [...items.values()]
}

export function getSource(id: string, admin = false) {
  const item = sources(admin, id)[0]
  if (!item) throw createError({ statusCode: 404, message: '资源不存在或已下架' })
  return item
}

// 扫码和市场共用同一个单站地址，切换发布版本后原二维码仍然有效。
export function siteUrl(id: string) {
  const origin = publicUrl()
  return origin ? `${origin}/api/market/${encodeURIComponent(id)}/site.json` : ''
}

export function addVersion(raw: Buffer, existingId?: string) {
  if (!raw.length || raw.length > 4 * 1024 * 1024) throw createError({ statusCode: 413, message: '请选择 4 MiB 以内的源文件' })
  let parsed
  try { parsed = parsePackage(raw) } catch (error) {
    throw createError({ statusCode: 422, message: error instanceof Error ? error.message : '源文件校验失败' })
  }
  const { name, version, author, spiderId, hosts } = parsed
  const sha256 = createHash('sha256').update(raw).digest('hex')
  const meta: SourceVersion = { id: randomUUID(), name, version, author, spiderId, hosts, sha256, size: raw.length, createdAt: new Date().toISOString() }
  const id = existingId || randomUUID()
  // Android 通过地址读取配置时比文件导入的上限更小，预留完整的脚本 URL。
  const site = marketSite(parsed, `${publicUrl() || 'https://example.org'}/api/market/${id}/${meta.id}/${spiderId}.js`)
  if (JSON.stringify(site).length > 512 * 1024) throw createError({ statusCode: 422, message: '配置过大，超过 Android 在线导入上限' })
  return write(db => {
    if (db.prepare('SELECT 1 FROM versions WHERE digest=?').get(sha256)) {
      throw createError({ statusCode: 409, message: '该文件已上传，请在原资源中管理版本' })
    }
    if (existingId) {
      const prior = getSource(id, true)
      if (prior.versions[0]?.spiderId !== spiderId) throw createError({ statusCode: 409, message: '脚本 ID 与原资源不同，请作为新资源上传' })
    } else {
      db.prepare('INSERT INTO sources(id,name,modified) VALUES(?,?,?)').run(id, name, Date.now())
    }
    db.prepare('INSERT INTO versions(id,source_id,metadata,digest,package) VALUES(?,?,?,?,?)')
      .run(meta.id, id, JSON.stringify(meta), sha256, raw)
    return getSource(id, true)
  })
}

function normalizeCover(value: unknown) {
  const invalid = () => createError({ statusCode: 422, message: '封面无效，请重新选择图片。' })
  if (typeof value !== 'string' || !value.startsWith('/9j/') || value.length > Math.ceil(maxCoverBytes / 3) * 4) throw invalid()
  const raw = Buffer.from(value, 'base64')
  if (raw.length > maxCoverBytes || raw.toString('base64') !== value || raw.readUInt16BE(raw.length - 2) !== 0xffd9) throw invalid()
  // 只保留解码后的像素，避免将上传文件中的位置、注释等元数据公开。
  try {
    const { width, height, data } = decode(raw, { tolerantDecoding: false, maxResolutionInMP: 1.1, maxMemoryUsageInMB: 48 })
    if (width !== coverWidth || height !== coverHeight) throw invalid()
    return encode({ width, height, data }, 88).data
  } catch { throw invalid() }
}

export function readCover(id: string, file: string, admin = false) {
  const row = database().prepare(`SELECT c.image FROM covers c JOIN sources s ON s.id=c.source_id
    WHERE s.id=? AND c.digest || '.jpg' = ? AND (? OR s.current_id IS NOT NULL)`).get(id, file, Number(admin))
  if (!row) throw createError({ statusCode: 404, message: '封面不存在或已下架' })
  return Buffer.from(row.image as Uint8Array)
}

export function editSource(id: string, updates: Record<string, unknown>) {
  const cover = updates.cover == null ? updates.cover : normalizeCover(updates.cover)
  return write(db => {
    const item = getSource(id, true)
    for (const field of ['name', 'category', 'description'] as const) {
      const value = updates[field]
      if (value === undefined) continue
      const limit = { name: 128, category: 40, description: 2000 }[field]
      if (typeof value !== 'string' || value.trim().length > limit || value.includes('\0') || (field === 'name' && !value.trim())) {
        throw createError({ statusCode: 400, message: '请检查名称、分类和简介长度' })
      }
      item[field] = value.trim() || (field === 'category' ? '未分类' : '')
    }
    const next = updates.publishedVersionId
    if (next === null) item.publishedVersionId = null
    else if (next !== undefined) {
      if (typeof next !== 'string' || !item.versions.some(v => v.id === next)) throw createError({ statusCode: 400, message: '请选择该源的有效版本' })
      db.prepare('UPDATE versions SET released=1 WHERE source_id=? AND id=?').run(id, next)
      item.publishedVersionId = next
    }
    db.prepare('UPDATE sources SET name=?,category=?,description=?,current_id=?,modified=? WHERE id=?')
      .run(item.name, item.category, item.description, item.publishedVersionId, Date.now(), id)
    if (cover === null) db.prepare('DELETE FROM covers WHERE source_id=?').run(id)
    else if (cover) {
      db.prepare(`INSERT INTO covers(source_id,digest,image) VALUES(?,?,?)
        ON CONFLICT(source_id) DO UPDATE SET digest=excluded.digest,image=excluded.image`)
        .run(id, createHash('sha256').update(cover).digest('hex'), cover)
    }
    return getSource(id, true)
  })
}

export function publicFile(id: string, version?: string) {
  const row = database().prepare(`SELECT v.id,v.package,v.digest FROM versions v JOIN sources s ON s.id=v.source_id
    WHERE s.id=? AND s.current_id IS NOT NULL AND v.released=1 AND v.id=COALESCE(?,s.current_id)`).get(id, version ?? null)
  if (!row) throw createError({ statusCode: 404, message: '找不到已发布的源文件' })
  return { id: String(row.id), raw: Buffer.from(row.package as Uint8Array), sha256: String(row.digest) }
}
