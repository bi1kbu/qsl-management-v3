<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import type { RouteLocationRaw } from 'vue-router'

defineProps<{ active: boolean; disabled?: boolean; route?: RouteLocationRaw }>()
defineEmits<{ 'update:active': [active: boolean] }>()
</script>

<template>
  <VButton
    class="qsl-list-filter-toggle"
    :aria-pressed="active"
    :disabled="disabled"
    :route="route"
    @click="$emit('update:active', !active)"
  >
    <slot />
  </VButton>
</template>

<style scoped>
.qsl-list-filter-toggle[aria-pressed='true'] {
  @apply !qsl-bg-blue-100;
}

.qsl-list-filter-toggle[aria-pressed='true']:not(:disabled):hover {
  opacity: 1;
}

.qsl-list-filter-toggle:focus-visible {
  @apply qsl-outline qsl-outline-2 qsl-outline-offset-2;
}
</style>
