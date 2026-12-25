<script setup lang="ts">
import { ArrowUpRight, BookOpen, CalendarDays, Check, Copy, Download, PackageOpen, ScanLine, Search, UserRound, X } from 'lucide-vue-next'
import type { SourceItem } from '#shared/types'
import { defaultArtwork } from '#shared/cover'
import { fountainLimit } from '~/utils/fountain'

useSeoMeta({ title: '资源库', description: '浏览 AIIvideo 内容源，复制源市场地址，或下载、扫码导入单个源。' })

const route = useRoute()
const router = useRouter()
const [sources, market] = await Promise.all([
  useFetch<SourceItem[]>('/api/sources'),
  useFetch<{ url: string }>('/api/market-url'),
])
const { data, status, refresh } = sources
const entries = computed(() => {
  // 按完整目录分配封面，筛选、清除搜索时同一资源保持原图。
  const seen = { rail: 0, forest: 0, dawn: 0 }
  return (data.value ?? []).flatMap(source => {
    const current = source.versions.find(v => v.id === source.publishedVersionId)
    if (!current) return []
    const category = source.category.trim() || '未分类'
    const cover = defaultArtwork(category)
    const alternate = !source.coverUrl && seen[cover]++ % 2 === 1
    const id = encodeURIComponent(source.id)
    return [{ source, current, category, cover: alternate && cover !== 'rail' ? 'valley' : cover, dusk: alternate && cover === 'rail', id }]
  })
})
const categories = computed(() => ['', ...new Set(entries.value.map(item => item.category))])
const category = computed(() => typeof route.query.category === 'string' ? route.query.category : '')
const keyword = computed({
  get: () => typeof route.query.q === 'string' ? route.query.q : '',
  set: (q: string) => { void router.replace({ query: { ...route.query, q: q || undefined } }) },
})
const results = computed(() => {
  const term = keyword.value.trim().toLowerCase()
  return entries.value.filter(item => {
    if (category.value && category.value !== item.category) return false
    const { source, current } = item
    return !term || [source.name, source.description, item.category, current.name, current.author, current.spiderId, ...current.hosts]
      .some(text => text.toLowerCase().includes(term))
  })
})
const marketUrl = computed(() => {
  try {
    const url = new URL(market.data.value?.url || '')
    return url.protocol === 'https:' ? url.href : ''
  } catch { return '' }
})
const address = ref<HTMLInputElement>()
const copyState = ref<'idle' | 'copied' | 'manual'>('idle')
let resetCopy: ReturnType<typeof setTimeout> | undefined
onUnmounted(() => clearTimeout(resetCopy))

async function copyMarket() {
  clearTimeout(resetCopy)
  try {
    await navigator.clipboard.writeText(marketUrl.value)
    copyState.value = 'copied'
    resetCopy = setTimeout(() => { copyState.value = 'idle' }, 2400)
  } catch {
    address.value?.focus()
    address.value?.select()
    copyState.value = 'manual'
  }
}

const dialog = ref<HTMLDialogElement>()
const selected = shallowRef<(typeof entries.value)[number]>()
const siteUrl = computed(() => marketUrl.value && selected.value
  ? new URL(`/api/market/${selected.value.id}/site.json`, marketUrl.value).href : '')
function scan(entry: (typeof entries.value)[number]) {
  selected.value = entry
  dialog.value?.showModal()
}
const search = ref<HTMLInputElement>()
function focusSearch(event: KeyboardEvent) {
  if (event.key !== '/' || event.metaKey || event.altKey || event.ctrlKey || dialog.value?.open || !search.value) return
  if (event.target instanceof HTMLElement && event.target.matches('input,textarea,[contenteditable]')) return
  event.preventDefault()
  search.value.focus()
}
onMounted(() => window.addEventListener('keydown', focusSearch))
onUnmounted(() => window.removeEventListener('keydown', focusSearch))
</script>

