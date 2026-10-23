<script setup lang="ts">
import { VCard, VDescription, VDescriptionItem } from '@halo-dev/components'
import type { Card } from '../card-api'
import ImagePreview from './ImagePreview.vue'
import QsoFacts from './QsoFacts.vue'
import QsoIncompleteNotice from './QsoIncompleteNotice.vue'
import { qsoToForm } from '../qso-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ card: Card }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <VCard v-if="card.release || card.deletion" title="办理历史">
    <VDescription>
      <VDescriptionItem
        v-if="card.release"
        label="释放"
        :content="`${card.release.actor} · ${displayTimeText(displayInstant(card.release.at, timeZone))}`"
      />
      <VDescriptionItem
        v-if="card.deletion"
        label="软删除"
        :content="`${card.deletion.actor} · ${displayTimeText(displayInstant(card.deletion.at, timeZone))}`"
      />
    </VDescription>
  </VCard>
  <VCard title="卡款图片快照">
    <ImagePreview :image="card.image" :alt="`${card.designName} · 卡片图片`" />
    <p v-if="card.image" class="qsl-mt-3 qsl-break-all qsl-text-xs qsl-text-gray-500">
      保存的图片路径：{{ card.image.path }}
    </p>
  </VCard>
  <p class="qsl-text-xs qsl-text-gray-500">
    以下是这张卡独立保存的制卡内容，更正不回写原始通联。查看不会再次占用库存，也不会标记完成制卡。
  </p>
  <VCard
    v-for="qso in card.qsoSnapshots"
    :key="qso.qsoId"
    :title="`通联内容 · ${qso.call || '未知'}`"
  >
    <QsoIncompleteNotice :input="qsoToForm(qso)" />
    <QsoFacts :qso="qso" />
    <VDescription>
      <VDescriptionItem label="原始 QSO ID" :content="qso.qsoId" />
      <VDescriptionItem label="活动 ID" :content="qso.activityId" />
      <VDescriptionItem label="活动名称快照" :content="qso.activityName || '未记录'" />
    </VDescription>
  </VCard>
</template>
