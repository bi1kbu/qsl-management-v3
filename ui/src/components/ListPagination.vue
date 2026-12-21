<script setup lang="ts">
import { VPagination } from '@halo-dev/components'

defineProps<{ page: number; size: number; total: number; disabled?: boolean }>()
defineEmits<{ change: [page: number] }>()
</script>

<template>
  <fieldset class="qsl-pagination" :disabled="disabled">
    <VPagination
      :page="page"
      :size="size"
      :total="total"
      :size-options="[size]"
      page-label="页"
      size-label="条 / 页"
      :total-label="`共 ${total} 条`"
      @update:page="(value) => !disabled && $emit('change', value)"
    />
  </fieldset>
</template>
