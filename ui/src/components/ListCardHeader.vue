<script setup lang="ts">
defineProps<{ title: string }>()
</script>

<template>
  <div class="qsl-list-header">
    <div class="card-header-title qsl-max-w-full qsl-break-words !qsl-p-0">{{ title }}</div>
    <div v-if="$slots.default" class="qsl-list-toolbar qsl-flex-auto">
      <slot />
    </div>
  </div>
</template>
