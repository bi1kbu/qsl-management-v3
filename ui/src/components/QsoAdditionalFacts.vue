<script setup lang="ts">
import { VCard, VDescription, VDescriptionItem } from '@halo-dev/components'
import { computed } from 'vue'
import type { QsoDetailsInput } from '../qso-details'
import { qsoDetailFields } from '../qso-details'
import { displayQsoEndTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{
  details: QsoDetailsInput | null | undefined
  startDate?: string | null
  startTime?: string | null
}>()
const { timeZone } = useTimeDisplay()
const intlKeys = new Set([
  'qthIntl',
  'addressIntl',
  'myCityIntl',
  'myRigIntl',
  'myAntennaIntl',
  'rigIntl',
  'nameIntl',
  'commentIntl',
  'notesIntl',
  'qslmsgIntl',
])
const ordinaryFields = computed(() =>
  qsoDetailFields
    .filter((field) => !intlKeys.has(field.key))
    .flatMap((field) => {
      const value = props.details?.[field.key]?.trim()
      return value ? [{ ...field, value }] : []
    }),
)
const internationalFields = computed(() =>
  qsoDetailFields
    .filter((field) => intlKeys.has(field.key))
    .flatMap((field) => {
      const value = props.details?.[field.key]?.trim()
      return value ? [{ ...field, value }] : []
    }),
)
const displayedEndTime = computed(() =>
  displayQsoEndTime(
    props.startDate,
    props.startTime,
    props.details?.qsoDateOff ?? undefined,
    props.details?.timeOff ?? undefined,
    timeZone.value,
  ),
)

function displayValue(key: string, value: string): string {
  if (key === 'freqRx') return `${value} MHz`
  if (key === 'age') return `${value} 岁`
  if (['myAntennaLength', 'myFeedlineLength', 'antennaLength', 'feedlineLength'].includes(key)) {
    return `${value} 米`
  }
  return value
}
</script>

<template>
  <VCard v-if="ordinaryFields.length || internationalFields.length" title="通联扩展资料">
    <template v-if="ordinaryFields.length">
      <h3 class="qsl-mb-2 qsl-font-medium">普通资料</h3>
      <VDescription>
        <VDescriptionItem
          v-if="displayedEndTime"
          label="结束时间（时区换算）"
          :content="displayTimeText(displayedEndTime.value)"
        />
        <VDescriptionItem
          v-for="field in ordinaryFields"
          :key="field.key"
          :label="field.label"
          :content="displayValue(field.key, field.value)"
        />
      </VDescription>
      <p v-if="displayedEndTime?.dateInferred" class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
        原记录未提供结束日期，此处按 ADIF 不足 24 小时语义推算显示；原 UTC 字段保持不变。
      </p>
    </template>
    <template v-if="internationalFields.length">
      <h3 class="qsl-mb-2 qsl-mt-4 qsl-font-medium">国际来源字段</h3>
      <VDescription>
        <VDescriptionItem
          v-for="field in internationalFields"
          :key="field.key"
          :label="field.label"
          :content="field.value"
        />
      </VDescription>
    </template>
  </VCard>
</template>
