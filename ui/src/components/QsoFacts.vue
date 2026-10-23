<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { QsoSnapshot } from '../card-api'
import QsoAdditionalFacts from './QsoAdditionalFacts.vue'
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
    <VDescriptionItem label="我方完整呼号" :content="qso.stationCallsign || '未知'" />
    <VDescriptionItem label="对方完整呼号" :content="qso.call || '未知'" />
    <VDescriptionItem label="对方共享档案主体" :content="qso.callSubject || '未知'" />
    <VDescriptionItem label="模式" :content="qso.mode || '未知'" />
    <VDescriptionItem label="波段" :content="qso.band || '未知'" />
    <VDescriptionItem label="频率" :content="qso.freq ? `${qso.freq} MHz` : '未知'" />
    <VDescriptionItem label="我方通联地点（城市）" :content="qso.myCity || '未知'" />
    <VDescriptionItem label="我方网格" :content="qso.myGridsquare || '未知'" />
    <VDescriptionItem label="对方通联地点" :content="qso.qth || '未知'" />
    <VDescriptionItem label="对方网格" :content="qso.gridsquare || '未知'" />
    <VDescriptionItem label="我方设备" :content="qso.myRig || '未知'" />
    <VDescriptionItem label="对方设备" :content="qso.rig || '未知'" />
    <VDescriptionItem label="我方天线" :content="qso.myAntenna || '未知'" />
    <VDescriptionItem label="对方天线" :content="qso.antenna || '未知'" />
    <VDescriptionItem label="我方馈线" :content="qso.myFeedline || '未知'" />
    <VDescriptionItem label="对方馈线" :content="qso.feedline || '未知'" />
    <VDescriptionItem
      label="我方发射功率"
      :content="qso.txPwr != null && qso.txPwr !== '' ? `${qso.txPwr} W` : '未知'"
    />
    <VDescriptionItem
      label="对方发射功率"
      :content="qso.rxPwr != null && qso.rxPwr !== '' ? `${qso.rxPwr} W` : '未知'"
    />
    <VDescriptionItem label="对方邮寄地址"
      ><span class="qsl-whitespace-pre-line qsl-break-words">{{
        qso.address || '未知'
      }}</span></VDescriptionItem
    >
  </VDescription>
  <QsoAdditionalFacts :details="qso.details" :start-date="qso.qsoDate" :start-time="qso.timeOn" />
</template>
