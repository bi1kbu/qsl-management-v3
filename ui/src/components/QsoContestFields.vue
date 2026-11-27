<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import type { ContestPresetField } from '../activity-api'
import { contestOptions, contestInputHint } from '../contest-entry-fields'

const values = defineModel<Record<string, string>>({ required: true })
defineProps<{ fields: readonly ContestPresetField[]; disabled: boolean }>()

function change(key: string, value: unknown) {
  values.value = { ...values.value, [key]: typeof value === 'string' ? value : '' }
}
</script>

<template>
  <VCard title="竞赛字段">
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <FormKit
        v-for="field in fields"
        :key="field.adifKey"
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
    </fieldset>
  </VCard>
</template>
