import tailwind from '@tailwindcss/vite'

export default defineNuxtConfig({
  compatibilityDate: '2025-10-01',
  devtools: { enabled: false },
  telemetry: false,
  css: ['~/assets/site.css'],
  vite: { plugins: [tailwind()] },
  app: {
    head: {
      htmlAttrs: { lang: 'zh-CN' },
      title: 'AIIvideo · 把影院装进口袋',
      meta: [
        { name: 'theme-color', content: '#090c10' },
        { name: 'description', content: 'AIIvideo 是一款开源 Android 播放器。自选内容源，扫码导入，按源保存片单与进度。' },
      ],
      link: [{ rel: 'icon', href: '/icon.svg' }],
    },
  },
  routeRules: {
    '/**': { headers: { 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'same-origin', 'X-Frame-Options': 'DENY' } },
    '/admin': { headers: { 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex' } },
    '/api/**': { headers: { 'Cache-Control': 'no-store' } },
  },
})
