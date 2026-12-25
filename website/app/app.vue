<script setup lang="ts">
import { ArrowUpRight, Menu, X } from 'lucide-vue-next'

const route = useRoute()
const opened = ref(false)
const toggle = ref<HTMLButtonElement>()
const links = [{ to: '/', text: '首页' }, { to: '/library', text: '资源库' }, { to: '/guide', text: '使用指南' }, { to: '/download', text: '下载中心' }]
const repo = 'https://github.com/zhaoruizhe81/AIIvideo'
watch(() => route.fullPath, () => { opened.value = false })
function collapse() {
  if (!opened.value) return
  opened.value = false
  toggle.value?.focus()
}
</script>

<template>
  <div class="site-shell" :class="{ home: route.path === '/' }" @keydown.esc="collapse">
    <a class="sr-only focus:not-sr-only" href="#main">跳到正文</a>
    <header :class="{ opened }">
      <div class="frame top">
        <NuxtLink class="wordmark" to="/" @click="opened=false"><img src="/icon.svg" alt="" width="34" height="30">AIIvideo</NuxtLink>
        <nav id="primary" aria-label="主导航" @click="opened=false">
          <NuxtLink v-for="link in links" :key="link.to" :to="link.to" :class="{ active: route.path === link.to || (link.to === '/library' && route.path.startsWith('/library/')) }">{{ link.text }}</NuxtLink>
        </nav>
        <a class="repo" :href="repo" target="_blank" rel="noopener">
          <svg aria-hidden="true" width="18" height="18" viewBox="0 0 16 16" fill="currentColor"><path d="M8 0a8 8 0 0 0-2.53 15.59c.4.07.55-.17.55-.38v-1.49c-2.23.48-2.7-.94-2.7-.94-.36-.92-.89-1.17-.89-1.17-.72-.5.06-.49.06-.49.8.06 1.23.83 1.23.83.71 1.22 1.87.87 2.33.67.07-.52.28-.87.51-1.07-1.78-.2-3.65-.89-3.65-3.96 0-.88.31-1.59.83-2.15-.08-.21-.36-1.02.08-2.12 0 0 .67-.21 2.2.82a7.7 7.7 0 0 1 4 0c1.53-1.03 2.2-.82 2.2-.82.44 1.1.16 1.91.08 2.12.52.56.83 1.27.83 2.15 0 3.08-1.88 3.75-3.66 3.95.29.25.54.74.54 1.5v2.17c0 .21.15.46.55.38A8 8 0 0 0 8 0Z"/></svg>
          GitHub <ArrowUpRight :size="14" aria-hidden="true"/>
        </a>
        <button ref="toggle" aria-controls="primary" :aria-expanded="opened" :aria-label="opened ? '关闭导航' : '展开导航'" @click="opened=!opened"><X v-if="opened"/><Menu v-else/></button>
      </div>
    </header>
    <main id="main" @click="opened=false"><NuxtPage /></main>
    <footer class="frame">
      <NuxtLink class="wordmark" to="/"><img src="/icon.svg" alt="" width="28" height="24">AIIvideo</NuxtLink>
      <p>开源 Android 播放器，应用不内置片源。</p>
      <a :href="`${repo}/blob/main/LICENSE`">GPL-3.0</a>
      <a :href="`${repo}/issues`">反馈问题</a>
      <NuxtLink to="/admin">资源管理</NuxtLink>
    </footer>
  </div>
</template>

<style scoped>
.site-shell { min-height: 100svh; display: flex; flex-direction: column; }
main { flex: 1; min-width: 0; }
header { position: relative; z-index: 10; border-bottom: 1px solid var(--line); }
.home header { position: absolute; inset: 0 0 auto; border: 0; }
.top, nav, .repo, footer, .wordmark { display: flex; align-items: center; }
.top { height: 88px; justify-content: space-between; }
.wordmark { gap: 8px; font: 700 26px/1 'Helvetica Neue',Arial,sans-serif; letter-spacing: -1.1px; color: white; }
nav { gap: clamp(26px,3.5vw,58px); }
nav a, .repo { position: relative; font-size: 15px; color: #f1f4fa; font-weight: 500; line-height: 44px; transition: color .16s; }
nav a.active::after { content: ''; position: absolute; bottom: 0; left: 50%; transform: translateX(-50%); width: 18px; height: 3px; border-radius: 3px; background: var(--gold); }
nav a.active, nav a:hover, .repo:hover, footer a:hover { color: var(--gold); }
.repo { gap: 8px; font: 600 14px/38px 'Helvetica Neue',Arial,sans-serif; padding-inline: 16px; border-radius: 24px; border: 1px solid #ffffff45; background: #ffffff08; }
.repo:hover { border-color: currentColor; }
.top button { display: none; }
footer { flex-wrap: wrap; gap: 24px; padding-block: 36px 44px; border-top: 1px solid var(--line); font-size: 14px; color: var(--muted); }
footer .wordmark { font-size: 20px; }
footer p { margin-right: auto; }
@media(max-width: 760px) {
  .top { height: 66px; }
  .wordmark { font-size: 22px; }
  .wordmark img { width: 29px; }
  .repo { margin-left: auto; font-size: 14px; border: none; padding: 0; background: none; gap: 6px; line-height: 44px; }
  nav a.active::after { display: none; }
  .top button { display: grid; place-items: center; width: 44px; height: 44px; margin: 0 -8px 0 10px; }
  nav { display: none; position: absolute; inset: 100% 0 auto; background: #0a0d12; padding: 8px 20px 22px; border-bottom: 1px solid var(--line); }
  .opened { background: #0a0d12; }
  .opened nav { display: grid; gap: 4px; }
  footer { gap: 14px 22px; }
  footer p { flex-basis: 100%; }
}
</style>
