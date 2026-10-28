<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { CardSummary } from '../card-api'
import { cardStageText, cardTypeText, productionMethodText } from '../card-presentation'
import { handoverStatusText } from '../handover-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ card: CardSummary }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <VDescription>
    <VDescriptionItem label="卡片类型" :content="cardTypeText(card.type)" />
    <VDescriptionItem label="卡片编号" :content="card.cardId" />
    <VDescriptionItem label="卡款" :content="card.designName" />
    <VDescriptionItem label="状态" :content="cardStageText(card)" />
    <VDescriptionItem
      v-if="card.type === 'EYEBALL_OFFLINE' && card.handover"
      label="面交状态"
      :content="handoverStatusText(card.handover.status)"
    />
    <VDescriptionItem
      label="软删除"
      :content="card.deleted ? '是；未释放时仍占用库存和来源关联' : '否'"
    />
    <VDescriptionItem label="批次 ID" :content="card.batchId" />
    <VDescriptionItem
      label="创建"
      :content="`${card.createdBy} · ${displayTimeText(displayInstant(card.createdAt, timeZone))}`"
    />
    <VDescriptionItem
      label="最近业务修改"
      :content="`${card.updatedBy} · ${displayTimeText(displayInstant(card.updatedAt, timeZone))}`"
    />
    <template v-if="card.production">
      <VDescriptionItem
        label="最近一次制作方式"
        :content="productionMethodText(card.production.method)"
      />
      <VDescriptionItem label="确认人" :content="card.production.actor" />
      <VDescriptionItem
        label="最近一次确认完成时间"
        :content="displayTimeText(displayInstant(card.production.at, timeZone))"
      />
    </template>
  </VDescription>
</template>