<template>
  <div class="frame library">
    <div class="heading">
      <h1 class="headline">资源库</h1>
      <NuxtLink to="/guide"><BookOpen :size="18" aria-hidden="true" />导入指南</NuxtLink>
    </div>
    <div v-if="entries.length" class="toolbar">
      <nav aria-label="按分类筛选">
        <NuxtLink v-for="item in categories" :key="item" replace
          :to="{ path: '/library', query: { q: keyword || undefined, category: item || undefined } }"
          :aria-current="category === item ? 'true' : undefined">
          {{ item || '全部' }}<span v-if="!item">{{ entries.length }}</span>
        </NuxtLink>
      </nav>
      <form class="search" role="search" action="/library" @submit.prevent>
        <Search :size="18" aria-hidden="true" />
        <input v-if="category" type="hidden" name="category" :value="category">
        <input ref="search" v-model="keyword" type="search" name="q" aria-label="搜索内容源" aria-keyshortcuts="/" placeholder="搜索名称、作者或域名" @keydown.esc="keyword = ''">
        <button v-if="keyword" type="button" aria-label="清除搜索" @click="keyword = ''; search?.focus()"><X :size="17" /></button>
        <kbd v-else aria-hidden="true">/</kbd>
      </form>
    </div>
    <p class="sr-only" role="status">找到 {{ results.length }} 个内容源</p>
    <div class="shelf" :class="{ featured: results.length <= 1 }">
      <div v-if="status === 'error'" class="empty" role="alert">
        <h2>资源库加载失败</h2>
        <p>请检查网络连接，或稍后再试。</p>
        <button type="button" @click="refresh()">重新加载</button>
      </div>
      <p v-else-if="status === 'pending'" class="empty" role="status">正在加载内容源…</p>
      <div v-else-if="!entries.length" class="empty">
        <PackageOpen :size="48" :stroke-width="1.35" aria-hidden="true" />
        <h2>还没有发布的内容源</h2>
        <p>已有 .aiisource 文件？可在手机上直接导入。</p>
        <NuxtLink to="/guide">查看导入指南</NuxtLink>
        <NuxtLink class="publish" to="/admin">管理员发布内容源</NuxtLink>
      </div>
      <div v-else-if="!results.length" class="empty">
        <Search :size="32" aria-hidden="true" />
        <h2>没有匹配的内容源</h2>
        <NuxtLink to="/library" replace>清除搜索与分类</NuxtLink>
      </div>
      <TransitionGroup name="filter">
        <article v-for="(item, index) in results" :key="item.id" class="card entry" :style="{ '--i': Math.min(index, 6) }">
          <NuxtLink class="cover" :to="{ path: `/library/${item.id}`, query: { q: keyword || undefined, category: category || undefined } }" :aria-label="`查看${item.source.name}详情`">
            <img :src="item.source.coverUrl || `/cinema/${item.cover}.webp`" :class="{ dusk: item.dusk }" :loading="index < 3 ? 'eager' : 'lazy'" alt="">
            <span v-if="!item.source.coverUrl && item.cover === 'rail'" class="meteor" aria-hidden="true" />
            <span class="badge">{{ item.category }}</span>
            <span class="arrow"><ArrowUpRight :size="20" aria-hidden="true"/></span>
            <div class="title"><h2>{{ item.source.name }}</h2><span v-if="item.current.version">{{ /^\d/.test(item.current.version) ? 'v' : '' }}{{ item.current.version }}</span></div>
          </NuxtLink>
          <div class="body">
            <div class="meta">
              <span><UserRound :size="15" aria-hidden="true"/>{{ item.current.author || '未署名' }}</span>
              <time :datetime="item.current.createdAt"><CalendarDays :size="15" aria-hidden="true"/>{{ item.current.createdAt.slice(0,10) }}</time>
            </div>
            <p class="description">{{ item.source.description || item.current.hosts.join('、') }}</p>
            <div class="actions">
              <a class="pill" :href="`/api/sources/${item.id}/download/${encodeURIComponent(item.current.id)}`" download :aria-label="`下载${item.source.name}源文件`">
                <Download :size="18" aria-hidden="true"/>下载源文件
              </a>
              <button v-if="marketUrl || item.current.size <= fountainLimit" type="button" class="outline-action" aria-haspopup="dialog" :aria-label="`扫码导入${item.source.name}`" @click="scan(item)">
                <ScanLine :size="18" aria-hidden="true"/>扫码导入
              </button>
            </div>
          </div>
        </article>
      </TransitionGroup>
      <section v-if="marketUrl || market.error.value" class="card market" aria-labelledby="market-title">
        <div class="illustration"><MarketArtwork/></div>
        <div class="body">
          <h2 id="market-title">源市场</h2>
          <template v-if="marketUrl">
            <p>在「我的 → 设置 → 源市场」粘贴地址，即可在应用里挑选内容源。</p>
            <input ref="address" aria-label="源市场地址" readonly :value="marketUrl" :title="marketUrl" @focus="address?.select()" @click="address?.select()">
            <button type="button" class="outline-action" aria-live="polite" @click="copyMarket">
              <component :is="copyState === 'copied' ? Check : Copy" :key="copyState" :size="17" aria-hidden="true" />
              {{ copyState === 'copied' ? '已复制市场地址' : copyState === 'manual' ? '已选中，请手动复制' : '复制市场地址' }}
            </button>
          </template>
          <template v-else>
            <p>市场地址加载失败。你仍然可以直接下载源文件。</p>
            <button type="button" class="outline-action" @click="market.refresh()">重新加载地址</button>
          </template>
        </div>
      </section>
    </div>
    <dialog ref="dialog" aria-labelledby="scan-title" @close="selected = undefined" @click.self="dialog?.close()">
      <div class="modal">
        <button type="button" aria-label="关闭扫码" @click="dialog?.close()"><X :size="21"/></button>
        <h2 id="scan-title">{{ selected?.source.name }}</h2>
        <LazySourceScan v-if="selected" :key="selected.current.id" :source="selected.source" :version="selected.current" :site-url="siteUrl" />
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.library { padding: clamp(36px, 4vw, 64px) 0 84px; overflow-wrap: anywhere; }
.heading, .heading a, .toolbar, nav, .search, .meta, .meta > *, .actions, .outline-action, .title { display: flex; align-items: center; gap: 8px; }
.heading, .toolbar { justify-content: space-between; gap: 20px; margin-bottom: 26px; }
.headline { font-size: clamp(36px, 3.8vw, 54px); }
.heading a { color: #d1d5dd; font-size: 15px; min-height: 44px; }
.heading a:hover, .empty :is(a, button, svg) { color: var(--gold); }
nav { flex-wrap: wrap; gap: 10px; }
nav a { padding: 9px 19px; border-radius: 24px; color: #c6ccd5; font-size: 15px; background: #ffffff0a; transition: background .23s, color .23s, transform .23s; }
nav a:hover { background: #ffffff16; }
nav a:active, .outline-action:active { transform: scale(.96); }
nav a[aria-current] { background: var(--gold); color: #191506; font-weight: 600; }
nav span { margin-left: 5px; opacity: .7; font-size: 13px; }
.search, .market input { border: 1px solid var(--line); border-radius: 12px; font-size: 14px; transition: border-color .25s; }
.search { background: #14181e; flex: none; width: min(340px, 38%); height: 46px; padding: 0 13px 0 16px; gap: 10px; color: var(--muted); border-radius: 24px; }
.search input { width: 100%; min-width: 0; outline: none; color: white; }
.search input::placeholder { color: #a1a8b3; }
.search input::-webkit-search-cancel-button { display: none; }
.search svg { flex: none; }
.search button { padding: 10px; margin-right: -8px; }
kbd { padding: 0 7px; border: 1px solid var(--line); background: #ffffff05; border-radius: 5px; }
.search:focus-within, .market input:focus { border-color: var(--gold); }
.shelf { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 24px; }
.shelf.featured { grid-template-columns: minmax(0,1.75fr) minmax(335px,1fr); gap: clamp(18px,2vw,32px); }
.card { --pad: 23px; display: flex; flex-direction: column; position: relative; overflow: hidden; border-radius: 23px; border: 1px solid #ffffff20; background: #15191f; transition: border-color .35s, box-shadow .35s; }
.featured .card { --pad: clamp(24px,2.3vw,34px); }
.card:only-child, .empty:only-child { grid-column: 1 / -1; }
.featured .entry:only-child { width: min(100%,780px); }
.entry:focus-within, .entry:hover { border-color: #ffffff52; box-shadow: 0 18px 36px #0003; }
.cover { display: flex; align-items: flex-end; position: relative; overflow: hidden; isolation: isolate; min-height: clamp(180px,15vw,218px); padding: 80px var(--pad) 0; }
.featured .cover { min-height: clamp(230px,19vw,280px); }
.cover:focus-visible { outline-offset: -4px; border-radius: 22px 22px 0 0; }
.cover img, .cover::before { position: absolute; inset: 0; width: 100%; height: 100%; z-index: -1; }
.cover img { object-fit: cover; object-position: center 48%; transition: transform .8s cubic-bezier(.2,.65,.2,1); transform-origin: 65% 52%; }
.cover::before { content: ''; background: linear-gradient(0deg,#15191f, #15191fe6 8%, #10121b00 50%),linear-gradient(35deg,#111322a1,transparent 46%); }
.cover img { z-index: -2; }
.cover img.dusk { filter: hue-rotate(-42deg) saturate(1.18) brightness(.84); transform-origin: center; transform: scaleX(-1); }
.badge, .arrow { position: absolute; top: 18px; background: #0c101c91; backdrop-filter: blur(12px); border: 1px solid #ffffff40; }
.badge { left: var(--pad); font-size: 13px; border-radius: 8px; padding: 4px 11px; max-width: 64%; white-space: nowrap; text-overflow: ellipsis; overflow: hidden; }
.arrow { right: 19px; width: 36px; height: 36px; display: grid; place-items: center; border-radius: 50%; transition: background .25s, color .25s, transform .3s; }
.title { gap: 11px; flex-wrap: wrap; }
.title h2, .market h2 { font-size: 26px; line-height: 1.3; font-weight: 650; letter-spacing: -.025em; display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow: hidden; }
.featured .title h2 { font-size: clamp(32px,2.65vw,40px); }
.title span { font-size: 13px; line-height: 1.5; padding: 1px 8px; border: 1px solid #ffffff38; background: #ffffff0e; border-radius: 7px; color: #e3e6ec; max-width: 100%; text-overflow: ellipsis; overflow: hidden; white-space: nowrap; }
.body { flex: 1; padding: 12px var(--pad) var(--pad); display: flex; flex-direction: column; align-items: flex-start; }
.meta { flex-wrap: wrap; gap: 6px 18px; color: var(--muted); font-size: 13px; }
.meta > * { gap: 6px; }
.meta svg { flex: none; }
.body p { font-size: 15px; line-height: 1.75; margin: 14px 0 24px; color: #c6ccd5; }
.description { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 3; overflow: hidden; }
.actions { gap: 12px; margin-top: auto; width: 100%; flex-wrap: wrap; }
.actions > *, .outline-action { min-height: 44px; justify-content: center; padding: 0 16px; font-size: 14px; font-weight: 600; border-radius: 24px; }
.featured .actions > *, .featured .market button { min-height: 48px; padding: 0 22px; font-size: 15px; }
.outline-action { border: 1px solid #ffffff38; background: #ffffff06; transition: background .25s, transform .25s, border-color .25s; }
.outline-action:hover { background: #ffffff16; border-color: #ffffff60; }
.market { --i: 1; background: radial-gradient(ellipse 78% 51% at 50% 16%,#57371088,transparent),linear-gradient(#201c15,#151719 70%); border-color: #ffcf7538; }
.illustration { height: 180px; overflow: hidden; }
.featured .illustration { height: clamp(195px,15.4vw,230px); }
.market .body { padding-top: 2px; }
.market p { margin: 10px 0 18px; }
.market input { margin-top: auto; width: 100%; height: 44px; padding-inline: 13px; outline: none; color: #c4c6cc; background: #07080966; font-size: 13px; text-overflow: ellipsis; }
.market button { margin-top: 14px; width: 100%; color: var(--gold); background: #ffca450d; border-color: #ffca4566; }
.market button:hover { background: #ffca451e; border-color: var(--gold); }
.empty { display: grid; place-content: center; justify-items: center; gap: 12px; min-height: 330px; text-align: center; padding: 40px 16px; color: var(--muted); border: 1px dashed var(--line); border-radius: 22px; }
.empty h2 { color: white; font-size: 24px; font-weight: 600; }
.empty .publish { color: var(--muted); font-size: 14px; }
dialog { width: min(420px,calc(100% - 28px)); max-height: 90dvh; color: white; background: #15191f; border: 1px solid var(--line); border-radius: 22px; margin: auto; }
dialog::backdrop { background: #06080cce; backdrop-filter: blur(8px); }
.modal { padding: 26px; min-height: 360px; }
.modal > button { position: absolute; right: 14px; top: 14px; display: grid; place-items: center; width: 42px; height: 42px; border-radius: 50%; background: #ffffff0d; }
#scan-title { font-size: 21px; font-weight: 600; margin: 0 38px 20px 0; }
@media (hover:hover) and (prefers-reduced-motion:no-preference) {
  .cover:hover img { transform: scale(1.055); }
  .cover:hover img.dusk { transform: scale(-1.055,1.055); }
  .cover:hover .arrow { transform: translate(2px,-2px); background: white; color: #11141a; }
  .actions a:hover svg { animation: tap .42s ease; }
}
@media (prefers-reduced-motion:no-preference) {
  .card, .empty { animation: reveal .52s cubic-bezier(.2,.72,.26,1) calc(var(--i,0) * 65ms) backwards; }
  .meteor { position: absolute; left: 56%; top: 12%; width: 20%; height: 2px; background: linear-gradient(90deg,#fff8ca,transparent); opacity: 0; border-radius: 50%; filter: drop-shadow(0 0 4px #ffdd92); animation: streak 1.55s .6s ease-out; }
  .cover:is(:hover,:focus-visible) .meteor { animation-name: streak-again; animation-delay: 0s; }
  .filter-move { transition: transform .38s cubic-bezier(.2,.72,.26,1); }
  .card.filter-enter-active { animation-delay: 0s; animation-duration: .32s; }
  dialog[open] { animation: reveal .28s ease-out; }
  .market button svg { animation: tap .35s ease; }
}
@keyframes reveal { from { opacity: 0; transform: translateY(20px) scale(.984); } }
@keyframes streak { from { transform: rotate(-22deg) translateX(45%); } 24% { opacity: 1; } to { transform: rotate(-22deg) translateX(-135%); opacity: 0; } }
@keyframes streak-again { from { transform: rotate(-22deg) translateX(85%); } 28% { opacity: 1; } to { transform: rotate(-22deg) translateX(-90%); opacity: 0; } }
@keyframes tap { 45% { transform: translateY(3px) scale(.85); } }
@media (max-width: 1150px) { .shelf { grid-template-columns: repeat(2,minmax(0,1fr)); } }
@media (max-width: 960px) {
  .shelf.featured { grid-template-columns: minmax(0,1.25fr) minmax(295px,1fr); }
  .featured .card, .card { --pad: 20px; }
  .featured .actions > *, .actions > * { padding: 0 14px; font-size: 14px; }
}
@media (max-width: 780px) {
  .shelf, .shelf.featured { grid-template-columns: minmax(0,1fr); gap: 20px; }
  .library { padding: 28px 0 52px; }
  .toolbar { flex-direction: column-reverse; gap: 18px; align-items: stretch; }
  .heading, .toolbar { margin-bottom: 20px; }
  .heading a { font-size: 14px; }
  .search { width: 100%; font-size: 16px; }
  kbd { display: none; }
  nav a { font-size: 14px; padding: 9px 17px; }
  .cover, .featured .cover { min-height: clamp(180px,48vw,265px); }
  .title h2, .featured .title h2 { font-size: 29px; }
  .actions > *, .featured .actions > * { flex: 1; min-height: 46px; padding: 0 8px; gap: 6px; }
  .actions { gap: 8px; }
  .body p { margin: 12px 0 20px; font-size: 14px; }
  .meta { font-size: 13px; }
  .illustration, .featured .illustration { height: 160px; }
  .market input { font-size: 16px; }
  .market h2 { font-size: 23px; }
  .empty { min-height: 230px; }
}
@media (max-width: 360px) {
  .card, .featured .card { --pad: 14px; }
  .actions > *, .featured .actions > * { font-size: 13px; padding: 0 5px; }
}
</style>
