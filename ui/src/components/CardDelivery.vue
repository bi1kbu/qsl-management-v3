<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import type { CardActions, CardSummary } from '../card-api'
import { parcelApi } from '../parcel-api'
import { cardActionVisible } from '../card-presentation'
import { parcelStageText, parcelReceiptText } from '../parcel-presentation'
import RequestState from './RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  instance: CallsignInstance
  card: CardSummary
  actions: CardActions | undefined
  refreshToken: number
  disabled: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const delivery = useScopedRequest<Awaited<ReturnType<typeof parcelApi.forCard>>>()
const load = () => {
  if (props.card.type === 'EYEBALL_OFFLINE') {
    delivery.clear()
    return
  }
  return delivery.run(() => parcelApi.forCard(props.instance.callsignId, props.card.cardId))
}
watch(() => [props.card.cardId, props.card.version, props.refreshToken], load, { immediate: true })
watch(delivery.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
</script>

<template>
  <VCard v-if="card.type !== 'EYEBALL_OFFLINE'" title="寄送与收件">
    <RequestState
      :loading="delivery.loading.value"
      :failure="delivery.failure.value"
      @retry="load"
    />
    <template v-if="delivery.data.value">
      <template v-if="delivery.data.value.parcel">
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          {{ parcelStageText(delivery.data.value.parcel) }} ·
          {{ parcelReceiptText(delivery.data.value.parcel) }}
        </p>
        <VButton
          :route="{
            name: 'QslParcelDetail',
            params: { parcelId: delivery.data.value.parcel.parcelId },
            query: { callsignId: instance.callsignId },
          }"
          >查看包裹</VButton
        >
      </template>
      <template v-else>
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          {{ actions?.returnPending ? '退回处理中，寄送关系待任务完成后确认' : '尚未入包' }}
        </p>
        <VButton
          v-if="cardActionVisible(instance.permissions, actions, 'PACK', card.version)"
          :disabled="disabled"
          :route="{
            name: 'QslParcelCreate',
            query: { callsignId: instance.callsignId, cardId: card.cardId },
          }"
          >打包此卡片</VButton
        >
      </template>
    </template>
  </VCard>
</template>
