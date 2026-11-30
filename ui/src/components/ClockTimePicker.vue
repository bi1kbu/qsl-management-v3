<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{
  modelValue?: string | null
  label: string
  help?: string
  required?: boolean
  disabled?: boolean
  minuteOnly?: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()
const minutes = computed(() => props.modelValue?.slice(0, 5) ?? '')
const seconds = computed(() => props.modelValue?.slice(6) ?? '')
const secondOptions = [
  { label: '未记录', value: '' },
  ...Array.from({ length: 60 }, (_, index) => {
    const value = String(index).padStart(2, '0')
    return { label: value, value }
  }),
]

function changeMinutes(value: unknown) {
  const time = typeof value === 'string' ? value.slice(0, 5) : ''
  if (time === minutes.value) return
  emit(
    'update:modelValue',
    time && !props.minuteOnly && seconds.value ? `${time}:${seconds.value}` : time,
  )
}

function changeSeconds(value: unknown) {
  if (!minutes.value || typeof value !== 'string' || value === seconds.value) return
  emit('update:modelValue', value ? `${minutes.value}:${value}` : minutes.value)
}
</script>

<template>
  <div
    class="qsl-min-w-0"
    :class="{ 'qsl-grid qsl-gap-3 sm:qsl-grid-cols-[minmax(0,1fr)_8rem]': !minuteOnly }"
  >
    <FormKit
      outer-class="!qsl-py-0"
      :model-value="minutes"
      type="time"
      step="60"
      :label="label"
      :help="help"
      :required="required"
      :disabled="disabled"
      :delay="0"
      @update:model-value="changeMinutes"
    />
    <FormKit
      v-if="!minuteOnly"
      outer-class="!qsl-py-0"
      :model-value="seconds"
      type="select"
      label="秒（选填）"
      :aria-label="`${label} · 秒（选填）`"
      :options="secondOptions"
      :disabled="disabled || !minutes"
      :delay="0"
      @update:model-value="changeSeconds"
    />
  </div>
</template>
