<script setup lang="ts">
import { ArrowUpRight, BookOpen, Check, Copy, Download, ShieldAlert } from 'lucide-vue-next'
import fallback from '#shared/release.json'

useSeoMeta({ title: '下载安卓版 · AIIvideo', description: '下载 AIIvideo 安卓安装包，查看系统要求、更新日志和 SHA-256 校验值。' })
const { data } = await useFetch('/api/release')
const release = computed(() => data.value ?? { version: fallback.versionName, size: fallback.size, notes: fallback.notes, url: fallback.urls[0]!, sha256: fallback.sha256 })
const copyLabel = ref('复制校验值')
async function copy() {
  try { await navigator.clipboard.writeText(release.value.sha256); copyLabel.value = '已复制' }
  catch { copyLabel.value = '请手动选择并复制校验值' }
}
</script>

<template>
  <div class="frame download-page">
    <div class="intro">
      <div>
        <h1 class="headline">下载 AIIvideo</h1>
        <p class="lead">v{{ release.version }} · Android 8.0 及以上 · arm64-v8a</p>
        <div class="actions">
          <a class="pill" :href="release.url"><Download :size="19" aria-hidden="true"/>下载 APK <span>{{ (release.size / 1048576).toFixed(1) }} MiB</span></a>
          <NuxtLink to="/guide"><BookOpen :size="18" aria-hidden="true"/>使用指南</NuxtLink>
        </div>
        <p class="caution"><ShieldAlert :size="19" aria-hidden="true"/><span><strong>从 2.x 升级？</strong> 3.0 起更换了签名。请先另存源地址、备份片单和进度，再卸载旧版。卸载会清除本机数据。</span></p>
      </div>
      <div class="player"><img src="/cinema/landscape.jpg" width="1600" height="720" alt="AIIvideo 横屏播放界面，底部可拖动进度和调整倍速"></div>
    </div>
    <section>
      <div>
        <h2>更新日志 <span>v{{ release.version }}</span></h2>
        <a class="text-link" href="https://github.com/zhaoruizhe81/AIIvideo/releases">查看所有版本 <ArrowUpRight :size="17" aria-hidden="true"/></a>
      </div>
      <p class="notes">{{ release.notes }}</p>
    </section>
    <section>
      <div>
        <h2>安装包校验</h2>
        <button type="button" class="text-link" @click="copy" aria-live="polite"><Check v-if="copyLabel==='已复制'" :size="16" aria-hidden="true"/><Copy v-else :size="16" aria-hidden="true"/>{{ copyLabel }}</button>
      </div>
      <p>核对下载文件的 SHA-256。若与下方校验值不同，请重新下载。<code>{{ release.sha256 }}</code></p>
    </section>
  </div>
</template>

<style scoped>
.download-page { padding-bottom: 48px; }
.intro { display: grid; grid-template-columns: 44% 51%; align-items: center; justify-content: space-between; padding-block: clamp(68px, 8vw, 114px); }
.player { position: relative; isolation: isolate; transform: perspective(1250px) rotateY(-10deg) rotateZ(-5deg); }
.player::before { content: ''; position: absolute; inset: 0 5%; z-index: -1; background: url('/cinema/landscape.jpg') center / cover; filter: blur(60px); opacity: .45; }
.player img { width: 100%; height: auto; border: 7px solid #060708; border-radius: 7% / 15%; box-shadow: 0 0 0 1px #888784, 0 0 0 3px #343639, 0 5px 0 3px #16191d, 0 24px 34px #000a; }
.lead { margin: 14px 0 30px; }
.actions, .actions a { display: flex; align-items: center; }
.actions { flex-wrap: wrap; gap: 10px 26px; }
.actions a + a { min-height: 44px; gap: 8px; }
.actions a + a:hover, .caution svg { color: var(--gold); }
.pill span { padding-left: 12px; border-left: 1px solid #19150645; font-size: 14px; font-weight: 500; }
.caution { display: flex; gap: 10px; max-width: 440px; margin-top: 32px; color: var(--muted); font-size: 14px; line-height: 1.8; }
.caution svg { flex: none; margin-top: 3px; }
.caution strong { color: white; font-weight: 550; }
section { display: grid; grid-template-columns: 32% minmax(0, 1fr); gap: 24px; padding-block: 40px; border-top: 1px solid var(--line); }
h2 { font-size: clamp(22px, 2vw, 28px); font-weight: 620; }
h2 span { margin-left: 6px; color: var(--muted); font-size: .75em; font-weight: 450; }
section p { color: #c6cbd2; max-width: 44em; line-height: 1.85; overflow-wrap: anywhere; }
.notes { white-space: pre-line; }
code { display: block; margin-top: 10px; color: white; font-size: 14px; user-select: all; }
@media (max-width: 860px) {
  .intro { grid-template-columns: 100%; gap: 48px; padding-block: 50px 62px; }
  .player { width: min(94%, 530px); justify-self: center; }
  .player img { border-width: 4px; }
  .actions { gap: 6px 18px; }
  .actions .pill { padding-inline: 18px; }
  .caution { margin-top: 20px; max-width: none; }
  section { grid-template-columns: 100%; padding-block: 24px; gap: 12px; }
  section > div { display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: 2px 12px; }
  .text-link { font-size: 14px; }
}
</style>
