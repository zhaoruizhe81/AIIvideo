<script setup lang="ts">
const art = ref<SVGSVGElement>()
let cleanup: (() => void) | undefined
onMounted(async () => {
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) return
  const { gsap } = await import('gsap')
  if (!art.value) return
  const mm = gsap.matchMedia()
  mm.add('(prefers-reduced-motion: no-preference)', () => {
    gsap.from('.plate', { y: 32, duration: .83, stagger: .12, ease: 'power3.out' })
    gsap.fromTo('.pulse', { strokeDashoffset: 160 }, { strokeDashoffset: -460, duration: 2.6, ease: 'power1.inOut', stagger: .23, repeat: 1 })
  }, art.value)
  cleanup = () => mm.revert()
})
onBeforeUnmount(() => cleanup?.())
</script>

<template>
  <svg ref="art" viewBox="0 0 460 232" aria-hidden="true" fill="none" class="art">
    <defs>
      <linearGradient id="top-glass" x1="0" y1="0" x2=".76" y2="1">
        <stop stop-color="#fff7be"/><stop offset=".26" stop-color="#ffd872"/><stop offset=".51" stop-color="#ffc440"/><stop offset="1" stop-color="#ed8109"/>
      </linearGradient>
      <linearGradient id="shade-glass" x2=".86" y2=".6">
        <stop stop-color="#cf862d"/><stop offset=".45" stop-color="#4a2811"/><stop offset="1" stop-color="#af5e12"/>
      </linearGradient>
      <linearGradient id="edge-glass">
        <stop stop-color="#ffec98"/><stop offset=".07" stop-color="#cd6e13"/><stop offset=".45" stop-color="#ffa71b"/><stop offset=".5" stop-color="#fff2a0"/><stop offset=".57" stop-color="#e08d20"/><stop offset=".9" stop-color="#633510"/><stop offset="1" stop-color="#ffc355"/>
      </linearGradient>
      <pattern id="lattice" width="96" height="50" patternUnits="userSpaceOnUse"><path d="m0 0 96 50m0-50L0 50" stroke="#ffc04e" stroke-opacity=".13" stroke-width=".8"/></pattern>
      <path id="tile" d="M145 101Q133 95 145 89L219 51Q230 46 241 51L315 89Q327 95 315 101L241 139Q230 144 219 139Z"/>
      <path id="circuit" d="M-5 63 76 105Q84 109 92 105L115 93Q123 89 131 93L230 144 316 100Q324 96 332 100L374 122Q382 126 390 122L470 80"/>
    </defs>
    <path fill="url(#lattice)" d="M-60 0h580v245H-60z"/>
    <g stroke="#ffb437" stroke-width="1.2">
      <use href="#circuit" opacity=".42"/><use href="#circuit" y="51" opacity=".34"/>
      <use href="#circuit" class="pulse" stroke-dasharray="62 560"/><use href="#circuit" y="51" class="pulse" stroke-dasharray="62 560"/>
    </g>
    <g fill="#ffe594" class="nodes"><circle cx="85" cy="107" r="2.8"/><circle cx="382" cy="175" r="2.8"/><circle cx="363" cy="61" r="2"/><circle cx="112" cy="177" r="2"/></g>
    <g v-for="n in 3" :key="n" :transform="`translate(0 ${(3-n)*30})`">
      <g class="plate">
        <g class="lift" :style="{ '--offset': `${(1-n)*10}px` }">
          <use href="#tile" y="8" fill="url(#edge-glass)" stroke="#ed9227" />
          <path d="M139 95v8l91 46 91-46v-8L230 132Z" fill="url(#edge-glass)"/>
          <use href="#tile" :fill="n === 3 ? 'url(#top-glass)' : 'url(#shade-glass)'" :stroke="n === 3 ? '#fff6c8' : '#ffc759'" stroke-width="1.4"/>
          <path v-if="n===3" d="M210 82Q210 79 215 80L258 91Q267 94 258 98L215 110Q210 111 210 107Z" fill="#492604"/>
        </g>
      </g>
    </g>
  </svg>
</template>

<style scoped>
.art { width: 100%; height: 100%; overflow: visible; mask-image: linear-gradient(to bottom, transparent, black 30%, black 75%, transparent); }
.nodes { filter: drop-shadow(0 0 4px #ffb938); }
.lift { transition: transform .5s cubic-bezier(.2,.8,.2,1); }
@media (hover:hover) and (prefers-reduced-motion:no-preference) { .art:hover .lift { transform: translateY(var(--offset)); } }
</style>
