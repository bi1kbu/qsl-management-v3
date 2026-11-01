<script setup lang="ts">
import { VAlert, VButton, VCard, VDescription, VDescriptionItem } from '@halo-dev/components'
import { watch } from 'vue'
import type { RequestFailure } from '../api'
import { eyeballApi, type GivingFact, type EyeballCardSummary } from '../eyeball-api'
import { ownGivingConflict } from '../eyeball-presentation'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'
const props = defineProps<{ callsignId: string; exchangeId: string; ownGiving: GivingFact }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const summary = useScopedRequest<EyeballCardSummary>()
const load = () => summary.run(() => eyeballApi.cardSummary(props.callsignId, props.exchangeId))
watch([() => props.callsignId, () => props.exchangeId], load, { immediate: true })
watch(summary.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>
<template>
  <VCard title="我方具体卡片面交汇总">
    <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
      以下按本登记的具体卡片逐张计数，包含已软删除但未释放的卡片。历史给卡声明与对方给卡事实分别保留，不覆盖这些数量。
    </p>
    <RequestState :loading="summary.loading.value" :failure="summary.failure.value" @retry="load" />
    <template v-if="summary.data.value">
      <VDescription>
        <VDescriptionItem
          label="未释放实物（含作废耗用）"
          :content="String(summary.data.value.unreleased)"
        />
        <VDescriptionItem label="未面交" :content="String(summary.data.value.notHandedOver)" />
        <VDescriptionItem label="已面交" :content="String(summary.data.value.handedOver)" />
        <VDescriptionItem label="面交状态未知" :content="String(summary.data.value.unknown)" />
        <VDescriptionItem label="已作废（保留耗用）" :content="String(summary.data.value.voided)" />
        <VDescriptionItem label="已释放（历史）" :content="String(summary.data.value.released)" />
      </VDescription>
      <VAlert
        v-if="ownGivingConflict(ownGiving, summary.data.value.handedOver)"
        class="qsl-mt-3"
        type="warning"
        :closable="false"
        title="历史声明与具体卡片事实需要核对"
        description="登记声明我方未给卡，但已有具体卡片确认面交。请人工核对登记与各卡记录；系统不会自动覆盖任何一方。"
      />
    </template>
    <VButton class="qsl-mt-3" :disabled="summary.loading.value" @click="load">刷新逐卡汇总</VButton>
  </VCard>
</template>
