<script setup lang="ts">
import { History, Package } from 'lucide-vue-next'
import type { SourceItem, SourceMetadata } from '#shared/types'

const props = defineProps<{ source: SourceItem, busy: boolean }>()
const emit = defineEmits<{
  update: [body: SourceMetadata | { publishedVersionId: string | null }]
  dirty: [value: boolean]
}>()

function metadata({ name, category, description }: SourceItem): SourceMetadata {
  return { name, category, description }
}

const fields = ref(metadata(props.source))
const dirty = computed(() => fields.value.cover !== undefined || fields.value.name !== props.source.name
  || fields.value.category !== props.source.category || fields.value.description !== props.source.description)
watch(dirty, value => emit('dirty', value))

const versions = computed(() => [...props.source.versions].sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt)))
const live = computed(() => versions.value.find(version => version.id === props.source.publishedVersionId))
const previewId = ref(versions.value[0]?.id)
const preview = computed(() => versions.value.find(version => version.id === previewId.value))
const isLive = computed(() => !!preview.value && preview.value.id === live.value?.id)

watch(() => props.source, (source, previous) => {
  fields.value = metadata(source)
  const previousIds = new Set(previous.versions.map(version => version.id))
  const uploaded = versions.value.find(version => !previousIds.has(version.id))
  if (uploaded) previewId.value = uploaded.id
})

const dialog = ref<HTMLDialogElement>()
const withdrawing = ref(false)
async function confirmChange(withdraw: boolean) {
  withdrawing.value = withdraw
  await nextTick()
  dialog.value?.showModal()
}

function applyChange() {
  if (!preview.value || props.busy || dirty.value) return
  dialog.value?.close()
  emit('update', { publishedVersionId: withdrawing.value ? null : preview.value.id })
}

function fileSize(bytes: number) {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}
</script>

<template>
  <div class="editor">
    <form class="admin-panel metadata" @submit.prevent="emit('update', { ...fields })">
      <h2>资源信息</h2>
      <div class="fields">
        <label>名称<input v-model="fields.name" class="admin-input" required maxlength="128" :disabled="busy"></label>
        <label>分类<input v-model="fields.category" class="admin-input" maxlength="40" :disabled="busy"></label>
      </div>
      <label>简介<textarea v-model="fields.description" class="admin-input" rows="3" maxlength="2000" :disabled="busy" /></label>
      <AdminCover v-model="fields.cover" :saved="source.coverUrl" :category="fields.category" :busy="busy" />
      <div class="row">
        <p class="admin-hint">{{ live ? '所有版本共用这些信息，保存后线上同步更新。' : '保存信息不会发布资源。' }}</p>
        <div class="actions">
          <button v-if="dirty" class="admin-btn" type="button" :disabled="busy" @click="fields = metadata(source)">撤销</button>
          <button class="admin-btn" :class="{ primary: dirty }" type="submit" :disabled="busy || !dirty || !fields.name.trim()">保存信息</button>
        </div>
      </div>
    </form>

    <section v-if="preview" class="admin-panel version-panel">
      <div class="row">
        <h2><History :size="19" aria-hidden="true" />版本历史</h2>
        <span v-if="live" class="admin-live">当前在线版本 {{ live.version }}</span>
        <span v-else class="admin-hint">当前未上线</span>
      </div>
      <div class="versions" role="group" aria-label="选择预览版本">
        <button v-for="version in versions" :key="version.id" :aria-pressed="preview.id === version.id" :disabled="busy" @click="previewId = version.id">
          <strong>{{ version.version }}</strong>
          <span :class="{ 'admin-live': live?.id === version.id }">{{ live?.id === version.id ? '当前在线' : '可预览' }}</span>
          <time :datetime="version.createdAt">{{ new Date(version.createdAt).toLocaleString('zh-CN', { hour12: false }) }}</time>
          <span>{{ fileSize(version.size) }}</span>
        </button>
      </div>

      <h2><Package :size="19" aria-hidden="true" />{{ isLive ? '在线版本预览' : '草稿与历史版本预览' }}</h2>
      <article>
        <p class="admin-hint">{{ fields.category || '未分类' }} · 版本 {{ preview.version }}</p>
        <h3>{{ fields.name || '未命名资源' }}</h3>
        <p class="description">{{ fields.description || '暂无简介' }}</p>
        <dl>
          <dt>包内名称</dt><dd>{{ preview.name }}</dd>
          <dt>作者</dt><dd>{{ preview.author || '未署名' }}</dd>
          <dt>Spider ID</dt><dd>{{ preview.spiderId || '无' }}</dd>
          <dt>域名</dt><dd>{{ preview.hosts.join('、') || '无' }}</dd>
          <dt>SHA-256</dt><dd><code>{{ preview.sha256 }}</code></dd>
        </dl>
      </article>
      <p v-if="dirty" class="admin-hint">预览包含未保存的修改。请先保存或撤销，再操作上线状态。</p>
      <div class="actions">
        <button v-if="live" class="admin-btn danger" :disabled="busy || dirty" @click="confirmChange(true)">下架资源</button>
        <button v-if="!isLive" class="admin-btn primary" :disabled="busy || dirty" @click="confirmChange(false)">发布此版本</button>
      </div>

      <dialog ref="dialog" class="admin-panel confirm-dialog" aria-labelledby="action-title" aria-describedby="action-detail">
        <h2 id="action-title">{{ withdrawing ? '确认下架资源？' : '确认发布此版本？' }}</h2>
        <p v-if="withdrawing" id="action-detail">「{{ source.name }}」的在线版本 {{ live?.version }} 将下架，历史版本会保留。</p>
        <p v-else id="action-detail">
          「{{ source.name }}」将公开版本 {{ preview.version }}（SHA-256 前 12 位为 {{ preview.sha256.slice(0, 12) }}）。
          <template v-if="live">它将替换当前在线版本 {{ live.version }}。</template>
        </p>
        <div class="actions">
          <button class="admin-btn" autofocus @click="dialog?.close()">取消</button>
          <button class="admin-btn" :class="withdrawing ? 'danger' : 'primary'" @click="applyChange">{{ withdrawing ? '确认下架' : '确认发布' }}</button>
        </div>
      </dialog>
    </section>
  </div>
