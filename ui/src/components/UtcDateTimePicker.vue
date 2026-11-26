<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{
  modelValue?: string | null
  label: string
  help?: string
  minutePrecision?: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()
const localValue = computed(() => props.modelValue?.replace(/Z$/, '') ?? '')
const pickerValue = computed(() => localValue.value.slice(0, props.minutePrecision ? 16 : 19))
const fraction = computed(() => localValue.value.split('.')[1] ?? '')

function withSeconds(value: string) {
  return value.length === 16 ? `${value}:00` : value
}

function changeTime(value: unknown) {
  const input = typeof value === 'string' ? value : ''
  const next = props.minutePrecision ? input.slice(0, 16) : input
  // Browsers can serialize zero seconds as a minute value. Keep the original fraction on re-emission.
  if (withSeconds(next) === withSeconds(pickerValue.value)) return
  emit(
    'update:modelValue',
    next && fraction.value && !props.minutePrecision
      ? `${withSeconds(next)}.${fraction.value}`
      : next,
  )
}

function changeFraction(value: unknown) {
  if (!pickerValue.value || typeof value !== 'string' || value === fraction.value) return
  const time = withSeconds(pickerValue.value)
  emit('update:modelValue', value ? `${time}.${value}` : time)
}
</script>

<template>
  <div class="qsl-min-w-0">
    <FormKit
      outer-class="!qsl-py-0"
      :model-value="pickerValue"
      type="datetime-local"
      :step="minutePrecision ? 60 : 1"
      :label="label"
      :help="help"
      :delay="0"
      @update:model-value="changeTime"
    />
    <FormKit
      v-if="!minutePrecision && pickerValue"
      outer-class="!qsl-py-0"
      :model-value="fraction"
      type="text"
      inputmode="numeric"
      maxlength="9"
      :label="`${label} · 小数秒（选填）`"
      help="仅填小数点后的数字，最多 9 位。"
      :delay="0"
      @update:model-value="changeFraction"
    />
  </div>
</template>
