<script setup lang="ts">
import { Check, Copy, Download, ScanLine } from 'lucide-vue-next'
import type { SourceItem, SourceVersion } from '#shared/types'
import { fountainLimit } from '~/utils/fountain'

const props = defineProps<{ source: SourceItem, version: SourceVersion, siteUrl: string }>()
const online = computed(() => props.version.size > fountainLimit)
const path = computed(() => `/api/sources/${encodeURIComponent(props.source.id)}`)
const copied = ref(false)
const manual = ref(false)
const failed = ref(false)
async function copySite() {
  try {
    await navigator.clipboard.writeText(props.siteUrl)
    copied.value = true
  } catch { manual.value = true }
}
</script>

<template>
  <section class="scan">
    <h2><ScanLine :size="21" aria-hidden="true" />{{ online ? '在线扫码导入' : '动态扫码导入' }}</h2>
    <template v-if="online">
      <img v-if="!failed" :src="`${path}/qr.png`" :alt="`${source.name} 在线导入二维码`" width="260" height="260" @error="failed = true">
      <div class="qr-actions">
        <a v-if="!failed" :href="`${path}/qr.png`" :download="`${source.name}.png`"><Download :size="16" aria-hidden="true"/>保存二维码</a>
        <button type="button" aria-live="polite" @click="copySite"><component :is="copied ? Check : Copy" :size="16" aria-hidden="true"/>{{ copied ? '已复制地址' : '复制源地址' }}</button>
      </div>
      <p v-if="manual || failed" role="status">请复制下方地址，在「内容源」中通过地址添加。<code>{{ siteUrl }}</code></p>
      <p v-if="!failed">在「我的 → 设置 → 内容源」点「扫码（含相册）」。扫描上方二维码或从相册选取图片，核对地址后联网添加。</p>
    </template>
    <template v-else>
      <LazyFountainCode :url="`${path}/download/${encodeURIComponent(version.id)}`" :size="version.size" :name="source.name" />
      <p>在「我的 → 设置 → 内容源」点「扫码（含相册）」。持续对准动态码，或从相册选择原始 GIF。核对预览后确认安装。</p>
    </template>
  </section>
</template>

<style scoped>
.scan { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; min-width: 0; color: var(--muted); font-size: 14px; line-height: 1.8; }
h2 { display: flex; align-items: center; gap: 8px; color: white; font-size: 19px; line-height: 1.45; font-weight: 600; }
h2 svg { color: var(--gold); }
img { width: min(100%, 260px); justify-self: center; border-radius: 10px; image-rendering: pixelated; }
.qr-actions, .qr-actions :is(a, button) { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 6px; }
.qr-actions :is(a, button) { padding: 0 10px; min-height: 44px; border-radius: 9px; color: var(--gold); }
.qr-actions :is(a, button):hover { background: #ffffff0d; }
code { display: block; color: #fff; user-select: all; }
</style>
