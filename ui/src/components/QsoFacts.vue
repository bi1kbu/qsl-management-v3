<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { QsoSnapshot } from '../card-api'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ qso: QsoSnapshot }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <VDescription>
    <VDescriptionItem
      label="开始时间"
      :content="displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone))"
    />
    <VDescriptionItem label="我方完整呼号" :content="qso.stationCallsign" />
    <VDescriptionItem label="对方完整呼号" :content="qso.call" />
    <VDescriptionItem label="模式" :content="qso.mode" />
    <VDescriptionItem label="波段" :content="qso.band || '未知'" />
    <VDescriptionItem label="频率" :content="qso.freq ? `${qso.freq} MHz` : '未知'" />
    <VDescriptionItem label="我方通联地点（城市）" :content="qso.myCity || '未知'" />
    <VDescriptionItem label="我方网格" :content="qso.myGridsquare || '未知'" />
    <VDescriptionItem label="对方通联地点" :content="qso.qth || '未知'" />
    <VDescriptionItem label="对方网格" :content="qso.gridsquare || '未知'" />
    <VDescriptionItem label="对方邮寄地址"
      ><span class="qsl-whitespace-pre-line qsl-break-words">{{
        qso.address || '未知'
      }}</span></VDescriptionItem
    >
  </VDescription>
</template>
