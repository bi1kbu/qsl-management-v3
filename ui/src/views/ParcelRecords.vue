<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { orderDirection, type OrderDirection } from '../table-order'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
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
  eyeballOnly?: boolean
}>()
const route = useRoute()
const router = useRouter()
const order = computed(() => orderDirection(route.query.idOrder))
function sortRows(next: OrderDirection) {
  void router.push({ query: { ...route.query, idOrder: next, page: '1' } })
}
const scopeId = computed(() => (props.crossInstance ? undefined : props.instance?.callsignId))
const filters = reactive({
  keyword: '',
  senderId: '',
  recipientCallsign: '',
  route: '',
  dispatched: '',
  received: '',
  from: '',
  to: '',
})
const listName = computed(() =>
  props.crossInstance ? 'QslCrossParcels' : props.eyeballOnly ? 'QslEyeballParcels' : 'QslParcels',
)
const createName = computed(() =>
  props.crossInstance
    ? 'QslCrossParcelCreate'
    : props.eyeballOnly
      ? 'QslEyeballPacking'
      : 'QslParcelCreate',
)
const detailName = computed(() =>
  props.crossInstance
    ? 'QslCrossParcelDetail'
    : props.eyeballOnly
      ? 'QslEyeballParcelDetail'
      : 'QslParcelDetail',
)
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
      { ...parcelFilters(route.query, props.crossInstance), eyeballOnly: props.eyeballOnly },
      order.value,
    ),
  )
watch(() => [scopeId.value, props.eyeballOnly, route.query], load, { immediate: true })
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
      <ListCardHeader :title="pending ? '待处理包裹' : eyeballOnly ? '眼球卡包裹投递' : '包裹投递'">
        <form class="qsl-list-toolbar" @submit.prevent="filter">
          <HeaderSearchField v-model="filters.keyword" label="搜索收件呼号" maxlength="253" />
          <VButton @click="filter">查询</VButton>
          <VButton
            v-if="crossInstance || instance?.permissions.canContinueCards"
            type="secondary"
            :route="{
              name: createName,
              query: scopeId ? { callsignId: scopeId } : {},
            }"
            >卡片打包</VButton
          >
        </form>
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="filter">
        <FormKit
          v-model="filters.recipientCallsign"
          type="text"
          label="收件呼号（精确）"
          :delay="0"
        />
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
        <FormKit v-model="filters.from" type="date" label="创建日期起（UTC）" :delay="0" />
        <FormKit v-model="filters.to" type="date" label="创建日期止（UTC）" :delay="0" />
        <button type="submit" class="btn btn-md btn-default">应用筛选</button>
        <VButton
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
      </form>
    </ListFilterBar>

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
      <div v-else class="qsl-table-scroll">
        <table class="qsl-data-table qsl-min-w-[680px]">
          <thead>
            <tr>
              <TableSortHeader label="包裹编号 / 收件呼号" :direction="order" @sort="sortRows" />
              <th>投递</th>
              <th>收件确认</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="parcel in parcels.data.value.items" :key="parcel.parcelId">
              <td>
                <p>{{ parcel.groups.map((group) => group.recipientCallsign).join('、') }}</p>
                <p class="qsl-mt-1 qsl-break-all qsl-text-gray-500">{{ parcel.parcelId }}</p>
                <p class="qsl-text-gray-500">
                  {{ parcel.route === 'BUREAU' ? '卡片局中转' : '个人直邮'
                  }}<span v-if="parcel.partial"> · 仅显示本实例范围</span>
                </p>
                <p v-if="parcel.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td>
                {{ parcelStageText(parcel) }}
                <p v-if="parcel.dispatch">
                  {{ displayTimeText(displayInstant(parcel.dispatch.at, timeZone)) }}
                </p>
              </td>
              <td>
                {{ parcelReceiptText(parcel) }}
              </td>
              <td>
                <RouterLink
                  class="qsl-underline"
                  :to="{
                    name: detailName,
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
