<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { EyeballFields } from '../eyeball-api'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
defineProps<{ fields: EyeballFields }>()
const { timeZone } = useTimeDisplay()
</script>
<template>
  <VDescription>
    <VDescriptionItem label="我方完整呼号" :content="fields.stationCallsign ?? '未记录'" />
    <VDescriptionItem label="对方完整呼号" :content="fields.call ?? '未记录'" />
    <VDescriptionItem
      label="交换时间"
      :content="displayTimeText(displayQsoTime(fields.exchangeDate, fields.exchangeTime, timeZone))"
    />
    <VDescriptionItem label="我方 QTH（中文）" :content="fields.myCity || '未填写'" />
    <VDescriptionItem label="我方 QTH（英文）" :content="fields.myCityIntl || '未填写'" />
    <VDescriptionItem v-if="fields.location" label="交换地点原文" :content="fields.location" />
    <VDescriptionItem label="卡面留言" :content="fields.message || '未填写'" />
  </VDescription>
</template>
