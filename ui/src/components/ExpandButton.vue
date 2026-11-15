<script setup lang="ts">
import { IconArrowRight } from '@halo-dev/components'

defineProps<{ open: boolean; label: string; controls?: string }>()
defineEmits<{ toggle: [] }>()
</script>

<template>
  <button
    type="button"
    class="qsl-expand-button"
    :class="{ 'qsl-expand-icon': !$slots.default }"
    :aria-expanded="open"
    :aria-controls="open ? controls : undefined"
    :aria-label="`${open ? '收起' : '展开'} ${label}`"
    :title="open ? '收起' : '展开'"
    @click="$emit('toggle')"
  >
    <IconArrowRight aria-hidden="true" class="qsl-shrink-0" :class="{ 'qsl-rotate-90': open }" />
    <slot />
  </button>
</template>

<style scoped>
.qsl-expand-button {
  @apply qsl-inline-flex qsl-min-h-7 qsl-max-w-full qsl-items-center qsl-gap-1 qsl-rounded qsl-text-left qsl-text-sm qsl-text-gray-600 hover:qsl-bg-gray-100 focus-visible:qsl-outline focus-visible:qsl-outline-2 focus-visible:qsl-outline-offset-2;
}

.qsl-expand-icon {
  @apply qsl-h-7 qsl-w-7 qsl-shrink-0 qsl-justify-center;
}
</style>
