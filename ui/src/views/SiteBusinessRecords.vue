<script setup lang="ts">
import { VAlert, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, type QsoPage, type RequestFailure } from '../api'
import { cardApi, type CardListItem, type Page } from '../card-api'
import CardTable from '../components/CardTable.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import QsoTable from '../components/QsoTable.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import { qsoOrderFromQuery, type QsoOrder } from '../qso-query'
import { orderDirection, type OrderDirection } from '../table-order'

const props = defineProps<{
  resource: 'Qso' | 'Card'
  instances: Awaited<ReturnType<typeof api.instances>>
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const id = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const instance = computed(() => props.instances.items.find((item) => item.callsignId === id.value))
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const deleted = computed(() => props.resource === 'Card' && route.query.deleted === 'true')
const qsoOrder = computed(() => qsoOrderFromQuery(route.query))
const idOrder = computed(() => orderDirection(route.query.idOrder))
function sortQsos(order: QsoOrder) {
  void router.push({ query: { ...route.query, ...order, page: '1' } })
}
function sortCards(direction: OrderDirection) {
  void router.push({ query: { ...route.query, idOrder: direction, page: '1' } })
}
const qsos = useScopedRequest<QsoPage>()
const cards = useScopedRequest<Page<CardListItem>>()
const result = computed(() => (props.resource === 'Qso' ? qsos.data.value : cards.data.value))
const failure = computed(() =>
  props.resource === 'Qso' ? qsos.failure.value : cards.failure.value,
)
const loading = computed(() => qsos.loading.value || cards.loading.value)
async function load() {
  qsos.clear()
  cards.clear()
  if (!instance.value) return
  if (props.resource === 'Qso') await qsos.run(() => api.qsos(id.value, page.value, qsoOrder.value))
  else
    await cards.run(() =>
      deleted.value
        ? cardApi.deletedCards(id.value, page.value, { idOrder: idOrder.value })
        : cardApi.cards(id.value, page.value, { idOrder: idOrder.value }),
    )
}
watch([id, page, deleted, idOrder, () => qsoOrder.value.sortBy, () => qsoOrder.value.order], load, {
  immediate: true,
})
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function selectInstance(event: Event) {
  return router.push({ query: { callsignId: (event.target as HTMLSelectElement).value } })
}
function turnPage(value: number) {
  return router.push({ query: { ...route.query, page: value } })
}
function selectDeleted(event: Event) {
  return router.push({
    query: {
      callsignId: id.value,
      ...((event.target as HTMLInputElement).checked ? { deleted: 'true' } : {}),
    },
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VCard
      :title="`${instance ? `${instance.callsign} · ` : ''}${resource === 'Qso' ? '通联记录' : deleted ? '已软删除卡片' : '卡片纪录'}`"
      :body-class="['!qsl-p-0']"
    >
      <ListFilterBar>
        <label class="qsl-block qsl-max-w-xl qsl-min-w-0">
          <span class="qsl-mb-2 qsl-block qsl-text-sm qsl-font-medium qsl-text-gray-700"
            >筛选呼号实例</span
          >
          <select
            :value="id"
            class="qsl-h-9 qsl-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm"
            @change="selectInstance"
          >
            <option value="">请选择要核查的实例</option>
            <option v-if="id && !instance" :value="id">所请求的实例：{{ id }}</option>
            <option v-for="item in instances.items" :key="item.callsignId" :value="item.callsignId">
              {{ item.callsign }} · {{ item.callsignId }} ·
              {{ displayTimeText(displayInstant(item.createdAt, timeZone)) }}
            </option>
          </select>
        </label>
        <label
          v-if="instance && resource === 'Card'"
          class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
        >
          <input type="checkbox" :checked="deleted" @change="selectDeleted" />已软删除
        </label>
      </ListFilterBar>
      <p class="qsl-p-4 qsl-text-xs qsl-text-gray-500">
        此筛选独立于 QSL 管理的当前实例。这里只核查业务记录；需修改时从详情跳转原业务页。
      </p>
      <VEmpty
        v-if="!id"
        title="请选择呼号实例"
        message="同名呼号也按独立实例 ID 分开查询，不自动合并。"
      />
      <VAlert
        v-else-if="!instance"
        :closable="false"
        type="warning"
        title="此实例尚不能查询业务记录"
        description="请核对实例 ID 和创建状态。创建未完成实例的操作记录仍可在全站系统日志中查询。"
      />
      <template v-else>
        <RequestState :loading="loading" :failure="failure" @retry="load" />
        <VEmpty
          v-if="result && !result.items.length"
          title="此页没有业务记录"
          message="可调整实例、页码或卡片列表范围。"
        />
        <QsoTable
          v-if="qsos.data.value?.items.length"
          :items="qsos.data.value.items"
          :page="page"
          detail-route="QslSiteQsoDetail"
          :order="qsoOrder"
          :busy="loading"
          @sort="sortQsos"
        />
        <CardTable
          v-if="cards.data.value?.items.length"
          :items="cards.data.value.items"
          :page="page"
          :deleted="deleted"
          detail-route="QslSiteCardDetail"
          sortable
          :id-order="idOrder"
          @sort="sortCards"
        />
      </template>
      <template v-if="result" #footer>
        <ListPagination :page="page" :size="result.size" :total="result.total" @change="turnPage" />
      </template>
    </VCard>
  </div>
</template>
