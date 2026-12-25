<script setup lang="ts">
import { BookOpen, Check, ChevronRight, Copy, Layers, PackageOpen, Search, X } from 'lucide-vue-next'
import type { SourceItem } from '#shared/types'

useSeoMeta({ title: '资源库', description: '浏览 AIIvideo 内容源，复制源市场地址，或下载、扫码导入单个源。' })

const route = useRoute()
const router = useRouter()
const [sources, market] = await Promise.all([
  useFetch<SourceItem[]>('/api/sources'),
  useFetch<{ url: string }>('/api/market-url'),
])
const { data, status, refresh } = sources
const entries = computed(() => (data.value ?? []).flatMap(source => {
  const current = source.versions.find(v => v.id === source.publishedVersionId)
  return current ? [{ source, current, category: source.category.trim() || '未分类' }] : []
}))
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
    return !term || [source.name, source.description, current.name, current.author, current.spiderId, ...current.hosts]
      .some(text => text.toLowerCase().includes(term))
  })
})

const marketUrl = computed(() => {
  const url = market.data.value?.url.trim() || ''
  if (!url.startsWith('https://')) return ''
  try {
    return new URL(url).href
  } catch {
    return ''
  }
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
</script>

<template>
  <div class="frame library">
    <div class="heading">
      <h1 class="headline">资源库</h1>
      <NuxtLink to="/guide"><BookOpen :size="17" aria-hidden="true" />导入指南</NuxtLink>
    </div>

    <section v-if="marketUrl || market.error.value || entries.length" class="market" aria-labelledby="market-title">
      <Layers class="layers" :size="30" :stroke-width="1.5" aria-hidden="true" />
      <div>
        <h2 id="market-title">源市场</h2>
        <p v-if="marketUrl">在「我的 → 设置 → 源市场」粘贴地址，选择要添加的源。</p>
        <p v-else-if="market.error.value">市场地址加载失败，请稍后重试。</p>
        <p v-else>本站暂未提供市场地址。请在下方选择内容源，下载文件或扫码导入。</p>
      </div>
      <div v-if="marketUrl" class="address">
        <input ref="address" aria-label="源市场地址" readonly :value="marketUrl" @focus="address?.select()">
        <button type="button" aria-live="polite" @click="copyMarket">
          <Check v-if="copyState === 'copied'" :size="16" aria-hidden="true" />
          <Copy v-else :size="16" aria-hidden="true" />
          {{ copyState === 'copied' ? '已复制' : copyState === 'manual' ? '请手动复制' : '复制地址' }}
        </button>
      </div>
      <button v-else-if="market.error.value" type="button" class="retry" @click="market.refresh()">重新加载地址</button>
    </section>

    <div v-if="status === 'error'" class="empty" role="alert">
      <h2>资源库加载失败</h2>
      <p>请检查网络连接，或稍后再试。</p>
      <button type="button" class="retry" @click="refresh()">重新加载</button>
    </div>
    <p v-else-if="status === 'pending'" class="empty" role="status">正在加载内容源…</p>
    <div v-else-if="!entries.length" class="empty">
      <PackageOpen class="package" :size="54" :stroke-width="1.35" aria-hidden="true" />
      <h2>还没有发布的内容源</h2>
      <p>已有 .aiisource 文件？可在手机上直接导入。</p>
      <NuxtLink class="pill" to="/guide"><BookOpen :size="18" aria-hidden="true"/>查看导入指南</NuxtLink>
      <NuxtLink class="publish" to="/admin">管理员发布内容源</NuxtLink>
    </div>
    <section v-else class="catalog" aria-label="已发布的内容源">
      <div class="toolbar">
        <nav aria-label="按分类筛选">
          <NuxtLink
            v-for="item in categories" :key="item" replace
            :to="{ path: '/library', query: { q: keyword || undefined, category: item || undefined } }"
            :aria-current="category === item ? 'true' : undefined"
            :class="{ selected: category === item }"
          >{{ item || '全部' }}</NuxtLink>
        </nav>
        <form class="search" role="search" action="/library" @submit.prevent>
          <Search :size="18" aria-hidden="true" />
          <input v-if="category" type="hidden" name="category" :value="category">
          <input v-model="keyword" type="search" name="q" aria-label="搜索内容源" placeholder="搜索名称、作者或域名">
          <button v-if="keyword" type="button" aria-label="清除搜索" @click="keyword = ''"><X :size="16" /></button>
        </form>
      </div>

      <p class="count" role="status">共 {{ results.length }} 个内容源</p>
      <ul v-if="results.length" class="list">
        <li v-for="{ source, current, category: group } in results" :key="source.id">
          <NuxtLink class="entry" :to="{ path: `/library/${encodeURIComponent(source.id)}`, query: { q: keyword || undefined, category: category || undefined } }">
            <span class="initial" aria-hidden="true">{{ Array.from(source.name)[0] }}</span>
            <div class="summary">
              <div class="title"><h2>{{ source.name }}</h2><span>{{ group }}</span></div>
              <p v-if="source.description || current.hosts.length">{{ source.description || current.hosts.join('、') }}</p>
            </div>
            <span class="author">{{ current.author || '未署名' }}</span>
            <div class="release">
              <span>{{ current.version || '未标注版本' }}</span>
              <time :datetime="current.createdAt">{{ current.createdAt.slice(0, 10) }}</time>
            </div>
            <ChevronRight class="chevron" :size="18" aria-hidden="true" />
          </NuxtLink>
        </li>
      </ul>
      <div v-else class="empty">
        <Search :size="32" aria-hidden="true" />
        <h2>没有匹配的内容源</h2>
        <NuxtLink to="/library" replace>清除搜索与分类</NuxtLink>
      </div>
    </section>
  </div>
</template>

<style scoped>
.library {
  padding: clamp(36px, 6vw, 76px) 0 96px;
  overflow-wrap: anywhere;
}
.library :is(h1, h2, p, ul) { margin: 0; }
.library button { cursor: pointer; }
.library :is(a, button):focus-visible { outline: 2px solid var(--gold); outline-offset: 3px; }
.heading, .heading a, .address, .address button, .toolbar, .toolbar nav, .search, .title { display: flex; align-items: center; gap: 8px; }
.heading, .toolbar { justify-content: space-between; gap: 24px; }
.heading { border-bottom: 1px solid var(--line); padding-bottom: 28px; }
.heading a { min-height: 44px; }
h2 { font-size: 18px; font-weight: 600; line-height: 1.45; }
.heading a, .market p, .entry p, .author, .empty, .count, .search, .toolbar nav { color: var(--muted); font-size: 14px; }
.heading a:hover, .empty a:not(.pill), .retry, .layers, .entry:hover .chevron, .package { color: var(--gold); }
.market {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  gap: 20px;
  align-items: center;
  border-bottom: 1px solid var(--line);
  padding: 26px 0;
  margin-bottom: 36px;
}
.market p { margin-top: 5px; line-height: 1.75; }
.address, .search { background: #0a0d1299; border: 1px solid var(--line); border-radius: 12px; padding: 5px 5px 5px 14px; }
.address { width: clamp(320px, 36vw, 440px); }
.address:focus-within, .search:focus-within { border-color: var(--gold); }
.library input { min-width: 0; width: 100%; outline: none; background: none; font-size: 14px; color: #f6f7f9; }
.address button { flex: none; justify-content: center; min-width: 108px; padding: 10px 14px; color: #171308; background: var(--gold); border-radius: 8px; font-weight: 600; font-size: 14px; }
.address button:hover { background: #ffda7b; }
.toolbar nav { flex-wrap: wrap; }
.toolbar nav a { padding: 8px 16px; border-radius: 24px; }
.toolbar nav a:hover { background: #ffffff0a; }
.toolbar nav .selected { color: var(--gold); background: #ffca451c; box-shadow: inset 0 0 0 1px #ffca4540; }
.search { width: 284px; flex: none; min-height: 44px; background: #151a21; }
.search svg { flex: none; }
.search button { padding: 6px; }
.search input::-webkit-search-cancel-button { display: none; }
.library .count { margin: 24px 0 12px; font-size: 13px; }
.list { list-style: none; padding: 0; border-block: 1px solid var(--line); }
.list li + li { border-top: 1px solid var(--line); }
.entry { display: grid; grid-template-columns: auto minmax(0, 1fr) 16% 14% auto; align-items: center; gap: 22px; padding: 22px 16px; }
.entry:hover, .entry:focus-visible { background: #151a21aa; }
.initial { display: grid; place-items: center; width: 48px; height: 48px; background: linear-gradient(150deg, #2d323a, #151a21); border: 1px solid var(--line); border-radius: 14px; font-size: 22px; font-weight: 600; }
.title { flex-wrap: wrap; gap: 6px 12px; }
.title span { padding: 2px 8px; border-radius: 5px; color: var(--muted); background: #ffffff0d; font-size: 12px; }
.entry p { margin-top: 5px; text-overflow: ellipsis; white-space: nowrap; overflow: hidden; }
.release { text-align: right; font-size: 14px; font-variant-numeric: tabular-nums; }
.release time { display: block; margin-top: 4px; color: var(--muted); font-size: 13px; }
.chevron { color: var(--muted); }
.empty { display: grid; justify-items: center; gap: 12px; padding: clamp(58px, 8vw, 110px) 12px; text-align: center; }
.empty h2 { color: white; font-size: clamp(22px, 2vw, 28px); }
.package { margin-bottom: 12px; }
.empty .pill { margin-top: 14px; font-size: 16px; }
.empty a.publish { color: var(--muted); padding: 10px; }
.empty a:not(.pill):hover, .retry:hover { text-decoration: underline; }
@media (max-width: 940px) {
  .market { grid-template-columns: auto 1fr; gap: 16px; }
  .address, .market .retry { grid-column: 1 / -1; width: 100%; }
}
@media (max-width: 720px) {
  .library { padding-bottom: 60px; }
  .heading { padding-bottom: 20px; }
  .market { margin-bottom: 28px; padding: 20px 0; gap: 12px; }
  .layers { width: 30px; }
  .toolbar { align-items: stretch; flex-direction: column-reverse; gap: 16px; }
  .search { width: 100%; }
  .toolbar nav a { padding: 7px 13px; }
  .entry { grid-template-columns: auto minmax(0, 1fr) auto; padding: 18px 0; gap: 6px 12px; }
  .initial { width: 40px; height: 40px; font-size: 18px; border-radius: 12px; align-self: start; }
  .author { display: none; }
  .release { grid-column: 2; display: flex; flex-wrap: wrap; gap: 4px 14px; text-align: left; color: var(--muted); font-size: 13px; }
  .release time { margin: 0; }
  .chevron { grid-area: 1 / 3 / 3; }
}
</style>
