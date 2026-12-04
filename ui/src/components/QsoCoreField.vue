<script setup lang="ts">
import { computed } from 'vue'
import type { ContestPresetField } from '../activity-api'
import type { QsoInput } from '../api'
import { contestCoreInput, entryTimeMinutes } from '../activity-form-defaults'
import { contestInputHint, contestOptions } from '../contest-entry-fields'
import type { SystemPresetKey } from '../contest-preset-form'
import ClockTimePicker from './ClockTimePicker.vue'
import QsoModeInput from './QsoModeInput.vue'

const form = defineModel<QsoInput>({ required: true })
const props = defineProps<{
  fieldKey: SystemPresetKey
  rule?: ContestPresetField
  allowIncomplete: boolean
  disabled: boolean
  newEntry?: boolean
  readonlyCall?: boolean
  modeCatalog?: Record<string, string[]>
  showSubmode?: boolean
}>()
const contestDateOptions = computed(() =>
  contestOptions(props.rule, form.value.qsoDate.replace(/-/g, '')),
)
const contestTimeOptions = computed(() => {
  const current = form.value.timeOn.replace(/:/g, '')
  const options = contestOptions(props.rule, current)
  if (!options) return undefined
  const minutes = new Map<string, (typeof options)[number]>()
  for (const option of options) {
    const label = entryTimeMinutes(option.value) || option.label
    // A stored choice keeps its original value when other options share its minute.
    if (!minutes.has(label) || option.value === current) minutes.set(label, { ...option, label })
  }
  return [...minutes.values()]
})

function contestFieldProps(current: string, required = false) {
  const field = props.rule
  if (!field) return {}
  const options = contestOptions(field, current)
  const help = contestInputHint(field)
  const requiredHere = required || field.required
  return {
    label: `${field.name}${requiredHere ? ' *' : ''}`,
    required: requiredHere,
    ...(options ? { type: 'select', options } : {}),
    ...(field.maxLength == null ? {} : { maxlength: field.maxLength }),
    ...(help ? { help } : {}),
  }
}

function utcLabel(label: string) {
  return `${props.rule?.name ?? label}（UTC）${props.allowIncomplete ? '' : '*'}`
}

function chooseUtc(key: 'QSO_DATE' | 'TIME_ON', value: unknown) {
  const display = contestCoreInput(key, typeof value === 'string' ? value : '')
  if (key === 'QSO_DATE') form.value.qsoDate = display
  else form.value.timeOn = display
}
</script>

<template>
  <template v-if="fieldKey === 'CALL'">
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.call"
      :readonly="readonlyCall"
      type="text"
      :label="`对方完整呼号${allowIncomplete ? '' : ' *'}`"
      :required="!allowIncomplete"
      maxlength="64"
      :delay="0"
      placeholder="例如 BA1ABC/P"
      v-bind="contestFieldProps(form.call, !allowIncomplete)"
    />
  </template>
  <template v-else-if="fieldKey === 'QSO_DATE'">
    <FormKit
      v-if="contestDateOptions"
      outer-class="!qsl-py-0"
      :model-value="form.qsoDate.replace(/-/g, '')"
      type="select"
      :label="utcLabel('通联日期')"
      :options="contestDateOptions"
      :required="!allowIncomplete"
      :delay="0"
      @update:model-value="chooseUtc('QSO_DATE', $event)"
    />
    <FormKit
      v-else
      outer-class="!qsl-py-0"
      v-model="form.qsoDate"
      type="date"
      :label="utcLabel('通联日期')"
      :required="!allowIncomplete"
      :delay="0"
      :help="contestInputHint(rule) || '录入始终使用 UTC；页面时间显示开关只影响已保存时间的展示。'"
    />
  </template>
  <template v-else-if="fieldKey === 'TIME_ON'">
    <FormKit
      v-if="contestTimeOptions"
      outer-class="!qsl-py-0"
      :model-value="form.timeOn.replace(/:/g, '')"
      type="select"
      :label="utcLabel('开始时间')"
      :options="contestTimeOptions"
      :required="!allowIncomplete"
      :delay="0"
      @update:model-value="chooseUtc('TIME_ON', $event)"
    />
    <ClockTimePicker
      v-else
      v-model="form.timeOn"
      minute-only
      :label="utcLabel('开始时间')"
      :help="contestInputHint(rule)"
      :required="!allowIncomplete"
      :disabled="disabled"
    />
  </template>
  <template v-else-if="fieldKey === 'MODE'">
    <div class="qsl-space-y-2">
      <QsoModeInput
        v-model="form.mode"
        :mode-catalog="modeCatalog"
        :rule="rule"
        :required="!allowIncomplete"
        :allow-incomplete="allowIncomplete"
        :disabled="disabled"
      />
      <QsoModeInput
        v-if="showSubmode"
        :model-value="form.details?.submode ?? ''"
        :mode-catalog="modeCatalog"
        :parent-mode="form.mode"
        :disabled="disabled"
        @update:model-value="form.details = { ...form.details, submode: $event }"
      />
    </div>
  </template>
  <template v-else-if="fieldKey === 'FREQ'">
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.freq"
      type="text"
      :label="newEntry ? '频率（MHz） *' : '频率（MHz）'"
      :required="newEntry && !allowIncomplete"
      inputmode="decimal"
      :delay="0"
      placeholder="例如 14.250"
      help="输入 MHz 频率，匹配唯一波段时自动填入。"
      v-bind="contestFieldProps(form.freq, newEntry && !allowIncomplete)"
    />
  </template>
</template>
