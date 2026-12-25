<script setup lang="ts">
import { ArrowRight, ChevronRight, FileDown, ScanLine, ListPlus } from 'lucide-vue-next'
useSeoMeta({ title: '使用指南 · AIIvideo', description: '通过源文件、二维码或源市场添加内容源，了解如何更新脚本和迁移观看记录。' })
</script>

<template>
  <div class="frame guide-page">
    <div class="guide">
      <div>
        <h1 class="headline">添加第一个内容源</h1>
        <p class="lead">AIIvideo 不内置片库。添加内容源后，播放器就知道去哪里查找影片和播放地址。</p>
        <p class="path">我的 <ChevronRight aria-hidden="true" :size="16"/> 设置 <ChevronRight aria-hidden="true" :size="16"/> 内容源</p>
        <details class="file" name="method" open>
          <summary><FileDown aria-hidden="true"/>导入源文件</summary>
          <p>在手机上打开资源库，下载 <code>.aiisource</code> 文件。点「导入源文件」，在下载目录中选中它。首次打开应用时，可直接点「导入 .aiisource 文件」。</p>
          <p>核对名称、作者、脚本和访问域名。只安装你信任的源，确认后应用会重启并切换到新源。</p>
        </details>
        <details class="scan" name="method">
          <summary><ScanLine aria-hidden="true"/>扫码或从相册导入</summary>
          <p>点「扫码（含相册）」，扫描资源详情页的二维码，或从相册选取已保存的图片。在线码只需扫一次，核对地址后联网添加。</p>
          <p>动态码可从任意一帧开始扫，保持对准直到出现预览。漏扫时等下一轮，或调到 0.5 倍速。也可下载原始 GIF，从相册离线导入。</p>
        </details>
        <details class="market" name="method">
          <summary><ListPlus aria-hidden="true"/>从源市场添加</summary>
          <p>复制资源库的 HTTPS 市场地址，点「源市场」，粘贴地址并点「使用这个市场」。从清单里找到需要的源，点「添加并使用」。</p>
          <p>已设置过市场时，先点清单下方的「更换地址」。如果资源库没有市场地址，可改用文件或扫码导入。</p>
        </details>
        <NuxtLink class="pill" to="/library">打开资源库 <ArrowRight :size="18" aria-hidden="true"/></NuxtLink>
      </div>
      <div class="preview">
        <DeviceFrame class="sample" eager screen="import" alt="内容源设置页，右上方是源市场，中间一排左侧为扫码，右侧为导入源文件"/>
      </div>
    </div>
    <section class="faq">
      <h2>常见问题</h2>
      <details>
        <summary>为什么更新后还是旧脚本？</summary>
        <p>应用可能复用相同 ID 的本地脚本。请下载需要的版本并重新导入源文件，核对预览后再切换。市场清单不会自动替换已安装的脚本。</p>
      </details>
      <details>
        <summary>换手机怎样保留观看记录？</summary>
        <p>在「我的 → 设置 → 本机数据管理」导出备份，另存好内容源。在新手机上恢复备份，再添加相同的源。备份是明文文件，请妥善保管。</p>
      </details>
      <details>
        <summary>怎样发布我制作的源？</summary>
        <p>站点管理员可在<NuxtLink to="/admin">资源管理</NuxtLink>上传源文件、填写简介并确认发布。制作方式见<a href="https://github.com/zhaoruizhe81/AIIvideo/blob/main/docs/源文件格式.md">源文件格式说明</a>。发布前请移除私人令牌、Cookie 和账号信息。</p>
      </details>
    </section>
  </div>
</template>

<style scoped>
.guide-page { padding-block: clamp(44px, 6vw, 84px) 88px; }
.guide { display: grid; grid-template-columns: 56% 38%; justify-content: space-between; align-items: start; }
.lead { margin-top: 20px; max-width: 31em; }
.path { display: flex; align-items: center; gap: 10px; margin: 32px 0 8px; color: #cbd1d9; font-size: 15px; }
.path svg { color: var(--muted); }
.pill { margin-top: 32px; }
.preview { display: grid; place-items: start center; background: radial-gradient(ellipse closest-side, #ffca4526, transparent); }
.sample { width: min(90%, 308px); }
/* 标出当前导入方式在真机截图中的按钮位置。 */
.guide:has(.file[open]) .sample { --target: 38.7% auto auto 51%; }
.guide:has(.scan[open]) .sample { --target: 38.7% auto auto 10.8%; }
.guide:has(.market[open]) .sample { --target: 18.2% auto auto 72.8%; --target-width: 17%; }
.guide:has(details[open]) .sample::after { inset: var(--target); width: var(--target-width, 38.2%); height: 5.4%; border-radius: 8px; outline: 2px solid var(--gold); outline-offset: 3px; background: none; box-shadow: 0 0 22px #ffca4545; }
details { border-bottom: 1px solid var(--line); }
summary { display: flex; align-items: center; gap: 14px; padding-block: 21px; font-size: clamp(18px, 1.6vw, 22px); font-weight: 560; list-style: none; }
summary::-webkit-details-marker { display: none; }
summary::after { content: ''; flex: none; width: 10px; height: 10px; margin: 0 6px 5px auto; border-right: 1.5px solid currentColor; border-bottom: 1.5px solid currentColor; transform: rotate(45deg); color: var(--muted); }
details[open] summary::after { transform: rotate(225deg); margin-bottom: -5px; color: var(--gold); }
details[open] svg, summary:hover, details a { color: var(--gold); }
details p { color: #bec5cf; line-height: 1.85; margin-bottom: 10px; max-width: 44em; }
details p:last-child { margin-bottom: 24px; }
.faq { display: grid; grid-template-columns: 32% minmax(0, 1fr); margin-top: 80px; padding-top: 24px; border-top: 1px solid var(--line); }
.faq h2 { font-size: 28px; font-weight: 620; padding-top: 14px; }
.faq details { grid-column: 2; }
.faq summary { font-size: 18px; }
@media (max-width: 760px) {
  .guide, .faq { grid-template-columns: 100%; }
  .headline { font-size: clamp(30px, 8.6vw, 48px); }
  .preview { margin-top: 48px; max-height: 350px; overflow: hidden; mask-image: linear-gradient(black 86%, transparent); }
  .sample { width: min(95%, 284px); }
  .faq { margin-top: 44px; padding-top: 12px; border: none; }
  .faq details { grid-column: 1; }
}
</style>
