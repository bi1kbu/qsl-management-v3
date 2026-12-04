<script setup lang="ts">
import { computed, useId } from 'vue'
import type { ContestPresetField } from '../activity-api'
import { contestInputHint, contestOptions } from '../contest-entry-fields'

const value = defineModel<string>({ required: true })
const props = defineProps<{
  modeCatalog?: Record<string, string[]>
  parentMode?: string
  rule?: ContestPresetField
  required?: boolean
  disabled: boolean
  allowIncomplete?: boolean
}>()
const listId = useId()
const isSubmode = computed(() => props.parentMode !== undefined)
const parent = computed(() => props.parentMode?.trim().toUpperCase() ?? '')
const catalogChoices = computed(() =>
  isSubmode.value
    ? (props.modeCatalog?.[parent.value] ?? [])
    : Object.keys(props.modeCatalog ?? {}),
)
const options = computed(() => {
  const configured = contestOptions(props.rule, value.value)
  if (!configured || !props.modeCatalog) return configured
  return configured.filter(
    (option) =>
      !option.value ||
      option.value === value.value ||
      catalogChoices.value.includes(option.value.toUpperCase()),
  )
})
const requiredHere = computed(() => Boolean(props.required || props.rule?.required))
const label = computed(
  () =>
    `${props.rule?.name || (isSubmode.value ? '子模式' : '模式')}${requiredHere.value ? ' *' : ''}`,
)
const help = computed(() => {
  if (isSubmode.value && props.modeCatalog?.[parent.value] !== undefined) {
    if (value.value.trim() && !catalogChoices.value.includes(value.value.trim().toUpperCase()))
      return '当前子模式与所选模式不匹配，请重新选择或清空子模式。'
    if (!catalogChoices.value.length) return '所选模式没有 ADIF 子模式。'
  }
  return (
    contestInputHint(props.rule) ||
    (!isSubmode.value && props.allowIncomplete
      ? '已有历史模式可保留；新填或更改请使用正式 MODE 值。'
      : undefined)
  )
})
</script>

<template>
  <FormKit
    v-model="value"
    outer-class="!qsl-py-0"
    :type="options ? 'select' : 'text'"
    :label="label"
    :required="requiredHere"
    :disabled="disabled"
    :maxlength="rule?.maxLength ?? 32"
    :options="options"
    :list="!options && catalogChoices.length ? listId : undefined"
    autocomplete="off"
    :delay="0"
    :placeholder="isSubmode ? (parent ? undefined : '请先填写模式') : '例如 SSB、CW、FT8'"
    :help="help"
  />
  <datalist v-if="!options && catalogChoices.length" :id="listId">
    <option v-for="choice in catalogChoices" :key="choice" :value="choice" />
  </datalist>
</template>
