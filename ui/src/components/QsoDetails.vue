<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { Qso } from '../api'
import QsoFacts from './QsoFacts.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ qso: Qso }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <QsoFacts :qso="qso" />
  <VDescription>
    <VDescriptionItem label="QSO ID" :content="qso.qsoId" />
    <VDescriptionItem label="所属实例 ID" :content="qso.callsignId" />
    <VDescriptionItem label="活动 ID" :content="qso.activityId" />
    <VDescriptionItem label="记录中的活动名称" :content="qso.activityName || '未记录'" />
    <VDescriptionItem
      label="创建"
      :content="`${qso.createdBy} · ${displayTimeText(displayInstant(qso.createdAt, timeZone))}`"
    />
    <VDescriptionItem
      label="最后修改"
      :content="`${qso.updatedBy} · ${displayTimeText(displayInstant(qso.updatedAt, timeZone))}`"
    />
  </VDescription>
</template>
