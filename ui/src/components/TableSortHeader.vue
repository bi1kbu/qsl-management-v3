<script setup lang="ts">
import type { OrderDirection } from '../table-order'

defineProps<{ label: string; direction?: OrderDirection; disabled?: boolean }>()
const emit = defineEmits<{ sort: [direction: OrderDirection] }>()
</script>

<template>
  <th
    scope="col"
    :aria-sort="direction === 'ASC' ? 'ascending' : direction === 'DESC' ? 'descending' : undefined"
  >
    <button
      type="button"
      class="qsl-inline-flex qsl-items-center qsl-gap-1 qsl-rounded qsl-text-left hover:qsl-underline focus-visible:qsl-outline disabled:qsl-cursor-default"
      :aria-label="`${label}，按${direction === 'ASC' ? '降序' : '升序'}排列`"
      :disabled="disabled"
      @click="emit('sort', direction === 'ASC' ? 'DESC' : 'ASC')"
    >
      {{ label }}
      <span aria-hidden="true">{{
        direction === 'ASC' ? '↑' : direction === 'DESC' ? '↓' : '↕'
      }}</span>
    </button>
  </th>
</template>
