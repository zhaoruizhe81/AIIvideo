<script setup lang="ts">
import { CloudUpload } from 'lucide-vue-next'
import type { SourceItem } from '#shared/types'

const props = defineProps<{ sources: SourceItem[], busy: boolean }>()
const emit = defineEmits<{
  upload: [file: File, id: string]
  invalid: [message: string]
}>()
const target = ref('')
const dragging = ref(false)

function receive(files?: FileList | null) {
  dragging.value = false
  if (props.busy || !files?.length) return
  const file = files[0]
  if (!file || files.length !== 1 || !/\.aiisource$/i.test(file.name)) {
    emit('invalid', '每次请选择一个 .aiisource 文件。')
    return
  }
  if (!file.size || file.size > 4 * 1024 * 1024) {
    emit('invalid', '源文件不能为空，大小上限为 4 MiB。')
    return
  }
  emit('upload', file, target.value)
}

function choose(event: Event) {
  const input = event.target as HTMLInputElement
  receive(input.files)
  input.value = ''
}
</script>

<template>
  <section class="admin-panel uploader" aria-label="上传资源">
    <div>
      <label>上传目标
        <select v-model="target" class="admin-input" :disabled="busy">
          <option value="">新建资源</option>
          <optgroup v-if="sources.length" label="为已有资源添加新版">
            <option v-for="item in sources" :key="item.id" :value="item.id">{{ item.name }} · 添加新版</option>
          </optgroup>
        </select>
      </label>
      <p class="admin-hint">{{ target ? '新版先存为草稿，保留当前上线状态。' : '上传后存为草稿，确认发布后才会公开。' }}</p>
    </div>
    <label class="drop-target" :class="{ dragging, busy }" @dragover.prevent="dragging = !busy"
      @dragleave="dragging = false" @drop.prevent="receive($event.dataTransfer?.files)">
      <input type="file" accept=".aiisource" :disabled="busy" @change="choose">
      <CloudUpload :size="30" aria-hidden="true" />
      <span>拖放 .aiisource 文件到这里，或<strong>选择文件</strong><small>单个文件不超过 4 MiB</small></span>
    </label>
  </section>
</template>

<style scoped>
.uploader { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); gap: 24px; }
.uploader .admin-hint { margin-top: 8px; }
.uploader .drop-target {
  position: relative; display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 12px;
  min-height: 110px; padding: 18px; border: 1px dashed #867447; border-radius: 12px; background: #ffca4506;
  cursor: pointer; text-align: center;
}
.drop-target input { position: absolute; width: 1px; height: 1px; opacity: 0; }
.drop-target > * { pointer-events: none; }
.drop-target svg, .drop-target strong { color: var(--adm-gold); }
.drop-target small { display: block; margin-top: 4px; color: var(--adm-muted); font-size: 13px; }
.drop-target strong { text-underline-offset: 4px; text-decoration: underline; }
.uploader .drop-target:is(.dragging, :hover, :focus-within) { border-color: var(--adm-gold); background: #ffca4511; }
.drop-target:focus-within { outline: 2px solid var(--adm-gold); outline-offset: 3px; }
.uploader .drop-target.busy { opacity: .56; cursor: progress; }
@media (max-width: 760px) {
  .uploader { grid-template-columns: minmax(0, 1fr); gap: 14px; }
  .uploader .drop-target { flex-direction: column; }
}
</style>
