<script setup lang="ts">
import { ArrowRight, ChevronRight, FolderOpen, History, Layers, LayoutGrid, ScanLine } from 'lucide-vue-next'
import release from '#shared/release.json'

const { data } = useFetch('/api/release', { server: false, lazy: true })
const features = [
  { icon: ScanLine, title: '自由导入', copy: '扫码、链接或本地文件' },
  { icon: Layers, title: '多源切换', copy: '不同来源，独立片单' },
  { icon: History, title: '断点续播', copy: '记住每一集的进度' },
  { icon: FolderOpen, title: '本机保存', copy: '无需账号，可导出备份' },
]
const views = [
  { screen: 'featured', title: '发现想看的内容', copy: '导入内容源后，在首页浏览推荐和分类，或直接搜索片名。', alt: '浅色主题下的首页推荐、分类和继续观看入口' },
  { screen: 'episodes', title: '从任意一集开始', copy: '在详情页选择集数。想留到周末再看，点星标就能加入收藏。', alt: '影片详情页的收藏按钮与选集列表' },
  { screen: 'history', title: '接着上次的进度看', copy: '打开「我的」，从观看历史回到上次停下的那一集。换个内容源，片单和进度也会跟着切换。', alt: '深色主题下的本机媒体库与观看历史' },
  { screen: 'import', title: '管理自己的内容源', copy: 'AIIvideo 不内置片源。打开「设置」里的「内容源」，可以扫码、粘贴地址或导入源文件。', alt: '内容源管理页的导入和切换选项' },
]
const selected = ref(views[0]!)
</script>

<template>
  <div>
    <TrailerPlayer class="hero">
      <div class="cover">
        <img class="scene" src="/cinema/dawn.webp" width="2400" height="1350" alt="" fetchpriority="high">
        <div class="frame copy">
          <h1>把影院装进口袋</h1>
          <p>AIIvideo 是一款开源的 Android 视频播放器。<br>片源自己选，片单和进度留在本机。</p>
          <div class="actions">
            <NuxtLink class="pill" to="/download">
              <svg aria-hidden="true" width="24" height="24" viewBox="0 0 24 24" fill="currentColor">
                <path fill-rule="evenodd" d="M1 18a11 11 0 0 1 5.42-8.87L4.53 5.85a.55.55 0 1 1 .95-.55l1.92 3.33a11.6 11.6 0 0 1 9.2 0l1.92-3.33a.55.55 0 1 1 .95.55l-1.89 3.28A11 11 0 0 1 23 18H1Zm6.2-3.4a1 1 0 1 0 0-2 1 1 0 0 0 0 2Zm9.6 0a1 1 0 1 0 0-2 1 1 0 0 0 0 2Z"/>
              </svg>下载安卓版
            </NuxtLink>
            <NuxtLink class="pill secondary" to="/library"><LayoutGrid :size="19" aria-hidden="true"/>浏览资源库</NuxtLink>
          </div>
          <small>v{{ data?.version || release.versionName }} <span>·</span> Android 8.0+ <span>·</span> arm64-v8a</small>
        </div>
      </div>
    </TrailerPlayer>

    <ul class="frame features" aria-label="主要功能">
      <li v-for="item in features" :key="item.title">
        <component :is="item.icon" :size="34" :stroke-width="1.6" aria-hidden="true"/>
        <div><strong>{{ item.title }}</strong><p>{{ item.copy }}</p></div>
      </li>
    </ul>

    <section class="frame tour" aria-labelledby="tour-heading">
      <h2 id="tour-heading">从选片到续播</h2>
      <div class="options">
        <div v-for="view in views" :key="view.screen" class="option">
          <button :aria-pressed="selected.screen === view.screen" aria-controls="screenshot" @click="selected = view">
            {{ view.title }} <ChevronRight :size="19" aria-hidden="true"/>
          </button>
          <p v-show="selected.screen === view.screen">{{ view.copy }}</p>
        </div>
      </div>
      <div id="screenshot" aria-live="polite">
        <Transition name="change"><DeviceFrame :key="selected.screen" :screen="selected.screen" :alt="selected.alt" /></Transition>
      </div>
      <NuxtLink class="text-link" to="/guide">查看导入指南 <ArrowRight :size="18" aria-hidden="true"/></NuxtLink>
    </section>
  </div>
</template>

