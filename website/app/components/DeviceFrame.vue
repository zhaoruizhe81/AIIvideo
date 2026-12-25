<script setup lang="ts">
defineProps<{ screen: string, alt: string, eager?: boolean }>()
</script>

<template>
  <div class="device">
    <img :src="`/cinema/${screen}.jpg`" :alt="alt" width="600" height="1246" :loading="eager ? 'eager' : 'lazy'" draggable="false">
  </div>
</template>

<style scoped>
.device {
  position: relative; aspect-ratio: 620 / 1266; border-radius: 13% / 6.4%;
  padding: 0; background: linear-gradient(112deg,#6c6763 1%,#ede4d8 7%,#27242a 32%,#8e9095 52%,#282a31 74%,#c4c5c9 93%,#37363c);
  box-shadow: 1px 1px 0 #0e0c0a, 3px 3px 0 #3f4045, 4px 5px 0 #1e1f21, 0 34px 56px #0008, 0 4px 10px #0006;
}
.device::before { content: ''; position: absolute; inset: .45% .94%; border-radius: 12.35% / 6.1%; background: #070809; }
img { position: absolute; inset: 1.4% 2.8%; width: 94.4%; height: 97.2%; border-radius: 10.65% / 5.25%; object-fit: cover; }
.device::after { content: ''; position: absolute; inset: 0; border-radius: inherit; background: linear-gradient(124deg,#fff2,transparent 36%); pointer-events: none; }
</style>
