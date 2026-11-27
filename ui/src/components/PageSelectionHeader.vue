<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{
  ids: readonly string[]
  selected: readonly string[]
  disabled?: boolean
  label?: string
}>()
const emit = defineEmits<{ change: [checked: boolean] }>()
const count = computed(() => props.ids.filter((id) => props.selected.includes(id)).length)
const allSelected = computed(() => props.ids.length > 0 && count.value === props.ids.length)
const partiallySelected = computed(() => count.value > 0 && count.value < props.ids.length)

function selectPage(event: Event) {
  if (!(event.currentTarget instanceof HTMLInputElement)) return
  // 批量上限可能拒绝本次全选，此时复选框应继续反映实际选择。
  event.currentTarget.checked = allSelected.value
  event.currentTarget.indeterminate = partiallySelected.value
  emit('change', !allSelected.value)
}
</script>

<template>
  <th scope="col">
    <label class="qsl-inline-flex qsl-items-center qsl-gap-1.5 qsl-whitespace-nowrap">
      <input
        type="checkbox"
        :checked="allSelected"
        :indeterminate.prop="partiallySelected"
        :disabled="disabled || !ids.length"
        @change="selectPage"
      />
      {{ label ?? '全选本页' }}
    </label>
  </th>
</template>
