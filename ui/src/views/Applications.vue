<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { orderDirection, type OrderDirection } from '../table-order'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import {
  applicationApi,
  applicationFilters,
  applicationKinds,
  applicationRoutes,
  applicationStates,
} from '../application-api'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance; eyeballOnly?: boolean }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const order = computed(() => orderDirection(route.query.order) ?? 'DESC')
function sortRows(next: OrderDirection) {
  void router.push({ query: { ...route.query, order: next, page: '1' } })
}
const { timeZone } = useTimeDisplay()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const filters = computed(() =>
  applicationFilters({ ...route.query, ...(props.eyeballOnly ? { kind: 'EYEBALL' } : {}) }),
)
const draft = ref({ call: '', kind: '', state: '' })
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    (props.instance.blocked && props.instance.permissions.readAudit),
)
const { data, loading, failure, run, clear } =
  useScopedRequest<Awaited<ReturnType<typeof applicationApi.list>>>()
watch(
  filters,
  (value) => {
    draft.value = { call: value.call || '', kind: value.kind || '', state: value.state || '' }
  },
  { immediate: true },
)
function load() {
  if (!canRead.value) {
    clear()
    return
  }
  return run(() =>
    applicationApi.list(props.instance.callsignId, page.value, filters.value, order.value),
  )
}
watch([() => props.instance.callsignId, page, filters, canRead, order], load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function search() {
  void router.push({
    query: {
      callsignId: props.instance.callsignId,
      ...applicationFilters(draft.value),
      order: order.value,
    },
  })
}
function turnPage(value: number) {
  void router.push({
    query: {
      callsignId: props.instance.callsignId,
      ...filters.value,
      page: value,
      order: order.value,
    },
  })
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader :title="eyeballOnly ? '线上换卡审核' : '申请列表'">
        <form class="qsl-list-toolbar" @submit.prevent="search">
          <HeaderSearchField
            v-model="draft.call"
            label="按申请人呼号查询"
            placeholder="输入申请人呼号（精确）"
            maxlength="64"
          />
          <VButton :disabled="!canRead" @click="search">查询申请</VButton>
        </form>
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="search">
        <FormKit
          v-if="!eyeballOnly"
          v-model="draft.kind"
          type="select"
          label="申请类型"
          :options="[
            { label: '全部类型', value: '' },
            ...Object.entries(applicationKinds).map(([value, label]) => ({ value, label })),
          ]"
          :delay="0"
        />
        <FormKit
          v-model="draft.state"
          type="select"
          label="申请状态"
          :options="[
            { label: '全部状态', value: '' },
            ...Object.entries(applicationStates).map(([value, label]) => ({ value, label })),
          ]"
          :delay="0"
        />
        <button type="submit" class="btn btn-md btn-default" :disabled="!canRead">应用筛选</button>
        <VButton @click="router.push({ query: { callsignId: instance.callsignId } })"
          >清空筛选</VButton
        >
        <VButton :disabled="loading || !canRead" @click="load">刷新</VButton>
      </form>
    </ListFilterBar>
    <VAlert
      v-if="!canRead"
      type="warning"
      :closable="false"
      title="无权查看申请"
      description="申请资料需要当前实例的卡片业务操作权限。"
    />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="!data.items.length"
        :title="data.total ? '当前页没有申请' : '暂无符合条件的申请'"
        message="可调整类型、状态或申请人呼号后重新查询。"
      >
        <template v-if="data.total" #actions
          ><VButton @click="turnPage(1)">返回第一页</VButton></template
        >
      </VEmpty>
      <div v-else class="qsl-table-scroll">
        <table class="qsl-data-table qsl-min-w-[760px]">
          <thead>
            <tr>
              <th scope="col">申请人</th>
              <th scope="col">类型 / 寄送</th>
              <TableSortHeader label="提交时间" :direction="order" @sort="sortRows" />
              <th scope="col">状态</th>
              <th scope="col">选择项数</th>
              <th scope="col">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in data.items" :key="item.id">
              <td>
                <strong>{{ item.call }}</strong>
                <p class="qsl-text-xs qsl-text-gray-500">{{ item.stationCallsign }}</p>
              </td>
              <td>
                {{ applicationKinds[item.kind] }}
                <p class="qsl-text-xs qsl-text-gray-500">{{ applicationRoutes[item.route] }}</p>
              </td>
              <td>
                {{
                  item.submittedAt
                    ? displayTimeText(displayInstant(item.submittedAt, timeZone))
                    : '未记录'
                }}
              </td>
              <td>
                {{ applicationStates[item.state] }}
                <p
                  v-if="item.preparationPending || item.auditPending"
                  class="qsl-text-xs qsl-text-amber-700"
                >
                  {{ item.preparationPending ? '受理待继续' : '审计待完成' }}
                </p>
              </td>
              <td>{{ item.selectionCount }}</td>
              <td>
                <VButton
                  size="xs"
                  :route="{
                    name: eyeballOnly ? 'QslEyeballApplicationDetail' : 'QslApplicationDetail',
                    params: { applicationId: item.id },
                    query: { callsignId: instance.callsignId },
                  }"
                  >查看申请</VButton
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <ListPagination
        :page="page"
        :size="data.size"
        :total="data.total"
        :disabled="loading"
        @change="turnPage"
      />
    </template>
  </VCard>
</template>
