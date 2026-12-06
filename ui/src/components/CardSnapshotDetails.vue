<script setup lang="ts">
import { VCard, VDescription, VDescriptionItem } from '@halo-dev/components'
import type { Card } from '../card-api'
import EyeballFacts from './EyeballFacts.vue'
import ImagePreview from './ImagePreview.vue'
import QsoFacts from './QsoFacts.vue'
import QsoIncompleteNotice from './QsoIncompleteNotice.vue'
import { cardTypeText } from '../card-presentation'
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
        label="删除"
        :content="`${card.deletion.actor} · ${displayTimeText(displayInstant(card.deletion.at, timeZone))}`"
      />
    </VDescription>
  </VCard>
  <VCard title="这张卡的卡款图片">
    <ImagePreview :image="card.image" :alt="`${card.designName} · 卡片图片`" />
  </VCard>
  <p class="qsl-text-xs qsl-text-gray-500">以下是这张卡的制卡资料，更正只影响此卡。</p>
  <VCard v-if="card.eyeball" :title="`${cardTypeText(card.type)}卡面内容`">
    <VDescription>
      <VDescriptionItem
        label="建卡时的换卡活动"
        :content="card.eyeball.activity?.name || '未记录'"
      />
      <VDescriptionItem
        v-if="card.eyeball.kind === 'OFFLINE'"
        label="交换场合名称"
        :content="card.eyeball.occasion || '未记录'"
      />
    </VDescription>
    <EyeballFacts :fields="card.eyeball.fields" />
    <VDescription v-if="card.eyeball.exchangeId"
      ><VDescriptionItem label="来源登记 ID" :content="card.eyeball.exchangeId"
    /></VDescription>
    <p
      v-if="card.eyeball.exchangeId && !card.currentExchangeId"
      class="qsl-mt-3 qsl-text-xs qsl-text-gray-500"
    >
      此卡当前已解除与交换登记的关联，原卡面内容保留。
    </p>
  </VCard>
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
      <VDescriptionItem label="制卡时的活动名称" :content="qso.activityName || '未记录'" />
    </VDescription>
  </VCard>
</template>
