<script setup lang="ts">
import { ImagePlus, Move, RotateCcw, ZoomIn } from 'lucide-vue-next'
import { coverHeight, coverWidth, defaultArtwork, maxCoverBytes } from '#shared/cover'

const props = defineProps<{ saved?: string, category: string, busy: boolean }>()
const change = defineModel<string | null>()
const custom = computed(() => change.value === undefined ? props.saved : change.value && `data:image/jpeg;base64,${change.value}`)
const preview = computed(() => custom.value || `/cinema/${defaultArtwork(props.category)}.webp`)
const picker = ref<HTMLInputElement>()
const dialog = ref<HTMLDialogElement>()
const canvas = ref<HTMLCanvasElement>()
const error = ref('')
const loading = ref(false)
const zoom = ref(1)
let request = 0
let image: ImageBitmap | undefined
let x = 0, y = 0
let drag: { id: number, x: number, y: number } | undefined

function release() {
  request++
  image?.close()
  image = drag = undefined
  loading.value = false
}
onBeforeUnmount(release)

function draw() {
  const ctx = canvas.value?.getContext('2d')
  if (!image || !ctx) return
  const scale = Math.max(coverWidth / image.width, coverHeight / image.height) * zoom.value
  const w = image.width * scale, h = image.height * scale
  const dx = (w - coverWidth) / 2, dy = (h - coverHeight) / 2
  x = Math.max(-dx, Math.min(dx, x))
  y = Math.max(-dy, Math.min(dy, y))
  ctx.fillStyle = '#15191f'
  ctx.fillRect(0, 0, coverWidth, coverHeight)
  ctx.imageSmoothingQuality = 'high'
  ctx.drawImage(image, x - dx, y - dy, w, h)
}

function reset() {
  zoom.value = 1
  x = y = 0
  draw()
}

async function choose() {
  const file = picker.value?.files?.[0]
  if (!file || !picker.value || props.busy) return
  picker.value.value = ''
  error.value = ''
  if (!['image/jpeg', 'image/png', 'image/webp'].includes(file.type) || file.size > 12 * 1024 * 1024) {
    error.value = '请选择不超过 12 MiB 的 JPG、PNG 或 WebP 图片。'
    return
  }
  loading.value = true
  const current = ++request
  dialog.value?.showModal()
  try {
    const bitmap = await createImageBitmap(file)
    if (current !== request || !dialog.value?.open) { bitmap.close(); return }
    image = bitmap
    loading.value = false
    await nextTick()
    reset()
    canvas.value?.focus()
  } catch {
    if (current !== request) return
    dialog.value?.close()
    error.value = '图片读取失败，请换一张图片。'
  }
}

function startDrag(event: PointerEvent) {
  if (!event.isPrimary || event.button !== 0) return
  canvas.value?.setPointerCapture(event.pointerId)
  drag = { id: event.pointerId, x: event.clientX, y: event.clientY }
}

function move(event: PointerEvent) {
  if (!canvas.value || drag?.id !== event.pointerId) return
  const ratio = coverWidth / canvas.value.clientWidth
  x += (event.clientX - drag.x) * ratio
  y += (event.clientY - drag.y) * ratio
  drag.x = event.clientX
  drag.y = event.clientY
  draw()
}

function nudge(event: KeyboardEvent) {
  if (!['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight'].includes(event.key)) return
  event.preventDefault()
  const step = event.shiftKey ? 40 : 8
  if (event.key === 'ArrowLeft') x -= step
  if (event.key === 'ArrowRight') x += step
  if (event.key === 'ArrowUp') y -= step
  if (event.key === 'ArrowDown') y += step
  draw()
}

function apply() {
  if (!canvas.value || !image) return
  for (const quality of [.93, .85, .72]) {
    const data = canvas.value.toDataURL('image/jpeg', quality).split(',')[1]
    if (data && data.length * .75 <= maxCoverBytes) {
      change.value = data
      dialog.value?.close()
      return
    }
  }
  dialog.value?.close()
  error.value = '压缩后仍超过 1 MiB，请换一张图片。'
}
</script>

