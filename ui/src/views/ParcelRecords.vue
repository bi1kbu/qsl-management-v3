<script setup lang="ts">
import ListCardHeader from '../components/ListCardHeader.vue'
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, reactive, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import type { Page } from '../card-api'
import { parcelApi, type ParcelSummary } from '../parcel-api'
import { parcelFilters, parcelListQuery } from '../parcel-navigation'
import { parcelStageText, parcelReceiptText } from '../parcel-presentation'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{
  instance?: CallsignInstance
  instances?: CallsignInstance[]
  crossInstance?: boolean
}>()
const route = useRoute()
const router = useRouter()
const scopeId = computed(() => (props.crossInstance ? undefined : props.instance?.callsignId))
const filters = reactive({
  senderId: '',
  recipientCallsign: '',
  route: '',
  dispatched: '',
  received: '',
  from: '',
  to: '',
})
const listName = computed(() => (props.crossInstance ? 'QslCrossParcels' : 'QslParcels'))
function filter() {
  router.push({
    query: {
      ...(scopeId.value ? { callsignId: scopeId.value } : {}),
      ...Object.fromEntries(Object.entries(filters).filter(([, value]) => value)),
      ...(pending.value ? { pending: 'true' } : {}),
    },
  })
}
watch(
  () => route.query,
  (query) => {
    for (const key of Object.keys(filters) as (keyof typeof filters)[])
      filters[key] = typeof query[key] === 'string' ? query[key] : ''
  },
  { immediate: true },
)
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const pending = computed(() => route.query.pending === 'true')
const parcels = useScopedRequest<Page<ParcelSummary>>()
const { timeZone } = useTimeDisplay()
const load = () =>
  parcels.run(() =>
    parcelApi.list(
      scopeId.value,
      page.value,
      pending.value,
      parcelFilters(route.query, props.crossInstance),
    ),
  )
watch(() => [scopeId.value, route.query], load, { immediate: true })
watch(parcels.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function turnPage(value: number) {
  router.push({ query: { ...parcelListQuery(route.query, scopeId.value), page: value } })
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader :title="pending ? '待处理包裹' : '包裹投递'">
        <form class="qsl-list-toolbar" @submit.prevent="filter">
          <FormKit
            v-if="crossInstance"
            v-model="filters.senderId"
            type="select"
            label="寄件实例"
            :options="[
              { label: '全部可见实例', value: '' },
              ...(instances || []).map((item) => ({
                label: item.callsign,
                value: item.callsignId,
              })),
            ]"
            :delay="0"
          />
          <FormKit
            v-model="filters.recipientCallsign"
            type="text"
            label="接收主呼号（精确）"
            :delay="0"
          />
          <FormKit
            v-model="filters.route"
            type="select"
            label="路线"
            :options="[
              { label: '全部', value: '' },
              { label: '个人直邮', value: 'DIRECT' },
              { label: '卡片局中转', value: 'BUREAU' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="filters.dispatched"
            type="select"
            label="投递状态"
            :options="[
              { label: '全部', value: '' },
              { label: '待投递', value: 'false' },
              { label: '已投递', value: 'true' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="filters.received"
            type="select"
            label="可见组收件状态"
            :options="[
              { label: '全部', value: '' },
              { label: '未确认', value: 'NONE' },
              { label: '部分确认', value: 'PARTIAL' },
              { label: '全部确认', value: 'ALL' },
            ]"
            :delay="0"
          />
          <FormKit
            v-model="filters.from"
            type="date"
            label="创建日期起（UTC）"
            :delay="0"
          /><FormKit v-model="filters.to" type="date" label="创建日期止（UTC）" :delay="0" />
          <VButton @click="filter">查询</VButton>
          <VButton
            size="sm"
            :route="{
              name: listName,
              query: {
                ...parcelListQuery(route.query, scopeId),
                page: 1,
                pending: pending ? undefined : 'true',
              },
            }"
            >{{ pending ? '全部包裹' : '待处理' }}</VButton
          >
          <VButton
            v-if="crossInstance || instance?.permissions.canContinueCards"
            type="secondary"
            size="sm"
            :route="{
              name: crossInstance ? 'QslCrossParcelCreate' : 'QslParcelCreate',
              query: scopeId ? { callsignId: scopeId } : {},
            }"
            >卡片打包</VButton
          >
        </form>
      </ListCardHeader>
    </template>

    <RequestState :loading="parcels.loading.value" :failure="parcels.failure.value" @retry="load" />
    <template v-if="parcels.data.value">
      <VEmpty
        v-if="!parcels.data.value.items.length"
        :title="pending ? '没有待处理包裹' : '此页没有包裹'"
        :message="
          pending
            ? '此列表显示待补审计或退回未完成的包裹。'
            : '已制卡后可在卡片打包中核对收件资料，建立直邮或卡片局中转包裹。'
        "
      />
      <div v-else class="qsl-overflow-x-auto">
        <table class="qsl-w-full qsl-min-w-[680px] qsl-border-collapse qsl-text-left qsl-text-xs">
          <thead class="qsl-border-b qsl-bg-gray-50 qsl-text-gray-500">
            <tr>
              <th class="qsl-px-4 qsl-py-3">包裹 / 接收主呼号</th>
              <th class="qsl-px-4 qsl-py-3">投递</th>
              <th class="qsl-px-4 qsl-py-3">收件确认</th>
              <th class="qsl-px-4 qsl-py-3">操作</th>
            </tr>
          </thead>
          <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
            <tr v-for="parcel in parcels.data.value.items" :key="parcel.parcelId">
              <td class="qsl-px-4 qsl-py-3">
                <p>{{ parcel.groups.map((group) => group.recipientCallsign).join('、') }}</p>
                <p class="qsl-mt-1 qsl-break-all qsl-text-gray-500">{{ parcel.parcelId }}</p>
                <p class="qsl-text-gray-500">
                  {{ parcel.route === 'BUREAU' ? '卡片局中转' : '个人直邮'
                  }}<span v-if="parcel.partial"> · 仅显示本实例范围</span>
                </p>
                <p v-if="parcel.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td class="qsl-px-4 qsl-py-3">
                {{ parcelStageText(parcel) }}
                <p v-if="parcel.dispatch">
                  {{ displayTimeText(displayInstant(parcel.dispatch.at, timeZone)) }}
                </p>
              </td>
              <td class="qsl-px-4 qsl-py-3">
                {{ parcelReceiptText(parcel) }}
              </td>
              <td class="qsl-px-4 qsl-py-3">
                <RouterLink
                  class="qsl-underline"
                  :to="{
                    name: crossInstance ? 'QslCrossParcelDetail' : 'QslParcelDetail',
                    params: { parcelId: parcel.parcelId },
                    query: parcelListQuery(route.query, scopeId),
                  }"
                  >查看</RouterLink
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
    <template v-if="parcels.data.value" #footer>
      <ListPagination
        :page="page"
        :size="parcels.data.value.size"
        :total="parcels.data.value.total"
        @change="turnPage"
      />
    </template>
  </VCard>
</template>
