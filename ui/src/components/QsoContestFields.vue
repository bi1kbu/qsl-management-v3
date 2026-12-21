<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import { computed } from 'vue'
import type { ActivityCandidates, ContestPresetField } from '../activity-api'
import { presetFieldRows } from '../activity-field-layout'
import type { ReferenceField } from '../api'
import { contestOptions, contestInputHint } from '../contest-entry-fields'
import { isSystemPresetKey, type SystemPresetKey } from '../contest-preset-form'
import QsoReferenceField from './QsoReferenceField.vue'
import QsoModeInput from './QsoModeInput.vue'
import QsoPowerField from './QsoPowerField.vue'

const values = defineModel<Record<string, string>>({ required: true })
defineSlots<{ 'system-field'(props: { fieldKey: SystemPresetKey }): unknown }>()
const props = defineProps<{
  fields: readonly ContestPresetField[]
  disabled: boolean
  title: string
  call: string
  subject: string
  referenceEnabled: boolean
  activityCandidates?: ActivityCandidates
  mode: string
  modeCatalog?: Record<string, string[]>
}>()
const references = new Map<
  string,
  { field: Exclude<ReferenceField, 'FEEDLINE'>; modelsOnly?: boolean }
>([
  ['QTH', { field: 'QTH' }],
  ['GRIDSQUARE', { field: 'GRID' }],
  ['MY_RIG', { field: 'RIG', modelsOnly: true }],
  ['RIG', { field: 'RIG' }],
  ['MY_ANTENNA', { field: 'ANTENNA', modelsOnly: true }],
  ['ANTENNA', { field: 'ANTENNA' }],
])
const activityKeys = new Map<string, keyof ActivityCandidates>([
  ['MY_CITY', 'cities'],
  ['MY_GRIDSQUARE', 'gridsquares'],
  ['MY_RIG', 'rigs'],
  ['MY_ANTENNA', 'antennas'],
  ['TX_PWR', 'powers'],
])

function reference(field: ContestPresetField) {
  return props.referenceEnabled && field.type === 'TEXT' ? references.get(field.adifKey) : undefined
}

function activityValues(field: ContestPresetField) {
  const key = activityKeys.get(field.adifKey)
  if (!key || !props.activityCandidates || !['TEXT', 'NUMBER', 'INTEGER'].includes(field.type))
    return undefined
  return props.activityCandidates[key]
}

function candidateOptions(values: string[]) {
  return [
    { label: '选择活动候选…', value: '' },
    ...values.map((value) => ({ label: value, value })),
  ]
}

const columnSpans = {
  '1': 'sm:qsl-col-span-12',
  '1/2': 'sm:qsl-col-span-6',
  '1/3': 'sm:qsl-col-span-4',
  '1/4': 'sm:qsl-col-span-3',
} as const
const rows = computed(() =>
  presetFieldRows(props.fields).map(({ row, fields }) => ({
    row,
    fields: fields.map((field) => ({
      field,
      reference: reference(field),
      candidates: activityValues(field),
    })),
  })),
)

function change(key: string, value: unknown) {
  values.value = { ...values.value, [key]: typeof value === 'string' ? value : '' }
}
</script>

<template>
  <VCard :title="title">
    <fieldset :disabled="disabled" class="qsl-space-y-4">
      <div
        v-for="row in rows"
        :key="row.row ?? 'auto'"
        class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-12"
      >
        <div
          v-for="{ field, reference, candidates } in row.fields"
          :key="field.adifKey"
          class="qsl-min-w-0 qsl-space-y-2"
          :class="columnSpans[field.width ?? '1/2']"
        >
          <slot
            v-if="isSystemPresetKey(field.adifKey)"
            name="system-field"
            :field-key="field.adifKey"
          />
          <QsoModeInput
            v-else-if="field.adifKey === 'SUBMODE'"
            :model-value="values.SUBMODE ?? ''"
            :mode-catalog="modeCatalog"
            :parent-mode="mode"
            :rule="field"
            :disabled="disabled"
            @update:model-value="change(field.adifKey, $event)"
          />
          <QsoPowerField
            v-else-if="
              (field.adifKey === 'TX_PWR' || field.adifKey === 'RX_PWR') &&
              (field.type === 'NUMBER' || field.type === 'TEXT') &&
              field.min == null &&
              field.max == null
            "
            :model-value="values[field.adifKey] ?? ''"
            :label="field.name"
            :maxlength="field.maxLength ?? undefined"
            :help="contestInputHint(field)"
            :required="field.required"
            :disabled="disabled"
            @update:model-value="change(field.adifKey, $event)"
          />
          <QsoReferenceField
            v-else-if="reference"
            v-bind="reference"
            :model-value="values[field.adifKey] ?? ''"
            :label="`${field.name}${field.required ? ' *' : ''}`"
            :maxlength="field.maxLength ?? (field.adifKey === 'GRIDSQUARE' ? 8 : 500)"
            :help="contestInputHint(field)"
            :required="field.required"
            :call="call"
            :subject="subject"
            :disabled="disabled"
            :enabled="referenceEnabled"
            :activity-options="candidates"
            @update:model-value="change(field.adifKey, $event)"
          />
          <FormKit
            v-else
            :model-value="values[field.adifKey] ?? ''"
            :type="field.type === 'CHOICE' || field.type === 'BOOLEAN' ? 'select' : 'text'"
            :label="`${field.name}${field.required ? ' *' : ''}`"
            :options="contestOptions(field, values[field.adifKey] ?? '')"
            :maxlength="field.maxLength ?? 500"
            :inputmode="field.type === 'INTEGER' || field.type === 'NUMBER' ? 'decimal' : undefined"
            :help="contestInputHint(field)"
            :required="field.required"
            :delay="0"
            outer-class="!qsl-py-0"
            @update:model-value="change(field.adifKey, $event)"
          />
          <FormKit
            v-if="!reference && candidates?.length"
            :model-value="''"
            type="select"
            :label="`活动${field.name}候选`"
            :options="candidateOptions(candidates)"
            :disabled="disabled"
            :delay="0"
            @update:model-value="$event && change(field.adifKey, $event)"
          />
        </div>
      </div>
    </fieldset>
  </VCard>
</template>
