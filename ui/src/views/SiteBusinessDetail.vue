<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, type Qso, type RequestFailure } from '../api'
import { cardApi, type Card } from '../card-api'
import { cardSummary } from '../card-presentation'
import { parcelApi } from '../parcel-api'
import { parcelReceiptText, parcelStageText } from '../parcel-presentation'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import CardHandoverPanel from '../components/CardHandoverPanel.vue'
import CardStatusDetails from '../components/CardStatusDetails.vue'
import CardSnapshotDetails from '../components/CardSnapshotDetails.vue'
import CardReceivedLinks from '../components/CardReceivedLinks.vue'
import QsoDetails from '../components/QsoDetails.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  resource: 'Qso' | 'Card'
  instances: Awaited<ReturnType<typeof api.instances>>
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const callsignId = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const objectId = computed(() =>
  String(props.resource === 'Qso' ? route.params.qsoId : route.params.cardId),
)
const instance = computed(() =>
  props.instances.items.find((item) => item.callsignId === callsignId.value),
)
const qso = useScopedRequest<Qso>()
const card = useScopedRequest<Card>()
const delivery = useScopedRequest<Awaited<ReturnType<typeof parcelApi.forCard>>>()
const failure = computed(() => (props.resource === 'Qso' ? qso.failure.value : card.failure.value))
async function load() {
  qso.clear()
  card.clear()
  delivery.clear()
  if (!instance.value) return
  const selectedCallsignId = callsignId.value
  const selectedObjectId = objectId.value
  if (props.resource === 'Qso') await qso.run(() => api.qso(selectedCallsignId, selectedObjectId))
  else {
    const current = await card.run(() => cardApi.card(selectedCallsignId, selectedObjectId))
    if (current && current.type !== 'EYEBALL_OFFLINE')
      await delivery.run(() => parcelApi.forCard(selectedCallsignId, selectedObjectId))
  }
}
watch([callsignId, objectId, () => props.resource], load, { immediate: true })
watch([failure, delivery.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})
const businessRoute = computed(() => ({
  name: props.resource === 'Qso' ? 'QslQsoDetail' : 'QslCardDetail',
  params: props.resource === 'Qso' ? { qsoId: objectId.value } : { cardId: objectId.value },
  query: { callsignId: callsignId.value },
}))
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!instance" :closable="false" type="warning" title="请核对要查看的呼号实例" />
    <template v-else>
      <p class="qsl-text-sm qsl-text-gray-600">
        {{ instance.callsign }} · {{ callsignId }} · 只读核查
      </p>
      <VAlert
        v-if="instance.blocked"
        :closable="false"
        type="warning"
        title="实例已封锁"
        description="超管可核查业务及审计，普通业务写入仍暂停。"
      />
      <RequestState
        :loading="qso.loading.value || card.loading.value"
        :failure="failure"
        @retry="load"
      />
      <template v-if="qso.data.value || card.data.value">
        <VButton :route="businessRoute">前往业务详情</VButton>
        <VCard v-if="qso.data.value" title="通联事实"><QsoDetails :qso="qso.data.value" /></VCard>
        <template v-if="card.data.value">
          <VCard title="卡片状态"><CardStatusDetails :card="cardSummary(card.data.value)" /></VCard>
          <CardSnapshotDetails :card="card.data.value" />
          <CardReceivedLinks
            :callsign-id="callsignId"
            :card-id="card.data.value.cardId"
            :refresh-token="card.data.value.version"
            @access-denied="emit('access-denied', $event)"
          />
          <CardHandoverPanel
            v-if="card.data.value.type === 'EYEBALL_OFFLINE'"
            :instance="instance"
            :card="card.data.value"
            :actions="undefined"
            :disabled="true"
          />
          <VCard v-else title="寄送与收件">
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
                <p class="qsl-mb-3 qsl-break-all qsl-text-xs qsl-text-gray-500">
                  包裹 ID：{{ delivery.data.value.parcel.parcelId }}
                </p>
                <VButton
                  :route="{
                    name: 'QslParcelDetail',
                    params: { parcelId: delivery.data.value.parcel.parcelId },
                    query: { callsignId },
                  }"
                  >前往业务包裹详情</VButton
                >
              </template>
              <p v-else class="qsl-text-sm qsl-text-gray-600">当前没有关联包裹。</p>
            </template>
          </VCard>
        </template>
        <AuditObjectPanel
          :callsign-id="callsignId"
          :resource="resource"
          :object-id="objectId"
          :can-read="instance.permissions.readAudit"
        />
      </template>
    </template>
    <VButton
      :route="{ name: resource === 'Qso' ? 'QslSiteQsos' : 'QslSiteCards', query: route.query }"
      >返回分呼号记录</VButton
    >
  </div>
</template>