<style scoped>
.hero { height: clamp(610px, max(81svh, 44vw), 920px); }
.cover { position: relative; isolation: isolate; display: grid; align-items: center; height: 100%; background: #0c1526; }
.scene, .cover::after { position: absolute; inset: 0; width: 100%; height: 100%; z-index: -1; }
.scene { object-fit: cover; object-position: 70% 49%; }
.cover::after { content: ''; background: linear-gradient(0deg, var(--ink), transparent 27%, transparent 78%, #04091491), linear-gradient(90deg, #050b18ed, #070f20b5 29%, transparent 64%); }
.copy { padding-top: 10px; }
h1 { font-size: clamp(48px, 5.55vw, 92px); letter-spacing: -.04em; font-weight: 750; line-height: 1.2; color: white; margin-left: -.04em; }
.copy p { font-size: clamp(17px, 1.35vw, 21px); line-height: 1.85; color: #edf0f6; margin: 22px 0 32px; }
.actions { display: flex; gap: 16px; }
.pill { min-height: 54px; padding-inline: 27px; font-size: 17px; }
.secondary { border: 1px solid #ffffff63; background: #ffffff0e; backdrop-filter: blur(12px); color: white; }
.secondary:hover { background: #ffffff26; }
small { display: block; color: #c2c8d4; font-size: 14px; margin-top: 17px; }
small span { margin-inline: 6px; }
.features { display: grid; grid-template-columns: repeat(4, 1fr); padding-block: clamp(36px, 4.4vw, 78px); border-bottom: 1px solid var(--line); }
li { display: flex; align-items: center; gap: clamp(14px, 1.4vw, 24px); justify-content: center; }
li + li { border-left: 1px solid var(--line); }
li svg { color: var(--gold); }
li strong { font-size: 18px; font-weight: 600; }
li p { color: var(--muted); font-size: 14px; margin-top: 4px; }
.tour { display: grid; grid-template-columns: 43% 51%; justify-content: space-between; align-content: center; padding: 88px 4%; }
h2 { align-self: end; font-size: clamp(32px, 3.2vw, 52px); letter-spacing: -.04em; font-weight: 650; }
.options { margin: 28px 0; }
.option { border-bottom: 1px solid var(--line); }
.option button { display: flex; align-items: center; justify-content: space-between; width: 100%; min-height: 66px; font-size: 19px; font-weight: 550; }
.option button:hover, button[aria-pressed=true] { color: var(--gold); }
.option p { padding: 0 1em 20px 0; line-height: 1.85; color: var(--muted); text-wrap: pretty; }
#screenshot { grid-area: 1 / 2 / 4; display: grid; place-items: center; background: radial-gradient(ellipse closest-side, #40455c 0%, transparent 100%); }
.device { grid-area: 1/1; width: min(29vw, 294px); }
.change-enter-active, .change-leave-active { transition: opacity .25s; }
.change-enter-from, .change-leave-to { opacity: 0; }
.text-link { place-self: start; }
@media (max-width: 1000px) {
  .cover::after { background: linear-gradient(0deg, var(--ink), transparent 27%, transparent 78%, #04091491), linear-gradient(90deg, #050b18ed, #070f20b5 38%, transparent 68%); }
  .features { grid-template-columns: repeat(2, 1fr); row-gap: 32px; }
  li:nth-child(odd) { border: 0; }
  li { justify-content: flex-start; padding-left: 12%; }
  .tour { padding-inline: 0; }
}
@media (max-width: 720px) {
  .hero { height: clamp(650px, 91svh, 840px); }
  .cover { align-items: start; }
  .scene { inset: auto 0 0; height: 70%; object-position: 76% center; mask-image: linear-gradient(transparent, black 28%); }
  .cover::after { background: linear-gradient(0deg, var(--ink), transparent 23%); }
  .copy { position: relative; padding-top: clamp(88px, 14svh, 132px); }
  .copy::before { content: ''; position: absolute; inset: 0 -20px -55px; z-index: -1; background: linear-gradient(transparent 55%, #07132699 calc(100% - 55px), transparent); }
  h1 { font-size: clamp(35px, 10.6vw, 58px); }
  .copy p { margin: 14px 0 23px; font-size: clamp(13px, 3.85vw, 17px); }
  .actions { gap: 10px; }
  .pill { min-height: 46px; padding-inline: clamp(12px, 4.6vw, 22px); font-size: clamp(14px, 3.8vw, 16px); gap: 7px; }
  small { font-size: 12px; margin-top: 13px; color: #e2e6ee; }
  .features { gap: 26px 12px; }
  li { padding: 0; gap: 12px; }
  li + li { border: 0; }
  li strong { font-size: 16px; }
  li svg { width: 26px; }
  li p { font-size: 12px; }
  .tour { display: flex; flex-direction: column; align-items: center; padding-block: 50px; }
  .options { display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; margin: 22px 0; width: 100%; }
  .option { display: contents; }
  .option button { min-height: 44px; font-size: 14px; justify-content: center; border-radius: 8px; background: #ffffff09; }
  .option button[aria-pressed=true] { background: #ffca4519; }
  .option button svg { display: none; }
  .option p { order: 1; grid-column: 1/-1; min-height: 5.5em; font-size: 14px; padding: 8px 0 0; }
  #screenshot { width: 100%; }
  .device { width: min(62vw, 258px); }
  .text-link { align-self: center; margin-top: 28px; }
}
@media (max-width: 399px) { li { display: block; } li svg { margin-bottom: 8px; } }
@media (max-width: 720px) and (max-height: 640px) {
  .hero { height: max(560px, 100svh); }
  .scene { height: 62%; }
  h1 { font-size: min(10.6vw, 44px); }
  .copy p { font-size: clamp(13px, 3.85vw, 15px); margin: 10px 0 16px; }
}
</style>
