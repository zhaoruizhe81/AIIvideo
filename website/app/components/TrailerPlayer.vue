<script setup lang="ts">
import { Maximize, Minimize, Pause, Play, Volume2, VolumeX, X } from 'lucide-vue-next'

const stage = ref<HTMLElement>()
const film = ref<HTMLVideoElement>()
const playButton = ref<HTMLButtonElement>()
const active = ref(false)
const playing = ref(false)
const muted = ref(false)
const expanded = ref(false)
const position = ref(0)
const error = ref(false)
const duration = 36
const clock = computed(() => `00:${String(Math.floor(position.value)).padStart(2, '0')}`)

function prepare() {
  const video = film.value!
  if (!video.hasAttribute('src') || error.value) {
    // 首次操作可能是拖动进度，暂停状态也要能显示目标帧。
    video.preload = 'auto'
    video.src = matchMedia('(orientation: portrait)').matches ? '/trailer/light-trace-vertical.mp4' : '/trailer/light-trace.mp4'
    error.value = false
  }
  if (!active.value) {
    active.value = true
    nextTick(() => stage.value?.scrollIntoView({ block: 'nearest' }))
  }
  return video
}
function toggle() {
  const video = prepare()
  if (!video.paused) return video.pause()
  video.play().catch(reason => {
    if (reason.name !== 'AbortError' && active.value) fail()
  })
}
function seek(event: Event) {
  const time = (event.target as HTMLInputElement).valueAsNumber
  const video = prepare()
  video.currentTime = time
  position.value = time
}
function update() {
  if (active.value && film.value) position.value = Math.min(duration, film.value.currentTime)
}
async function fullscreen() {
  if (expanded.value) {
    if (document.fullscreenElement === stage.value) await document.exitFullscreen()
    expanded.value = false
    return
  }
  if (!active.value) toggle()
  try { await stage.value!.requestFullscreen() }
  catch { expanded.value = active.value }
}
function syncScreen() { expanded.value = document.fullscreenElement === stage.value }
function close() {
  if (document.fullscreenElement === stage.value) void document.exitFullscreen()
  active.value = expanded.value = playing.value = false
  film.value?.pause()
  if (film.value?.readyState) film.value.currentTime = 0
  position.value = 0
  playButton.value?.focus({ preventScroll: true })
}
function fail() { error.value = true; close() }
function escape(event: KeyboardEvent) {
  if (event.key === 'Escape' && active.value) close()
}
onMounted(() => document.addEventListener('keydown', escape))
onBeforeUnmount(() => {
  document.removeEventListener('keydown', escape)
  film.value?.pause()
})
</script>

<template>
  <div ref="stage" class="screen" :class="{ active, expanded }" @fullscreenchange="syncScreen">
    <div v-show="!active" class="poster"><slot /></div>
    <video v-show="active" ref="film" aria-label="AIIvideo 宣传片《光迹》，纯音乐" playsinline preload="none" :muted="muted"
      @click="toggle" @play="playing=true" @pause="playing=false" @timeupdate="update" @ended="close" @error="fail" />
    <button v-if="active" class="close-film" aria-label="关闭宣传片" @click="close"><X /></button>
    <div class="console">
      <div class="frame controls" role="group" aria-label="《光迹》播放控制">
        <button ref="playButton" class="play" :aria-label="playing ? '暂停宣传片' : '播放宣传片'" @click="toggle">
          <Pause v-if="playing" fill="currentColor" :size="20"/><Play v-else fill="currentColor" :size="20"/>
          <span>{{ playing ? '暂停' : active ? '继续播放' : '播放宣传片' }}</span>
        </button>
        <span class="clock">{{ clock }}</span>
        <input type="range" min="0" :max="duration" step="0.1" :value="position" :aria-valuetext="clock" aria-label="宣传片进度" :style="{ '--percent': `${position / duration * 100}%` }" @input="seek">
        <span class="clock">00:36</span>
        <button :aria-label="muted ? '打开声音' : '静音'" @click="muted=!muted"><VolumeX v-if="muted"/><Volume2 v-else/></button>
        <button :aria-label="expanded ? '退出全屏' : '全屏播放'" @click="fullscreen"><Minimize v-if="expanded"/><Maximize v-else/></button>
        <p v-if="error" role="alert">宣传片加载失败，请点播放重试。</p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.screen { position: relative; background: #000; }
.screen.active { z-index: 20; max-height: 100dvh; }
.screen.expanded, .screen:fullscreen { position: fixed; inset: 0; height: 100dvh; width: 100%; }
:global(body:has(.screen.expanded)) { overflow: hidden; }
.poster, video { width: 100%; height: 100%; }
video { object-fit: contain; cursor: pointer; }
.console { position: absolute; inset: auto 0 0; padding-block: 28px clamp(26px,4.5vh,56px); color: white; }
.active .console { padding-block: 34px 12px; background: linear-gradient(transparent, #000c); }
.controls { display: flex; align-items: center; gap: 18px; font-size: 14px; position: relative; }
button { display: flex; align-items: center; justify-content: center; gap: 12px; min-height: 44px; min-width: 36px; transition: color .18s; }
button:hover { color: var(--gold); }
button svg { width: 21px; stroke-width: 1.8; }
.play { justify-content: flex-start; font-weight: 550; font-size: 15px; margin-right: 12px; min-width: 108px; }
.play svg { width: 18px; }
.clock { font-variant-numeric: tabular-nums; color: #eff2f6; font-size: 13px; }
.close-film { position: absolute; right: 3%; top: 4%; width: 44px; border-radius: 50%; background: #0009; }
p { position: absolute; bottom: 100%; font-size: 14px; padding: 4px 10px; background: #090c10; }
input { appearance: none; flex: 1; min-width: 0; height: 40px; cursor: pointer; background: linear-gradient(to right,var(--gold) var(--percent),#ffffff59 var(--percent)) center / 100% 3px no-repeat; }
input::-webkit-slider-thumb { appearance: none; background: var(--gold); width: 11px; height: 11px; border-radius: 50%; }
input::-moz-range-thumb { background: var(--gold); width: 11px; height: 11px; border-radius: 50%; border: 0; }
@media (max-width: 720px) {
  .controls { gap: 9px; }
  .console { padding-block: 8px 22px; }
  .play { font-size: 13px; gap: 7px; margin-right: 0; min-width: 0; }
  .play + .clock { display: none; }
  button { min-width: 32px; }
  button svg { width: 18px; }
  .clock { font-size: 12px; }
}
</style>
