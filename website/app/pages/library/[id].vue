<script setup lang="ts">
import { ArrowLeft, Check, Copy, Download, FileDown, PackageOpen, ScanLine, ShieldAlert } from 'lucide-vue-next'
import type { SourceItem } from '#shared/types'
import { fountainLimit } from '~/utils/fountain'

const route = useRoute()
const { data: source, status, error, refresh } = await useFetch<SourceItem & { siteUrl: string }>(
  () => `/api/sources/${encodeURIComponent(String(route.params.id))}`,
)
const current = computed(() => source.value?.versions.find(v => v.id === source.value?.publishedVersionId))
const qrUrl = computed(() => source.value?.siteUrl && current.value && current.value.size > fountainLimit
  ? `/api/sources/${source.value.id}/qr.png` : '')
const copyLabel = ref('复制源地址')
const showAddress = ref(false)
watch(qrUrl, () => { copyLabel.value = '复制源地址'; showAddress.value = false })
async function copySite() {
  const url = source.value?.siteUrl
  if (!url) return
  try {
    await navigator.clipboard.writeText(url)
    if (source.value?.siteUrl === url) copyLabel.value = '已复制地址'
  } catch { showAddress.value = true }
}
const history = computed(() => [...(source.value?.versions ?? [])].sort((a, b) => b.createdAt.localeCompare(a.createdAt)))
const missing = computed(() => error.value?.statusCode === 404 || (status.value === 'success' && !current.value))
if (import.meta.server && (missing.value || error.value)) {
  setResponseStatus(missing.value ? 404 : 503)
}
useSeoMeta({
  title: () => `${source.value?.name || '内容源'} · 资源库`,
  description: () => source.value?.description || '下载 AIIvideo 内容源，查看版本历史、访问域名和扫码导入说明。',
})

function downloadUrl(sourceId: string, versionId: string) {
  return `/api/sources/${encodeURIComponent(sourceId)}/download/${encodeURIComponent(versionId)}`
}