</template>

<style scoped>
.editor, .metadata, .version-panel, .fields { display: grid; gap: 16px; min-width: 0; }
.editor, .metadata, .version-panel { grid-template-columns: minmax(0, 1fr); }
.fields { grid-template-columns: minmax(0, 3fr) minmax(0, 2fr); }
textarea { resize: vertical; }
.row, .actions, h2 { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.row { justify-content: space-between; }
.actions { justify-content: flex-end; margin-left: auto; }
.actions .danger { color: #ffaba7; border-color: #844d50; background: #392327; }
.versions { display: grid; gap: 4px; padding: 5px; max-height: 230px; overflow-y: auto; }
.versions button {
  display: grid; grid-template-columns: minmax(0, 1fr) 64px 175px 80px; gap: 8px; align-items: center;
  background: #0e1218; padding: 12px; border-radius: 8px; border: 1px solid transparent;
  color: var(--adm-muted); text-align: left; font-size: 13px; font-variant-numeric: tabular-nums;
}
.versions strong { color: #f4f6f9; font-size: 15px; }
.versions span:last-child { text-align: right; }
.versions button:hover { border-color: #687485; }
.versions button[aria-pressed=true] { border-color: var(--adm-gold); background: #ffca450d; }
article { background: #0a0d12; padding: 18px; border-radius: 10px; }
article h3 { font-size: 21px; margin: 4px 0 8px; font-weight: 650; }
.description { color: #d4dbe5; white-space: pre-wrap; }
dl { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 8px 16px; border-top: 1px solid var(--adm-line); margin: 16px 0 0; padding-top: 14px; font-size: 14px; }
dt { color: var(--adm-muted); }
dd { margin: 0; }
code { font-size: 13px; }
.confirm-dialog { margin: auto; width: min(420px, 90vw); color: inherit; }
.confirm-dialog::backdrop { background: #030508c9; }
.confirm-dialog p { margin: 16px 0 24px; line-height: 1.8; }
@media (max-width: 860px) {
  .versions button { grid-template-columns: minmax(0, 1fr) auto; }
  .versions span { text-align: right; }
}
@media (max-width: 560px) {
  .fields { grid-template-columns: minmax(0, 1fr); }
}
</style>
