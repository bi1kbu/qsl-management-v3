<script setup lang="ts">
import { computed } from 'vue'
import { powerLevel, powerLevels, formatPower } from '../power'
import QsoReferenceField from './QsoReferenceField.vue'

const value = defineModel<string>({ required: true })
const props = defineProps<{
  label: string
  disabled: boolean
  call?: string
  subject?: string
  referenceEnabled?: boolean
  maxlength?: number
  required?: boolean
  help?: string
}>()
const level = computed(() => powerLevel(value.value))
const label = computed(() => props.label.replace(/（W）$/, '') + (props.required ? ' *' : ''))
const choices = [
  { value: 'W', label: 'W' },
  ...powerLevels.map((value) => ({ value, label: formatPower(value) })),
]

function choose(unit: string) {
  if (props.disabled || unit === (level.value ?? 'W')) return
  // Switching back to watts must not invent a wattage for an existing level.
  value.value = unit === 'W' ? '' : unit
}
</script>

<template>
  <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
    <div v-if="!level" class="qsl-min-w-0 qsl-flex-1 qsl-basis-24">
      <QsoReferenceField
        v-if="referenceEnabled"
        v-model="value"
        :label="label"
        field="POWER"
        :call="call ?? ''"
        :subject="subject ?? ''"
        :disabled="disabled"
        :enabled="true"
        :maxlength="maxlength"
        :required="required"
        :help="help"
      />
      <FormKit
        v-else
        v-model="value"
        outer-class="!qsl-py-0"
        type="text"
        inputmode="decimal"
        :label="label"
        :disabled="disabled"
        :maxlength="maxlength"
        :required="required"
        :help="help"
        :delay="0"
      />
    </div>
    <div :class="level ? 'qsl-w-full' : 'qsl-w-24'">
      <FormKit
        :model-value="level ?? 'W'"
        outer-class="!qsl-py-0"
        type="select"
        :label="level ? label : '单位或档位'"
        :aria-label="`${label}单位或档位`"
        :options="choices"
        :disabled="disabled"
        :delay="0"
        @update:model-value="choose"
      />
    </div>
  </div>
</template>