function fileSize(bytes: number) {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${Number((bytes / 1024).toFixed(1))} KiB`
  return `${Number((bytes / (1024 * 1024)).toFixed(2))} MiB`
}
</script>

<template>
  <div class="frame detail">
    <NuxtLink class="back" :to="{ path: '/library', query: { q: route.query.q, category: route.query.category } }">
      <ArrowLeft :size="17" aria-hidden="true" />返回资源库
    </NuxtLink>

    <div v-if="missing" class="message">
      <PackageOpen :size="50" :stroke-width="1.4" aria-hidden="true" />
      <h1>这个内容源暂不可用</h1>
      <p>地址可能有误，或该内容源已下架。</p>
      <NuxtLink class="pill" to="/library">浏览全部内容源</NuxtLink>
    </div>
    <div v-else-if="error" class="message" role="alert">
      <h1>内容源加载失败</h1>
      <button type="button" @click="refresh()">重新加载</button>
    </div>
    <p v-else-if="status === 'pending'" class="message" role="status">正在加载内容源…</p>

    <article v-else-if="source && current" class="layout">
      <div class="overview">
        <div class="heading">
          <h1>{{ source.name }}</h1>
          <span class="category">{{ source.category.trim() || '未分类' }}</span>
        </div>
        <p v-if="source.description" class="description">{{ source.description }}</p>
        <div class="actions">
          <a class="pill" :href="downloadUrl(source.id, current.id)" download>
            <Download :size="19" aria-hidden="true" />下载源文件
          </a>
          <span>.aiisource · {{ fileSize(current.size) }}</span>
        </div>

        <dl class="metadata">
          <div><dt>当前版本</dt><dd>{{ current.version || '未标注' }}</dd></div>
          <div><dt>作者</dt><dd>{{ current.author || '未署名' }}</dd></div>
          <div><dt>上传日期</dt><dd><time :datetime="current.createdAt">{{ current.createdAt.slice(0, 10) }}</time></dd></div>
          <div v-if="source.name !== current.name"><dt>包内名称</dt><dd>{{ current.name }}</dd></div>
          <div><dt>脚本 ID</dt><dd>{{ current.spiderId || '无脚本' }}</dd></div>
          <div>
            <dt>访问域名</dt>
            <dd class="hosts">
              <span v-for="host in current.hosts" :key="host">{{ host }}</span>
              <template v-if="!current.hosts.length">未识别到域名</template>
            </dd>
          </div>
          <div><dt>SHA-256</dt><dd><code>{{ current.sha256 }}</code></dd></div>
        </dl>
        <div class="trust">
          <ShieldAlert :size="20" aria-hidden="true" />
          <p>只安装你信任的源。作者由打包者填写，校验值仅用于核对文件完整性。脚本可能访问列表以外的域名。</p>
        </div>
      </div>

      <aside class="import" aria-label="导入内容源">
        <section v-if="qrUrl" class="scan online">
          <h2><ScanLine :size="21" aria-hidden="true" />在线扫码导入</h2>
          <img :src="qrUrl" :alt="`${source.name} 在线导入二维码`" width="260" height="260" @error="showAddress = true">
          <div class="qr-actions">
            <a :href="qrUrl" :download="`${source.name}.png`"><Download :size="16" aria-hidden="true"/>保存二维码</a>
            <button type="button" aria-live="polite" @click="copySite"><Check v-if="copyLabel === '已复制地址'" :size="16" aria-hidden="true"/><Copy v-else :size="16" aria-hidden="true"/>{{ copyLabel }}</button>
          </div>
          <p v-if="showAddress" class="manual" role="status">请复制下方地址，在「内容源」中通过地址添加。<code>{{ source.siteUrl }}</code></p>
          <p>在「我的 → 设置 → 内容源」点「扫码（含相册）」。扫描上方二维码或从相册选取图片，核对地址后联网添加。</p>
        </section>
        <section v-else-if="current.size <= fountainLimit" class="scan">
          <h2><ScanLine :size="21" aria-hidden="true" />动态扫码导入</h2>
          <FountainCode
            :key="current.id" :url="downloadUrl(source.id, current.id)"
            :size="current.size" :name="source.name"
          />
          <p>在「我的 → 设置 → 内容源」点「扫码（含相册）」。持续对准动态码，或从相册选择原始 GIF。核对预览后确认安装。</p>
        </section>
        <section class="instructions">
          <h2><FileDown :size="21" aria-hidden="true"/>从文件导入</h2>
          <p v-if="!qrUrl && current.size > fountainLimit">此文件超过动态码的 {{ fileSize(fountainLimit) }} 上限，请下载后导入。</p>
          <p>在手机上打开「我的 → 设置 → 内容源」，点「导入源文件」，选择下载的 .aiisource 文件。核对名称、作者和域名后确认安装，应用会重启并切换到新源。</p>
          <NuxtLink to="/guide">查看导入指南</NuxtLink>
        </section>
      </aside>

      <section class="history" aria-labelledby="versions-title">
        <h2 id="versions-title">版本历史</h2>
        <ul>
          <li v-for="version in history" :key="version.id">
            <div>
              <div class="version">
                <strong>{{ version.version || '未标注版本' }}</strong>
                <span v-if="version.id === current.id">当前版本</span>
              </div>
              <div class="facts">
                <time :datetime="version.createdAt">{{ version.createdAt.slice(0, 10) }}</time>
                <span>{{ fileSize(version.size) }}</span>
                <span>{{ version.author || '未署名' }}</span>
              </div>
            </div>
            <a :href="downloadUrl(source.id, version.id)" download :aria-label="`下载 ${version.version || version.createdAt.slice(0, 10)} 源文件`">
              <Download :size="16" aria-hidden="true" />下载
            </a>
          </li>
        </ul>
      </section>
    </article>
  </div>
</template>

<style scoped>
.detail {
  padding: clamp(30px, 4vw, 56px) 0 96px;
  overflow-wrap: anywhere;
  font-variant-numeric: tabular-nums;
}
.detail :is(h1, h2, p, ul, dl, dd) { margin: 0; }
.detail :is(a, button):focus-visible { outline: 2px solid var(--gold); outline-offset: 4px; }
.detail a { text-decoration: none; }
.back, .heading, .actions, .version, .facts, .history a, .hosts, .import h2 { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.back, .history a { color: var(--muted); font-size: 14px; width: fit-content; }
.back:hover, .history a:hover, .instructions a, .message button, .message svg, .trust svg, .import h2 svg { color: var(--gold); }
.layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(376px, 35vw, 416px);
  grid-template-rows: auto 1fr;
  gap: 40px clamp(32px, 6vw, 80px);
  margin-top: 32px;
}
.heading { gap: 12px 18px; }
h1 { font-size: clamp(34px, 4vw, 48px); line-height: 1.25; font-weight: 700; letter-spacing: -.04em; }
h2 { font-size: 20px; line-height: 1.45; font-weight: 600; }
.category, .hosts span { background: #ffffff0d; border-radius: 6px; padding: 3px 9px; color: #c8cfd9; font-size: 13px; }
.overview .description { margin-top: 16px; white-space: pre-line; font-size: 16px; color: var(--muted); line-height: 1.8; }
.actions { gap: 12px 18px; margin: 28px 0 32px; color: var(--muted); font-size: 14px; }
.actions .pill { font-size: 16px; }
.metadata { border-top: 1px solid var(--line); padding: 24px 0; display: grid; gap: 14px; font-size: 14px; line-height: 1.65; }
.metadata > div { display: grid; grid-template-columns: 92px minmax(0, 1fr); gap: 12px; }
.metadata dt, .facts, .message p { color: var(--muted); }
.metadata code { font-size: 13px; user-select: all; color: #c8cfd9; }
.trust { display: flex; align-items: flex-start; gap: 12px; border-top: 1px solid var(--line); padding-top: 20px; color: var(--muted); font-size: 14px; line-height: 1.8; }
.trust svg { flex: none; margin-top: 2px; }
.import { grid-area: 1 / 2 / 3; min-width: 0; align-self: start; border-left: 1px solid var(--line); padding-left: clamp(28px, 3.6vw, 48px); }
.scan, .instructions { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; min-width: 0; color: var(--muted); font-size: 14px; line-height: 1.8; }
.import h2 { color: white; font-size: 19px; }
.online img { width: min(100%, 260px); justify-self: center; border-radius: 10px; image-rendering: pixelated; }
.qr-actions, .qr-actions :is(a, button) { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 6px; }
.qr-actions :is(a, button) { padding: 0 10px; min-height: 44px; border-radius: 9px; color: var(--gold); cursor: pointer; }
.qr-actions :is(a, button):hover { background: #ffffff0d; }
.manual code { display: block; color: #fff; user-select: all; }
.scan + .instructions { margin-top: 22px; border-top: 1px solid var(--line); padding-top: 22px; }
.instructions a { justify-self: start; }
.instructions a:hover { text-decoration: underline; }
.history ul { padding: 0; list-style: none; margin-top: 8px; }
.history li { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 18px 0; border-bottom: 1px solid var(--line); }
.version strong { font-weight: 600; }
.version span { background: #ffca4517; border-radius: 6px; padding: 3px 8px; font-size: 12px; color: var(--gold); }
.facts { font-size: 13px; gap: 4px 16px; margin-top: 6px; }
.history a { flex: none; padding: 10px 0 10px 10px; }
.message { display: grid; justify-items: center; gap: 18px; text-align: center; padding: 96px 0; }
.message button { cursor: pointer; }
@media (max-width: 860px) {
  .layout { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto; gap: 32px; }
  .import { grid-area: auto; border-left: none; border-block: 1px solid var(--line); padding: 26px 0; }
}
@media (max-width: 540px) {
  .detail { padding-bottom: 60px; }
  .layout { margin-top: 24px; }
  .metadata > div { grid-template-columns: 72px minmax(0, 1fr); }
  .actions { margin: 22px 0 26px; }
  .actions .pill { padding: 0 18px; }
}
</style>
