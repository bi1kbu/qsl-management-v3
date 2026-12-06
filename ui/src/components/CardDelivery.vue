<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { useRoute } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import type { CardActions, CardSummary } from '../card-api'
import { parcelApi } from '../parcel-api'
import { cardActionVisible, postalDeliveryText } from '../card-presentation'
import { parcelStageText, parcelCardReceiptText } from '../parcel-presentation'
import RequestState from './RequestState.vue'
import CardPostalDelivery from './CardPostalDelivery.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  instance: CallsignInstance
  card: CardSummary
  actions: CardActions | undefined
  refreshToken: number
  disabled: boolean
}>()
const emit = defineEmits<{
  refresh: [failure?: RequestFailure]
  busy: [value: boolean]
  'access-denied': [failure: RequestFailure]
}>()
const delivery = useScopedRequest<Awaited<ReturnType<typeof parcelApi.forCard>>>()
const route = useRoute()
const eyePage = computed(() => route.name === 'QslEyeballCardDetail')
const parcelDetailName = computed(() =>
  eyePage.value ? 'QslEyeballParcelDetail' : 'QslParcelDetail',
)
const postalStatus = computed(() => {
  const card = props.card
  if (card.voiding) return '此卡已作废，寄送历史保留。'
  if (card.auditPending && card.postalDelivery) return '原次寄送记录已保存，卡片操作审计待完成'
  const history = delivery.data.value?.history ?? []
  if (card.handover?.status === 'HANDED_OVER')
    return card.postalDelivery || history.length ? '此前的寄送记录见下方。' : '暂无寄送记录。'
  if (
    history.some((parcel) =>
      parcel.recalls.some((item) => item.cardId === card.cardId && !item.cancellation),
    )
  )
    return '已取回待重寄'
  return card.postalDelivery ? postalDeliveryText(card.postalDelivery) : '当前尚未入包'
})
const load = () =>
  delivery.run(() => parcelApi.forCard(props.instance.callsignId, props.card.cardId))
watch(() => [props.card.cardId, props.card.version, props.refreshToken], load, { immediate: true })
</script>

<template>
  <VCard title="寄送与收件">
    <RequestState
      :loading="delivery.loading.value"
      :failure="delivery.failure.value"
      @retry="load"
    />
    <template v-if="delivery.data.value">
      <template v-if="delivery.data.value.parcel">
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
          {{ parcelStageText(delivery.data.value.parcel) }} ·
          {{ parcelCardReceiptText(delivery.data.value.parcel, card.cardId) }}
        </p>
        <VButton
          :route="{
            name: parcelDetailName,
            params: { parcelId: delivery.data.value.parcel.parcelId },
            query: { callsignId: instance.callsignId },
          }"
          >查看包裹</VButton
        >
      </template>
      <template v-else>
        <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">{{ postalStatus }}</p>
        <VButton
          v-if="cardActionVisible(instance.permissions, actions, 'PACK', card.version)"
          :disabled="disabled"
          :route="{
            name: eyePage ? 'QslEyeballPacking' : 'QslParcelCreate',
            query: { callsignId: instance.callsignId, cardId: card.cardId },
          }"
          >打包此卡片</VButton
        >
      </template>
      <CardPostalDelivery
        v-if="card.postalDelivery"
        :instance="instance"
        :card="card"
        :actions="actions"
        :disabled="disabled"
        @refresh="emit('refresh', $event)"
        @busy="emit('busy', $event)"
        @access-denied="emit('access-denied', $event)"
      />
      <div v-if="delivery.data.value.history.length" class="qsl-mt-4 qsl-border-t qsl-pt-3">
        <p class="qsl-mb-2 qsl-text-sm qsl-font-medium">历史寄送与入包记录</p>
        <ul class="qsl-space-y-2 qsl-text-sm">
          <li v-for="parcel in delivery.data.value.history" :key="parcel.parcelId">
            <VButton
              size="sm"
              :route="{
                name: parcelDetailName,
                params: { parcelId: parcel.parcelId },
                query: { callsignId: instance.callsignId },
              }"
              >{{ parcel.parcelId }}</VButton
            >
            <p class="qsl-mt-1 qsl-text-gray-600">
              {{ parcelStageText(parcel) }} ·
              {{
                parcel.groups.some((group) => group.cardIds.includes(card.cardId))
                  ? parcelCardReceiptText(parcel, card.cardId)
                  : '已移出本包裹'
              }}<span
                v-if="
                  parcel.recalls.some(
                    (recall) => recall.cardId === card.cardId && !recall.cancellation,
                  )
                "
              >
                · 已登记取回</span
              >
            </p>
          </li>
        </ul>
      </div>
    </template>
  </VCard>
</template>
