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
    <VDescriptionItem label="卡款编号" :content="card.cardDesignId" />
    <VDescriptionItem label="状态" :content="cardStageText(card)" />
    <VDescriptionItem
      v-if="card.type === 'EYEBALL_OFFLINE' && card.handover"
      label="面交状态"
      :content="handoverStatusText(card.handover.status)"
    />
    <VDescriptionItem
      label="软删除"
      :content="card.deleted ? '是；软删除本身不释放库存或结束关联' : '否'"
    />
    <VDescriptionItem
      label="创建"
      :content="`${card.createdBy} · ${displayTimeText(displayInstant(card.createdAt, timeZone))}`"
    />
    <VDescriptionItem
      label="最近业务修改"
      :content="`${card.updatedBy} · ${displayTimeText(displayInstant(card.updatedAt, timeZone))}`"
    />
    <template v-if="card.production">
      <VDescriptionItem label="制作方式" :content="productionMethodText(card.production.method)" />
      <VDescriptionItem label="确认人" :content="card.production.actor ?? '未记录'" />
      <VDescriptionItem
        label="确认完成时间"
        :content="
          card.production.at
            ? displayTimeText(displayInstant(card.production.at, timeZone))
            : '未记录'
        "
      />
    </template>
    <template v-if="card.voiding">
      <VDescriptionItem label="作废原因" :content="card.voiding.reason" />
      <VDescriptionItem label="作废人" :content="card.voiding.actor" />
      <VDescriptionItem
        label="作废时间"
        :content="displayTimeText(displayInstant(card.voiding.at, timeZone))"
      />
      <VDescriptionItem
        label="作废耗用"
        content="旧卡仍计入耗用，当前来源及来物关联已结束；另建卡会另占一张。"
      />
    </template>
  </VDescription>
</template>
