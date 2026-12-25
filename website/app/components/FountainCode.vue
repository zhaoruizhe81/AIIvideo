<script setup lang="ts">
import { Download, Pause, Play } from 'lucide-vue-next'
import { createFountain, fountainDelay, fountainGif, fountainLimit } from '../utils/fountain'

const props = defineProps<{ url: string, size: number, name: string }>()
const canvas = ref<HTMLCanvasElement>()
const source = shallowRef<Awaited<ReturnType<typeof createFountain>>>()
const retry = ref(0)
const failed = ref(false)
const index = ref(0)
const speed = ref(1)
const paused = ref(false)
const visible = ref(false)
const progress = ref<number>()
const gifFailed = ref(false)
let request: AbortController
let gifUrl = ''

function draw(next: number) {
  const ctx = canvas.value?.getContext('2d')
  if (!ctx || !source.value) throw new Error('画布尚未就绪')
  const pixels = source.value.frame(next)
  const width = Math.sqrt(pixels.length)
  if (ctx.canvas.width !== width) ctx.canvas.width = ctx.canvas.height = width
  const image = ctx.createImageData(width, width)
  for (let i = 0; i < pixels.length; i++) {
    const color = pixels[i] ? 0 : 255
    image.data[i * 4] = image.data[i * 4 + 1] = image.data[i * 4 + 2] = color
    image.data[i * 4 + 3] = 255
  }
  ctx.putImageData(image, 0, 0)
  index.value = next
}

onMounted(() => {
  const updateVisibility = () => { visible.value = !document.hidden }
  updateVisibility()
  document.addEventListener('visibilitychange', updateVisibility)
  onUnmounted(() => document.removeEventListener('visibilitychange', updateVisibility))

  watch([() => props.url, () => props.size, retry], async ([url, size], _, cleanup) => {
    source.value = undefined
    failed.value = gifFailed.value = false
    progress.value = undefined
    if (size > fountainLimit) return
    paused.value = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    const controller = new AbortController()
    request = controller
    const { signal } = controller
    cleanup(() => {
      controller.abort()
      if (gifUrl) URL.revokeObjectURL(gifUrl)
      gifUrl = ''
    })
    try {
      const response = await fetch(url, { mode: 'same-origin', redirect: 'error', signal })
      if (!response.ok) throw new Error('源文件下载失败')
      const bytes = new Uint8Array(await response.arrayBuffer())
      if (bytes.length !== size || bytes[0] !== 0x50 || bytes[1] !== 0x4b || bytes[2] !== 3 || bytes[3] !== 4) {
        throw new Error('源文件长度或 ZIP 文件头不符')
      }
      const result = await createFountain(bytes)
      if (signal.aborted) return
      source.value = result
      draw(0)
    } catch {
      if (!signal.aborted) failed.value = true
    }
  }, { immediate: true, flush: 'post' })
})

watchEffect((cleanup) => {
  const count = source.value?.count
  if (!count || count === 1 || paused.value || failed.value || !visible.value) return
  const timer = window.setInterval(() => {
    try { draw((index.value + 1) % count) } catch { failed.value = true }
  }, fountainDelay / speed.value)
  cleanup(() => window.clearInterval(timer))
})

async function downloadGif() {
  if (!source.value || progress.value !== undefined) return
  const { signal } = request
  gifFailed.value = false
  try {
    if (!gifUrl) {
      progress.value = 0
      const gif = await fountainGif(source.value, signal, percent => { progress.value = percent })
      if (signal.aborted) return
      gifUrl = URL.createObjectURL(gif)
    }
    const link = document.createElement('a')
    link.download = `${props.name.replace(/\.aiisource$/i, '')}.gif`
    link.href = gifUrl
    link.click()
  } catch {
    if (!signal.aborted) gifFailed.value = true
  } finally {
    if (!signal.aborted) progress.value = undefined
  }
}
</script>

<template>
  <div class="fountain">
    <p v-if="size > fountainLimit">动态码上限为 128 KiB，请下载源文件后导入。</p>
    <template v-else>
      <div class="screen">
        <div v-if="failed" role="alert">
          <p>动态码生成失败，请重试或下载源文件。</p>
          <button type="button" class="retry" @click="retry++">重试</button>
        </div>
        <span v-else-if="!source" role="status">正在准备动态码…</span>
        <canvas v-show="source && !failed" ref="canvas" role="img" :aria-label="`${name} 的内容源二维码`" />
      </div>
      <template v-if="source && !failed">
        <template v-if="source.count > 1">
          <div class="timeline">
            <span class="track"><span :style="{ width: `${(index + 1) / source.count * 100}%` }" /></span>
            <span>{{ index + 1 }} / {{ source.count }} 帧</span>
          </div>
          <div class="controls">
            <button type="button" class="toggle" @click="paused = !paused">
              <component :is="paused ? Play : Pause" :size="15" fill="currentColor" aria-hidden="true" />
              {{ paused ? '播放' : '暂停' }}
            </button>
            <div role="group" aria-label="播放速度" class="speeds">
              <button v-for="rate in [0.5, 1, 2]" :key="rate" type="button" :aria-pressed="speed === rate" @click="speed = rate">
                {{ rate }}×
              </button>
            </div>
          </div>
        </template>
        <button type="button" class="gif" :disabled="progress !== undefined" @click="downloadGif">
          <Download :size="17" aria-hidden="true" />
          {{ progress === undefined ? '下载原始 GIF' : `生成 GIF 中 ${progress}%` }}
        </button>
        <p v-if="gifFailed" role="alert">GIF 生成失败，请重试或下载源文件。</p>
      </template>
    </template>
  </div>
</template>

<style scoped>
.fountain { width: min(100%, 372px); min-width: 0; margin-inline: auto; display: grid; gap: 10px; color: #aab2bf; font-size: 14px; font-variant-numeric: tabular-nums; }
.screen { display: grid; place-items: center; aspect-ratio: 1; border-radius: 12px; background: #0a0d12; text-align: center; }
.screen > div { padding: 16px; }
canvas { width: 100%; display: block; border-radius: inherit; image-rendering: pixelated; }
.timeline, .controls, .speeds, button { display: flex; align-items: center; }
.timeline { gap: 12px; font-size: 13px; }
.track { flex: 1; height: 3px; background: #ffffff1c; border-radius: 4px; }
.track span { display: block; height: 100%; background: #ffca45; border-radius: inherit; }
.controls { justify-content: space-between; flex-wrap: wrap; gap: 6px; }
.speeds { gap: 2px; }
button { justify-content: center; gap: 7px; min-height: 42px; padding: 0 12px; color: #f6f7f9; border-radius: 9px; cursor: pointer; font: inherit; }
button:focus-visible { outline: 2px solid #ffca45; outline-offset: 2px; }
button:enabled:hover, .toggle, .retry { background: #ffffff0d; }
.speeds button { min-width: 43px; padding: 0 7px; color: #c8cfd9; }
.speeds button[aria-pressed="true"] { background: #ffca4520; color: #ffca45; font-weight: 600; }
.gif { color: #ffca45; border: 1px solid #ffca4566; min-height: 44px; font-weight: 600; }
.gif:disabled { cursor: progress; }
.retry { margin: 12px auto 0; color: #ffca45; }
</style>
