<script setup lang="ts">
import type { NuxtError } from '#app'
defineProps<{ error: NuxtError }>()
</script>
<template>
  <main class="frame subpage">
    <h1 class="headline">{{ error.statusCode === 404 ? '找不到这个页面' : '页面暂时无法打开' }}</h1>
    <button class="pill mt-10" @click="clearError({ redirect: '/' })">返回 AIIvideo 首页</button>
  </main>
</template>