<template>
  <section class="art" aria-label="资源封面">
    <button type="button" class="thumbnail" :disabled="busy" aria-label="选择封面图片" @click="picker?.click()">
      <img :src="preview" alt="" width="1440" height="720">
    </button>
    <div class="tools">
      <h3>资源封面 <small>{{ custom ? '自定义' : '按分类配图' }}</small></h3>
      <p class="admin-hint">支持 JPG、PNG、WebP，横图为宜，最大 12 MiB。</p>
      <input ref="picker" type="file" hidden accept="image/jpeg,image/png,image/webp" @change="choose">
      <div class="buttons">
        <button type="button" class="admin-btn" :disabled="busy" @click="picker?.click()">
          <ImagePlus :size="17" aria-hidden="true" />{{ custom ? '更换封面' : '上传封面' }}
        </button>
        <button v-if="custom" type="button" class="link" :disabled="busy" @click="change = saved ? null : undefined; error = ''">恢复默认</button>
        <button v-if="saved && change !== undefined" type="button" class="link" :disabled="busy" @click="change = undefined; error = ''">撤销封面修改</button>
      </div>
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
    <dialog ref="dialog" class="admin-panel crop" aria-labelledby="crop-title" @close="release">
      <h2 id="crop-title">裁剪封面</h2>
      <p v-if="loading" role="status">正在读取图片…</p>
      <template v-else>
        <p class="admin-hint"><Move :size="16" aria-hidden="true" />拖动图片或按方向键调整位置，主体尽量放在中央。</p>
        <canvas ref="canvas" :width="coverWidth" :height="coverHeight" tabindex="0" aria-label="封面取景，方向键移动图片"
          @pointerdown="startDrag" @pointermove="move" @lostpointercapture="drag = undefined" @keydown="nudge" />
        <div class="scale">
          <ZoomIn :size="19" aria-hidden="true" />
          <input v-model.number="zoom" aria-label="封面缩放" type="range" min="1" max="3" step="0.01" @input="nextTick(draw)">
          <output>{{ Math.round(zoom * 100) }}%</output>
          <button class="link" type="button" @click="reset"><RotateCcw :size="15" aria-hidden="true" />重置</button>
        </div>
      </template>
      <div class="buttons">
        <button type="button" class="admin-btn" @click="dialog?.close()">取消</button>
        <button type="button" class="admin-btn primary" :disabled="loading" @click="apply">使用此封面</button>
      </div>
    </dialog>
  </section>
</template>

<style scoped>
.art { display: grid; grid-template-columns: minmax(160px, 34%) 1fr; gap: 18px; align-items: center; padding-block: 4px 16px; border-bottom: 1px solid var(--adm-line); }
.thumbnail { border-radius: 12px; overflow: hidden; outline: 1px solid #ffffff26; }
.thumbnail img, canvas { display: block; width: 100%; height: auto; aspect-ratio: 2; object-fit: cover; }
.tools { display: grid; gap: 6px; }
h3 { font-weight: 600; }
small { color: var(--adm-gold); font-weight: 400; margin-left: 6px; }
.buttons, .scale, .link, .crop .admin-hint { display: flex; align-items: center; gap: 12px; }
.buttons { flex-wrap: wrap; margin-top: 4px; }
.link { gap: 5px; color: var(--adm-muted); font-size: 14px; min-height: 42px; }
.link:hover { color: white; }
[role=alert] { color: #ff9898; }
.crop { width: min(720px, 94vw); margin: auto; color: inherit; }
.crop::backdrop { background: #030508cf; }
.crop .admin-hint { gap: 7px; margin: 8px 0 16px; }
.crop svg { flex-shrink: 0; }
.crop .buttons { justify-content: flex-end; }
canvas { cursor: grab; touch-action: none; border-radius: 8px; }
canvas:active { cursor: grabbing; }
.scale { margin: 10px 0 16px; font-variant-numeric: tabular-nums; }
.scale input { min-width: 0; flex: 1; accent-color: var(--adm-gold); height: 38px; }
@media (max-width: 590px) { .art { grid-template-columns: 1fr; gap: 12px; } }
</style>
