<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { orderDirection, type OrderDirection } from '../table-order'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, reactive, ref, shallowRef, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { receivedApi, type ReceivedSummary } from '../received-api'
import type { Page } from '../card-api'
import { canReadDeletedReceived, receivedSourceText, receivedTypeText } from '../received-form'
import {
  receivedListQuery,
  receivedFiltersFromQuery,
  receivedFiltersQuery,
  receivedFilterError,
} from '../received-navigation'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import RecordExportButton from '../components/RecordExportButton.vue'
import PageSelectionHeader from '../components/PageSelectionHeader.vue'
import ReceivedBatchDateDialog from '../components/ReceivedBatchDateDialog.vue'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const number = Number(route.query.page || 1)
  return Number.isSafeInteger(number) && number > 0 ? number : 1
})
type SortColumn = 'NUMBER' | 'CALL' | 'DATE'
const sortBy = computed<SortColumn>(() =>
  route.query.sortBy === 'CALL' || route.query.sortBy === 'DATE' ? route.query.sortBy : 'NUMBER',
)
const order = computed(() => orderDirection(route.query.order) ?? 'DESC')
function direction(column: SortColumn) {
  return sortBy.value === column ? order.value : undefined
}
function sortRows(column: SortColumn, next: OrderDirection) {
  void router.push({ query: { ...route.query, sortBy: column, order: next, page: '1' } })
}
const deleted = computed(() => route.query.deleted === 'true')
const denied = computed(() => deleted.value && !canReadDeletedReceived(props.instance))
const filters = computed(() => receivedFiltersFromQuery(route.query))
const draft = ref({ keyword: '', kind: '', number: '', call: '', from: '', to: '' })
const validation = ref('')
const filtered = computed(() => Object.keys(filters.value).length > 0)
watch(
  [filters, () => props.instance.callsignId],
  () => {
    draft.value = {
      keyword: filters.value.keyword || '',
      kind: filters.value.kind || '',
      number: filters.value.number || '',
      call: filters.value.call || '',
      from: filters.value.from || '',
      to: filters.value.to || '',
    }
  },
  { immediate: true },
)
const records = useScopedRequest<Page<ReceivedSummary>>()
const selected = reactive(new Map<string, ReceivedSummary>())
const selectedIds = computed(() => [...selected.keys()])
const canChangeDate = computed(
  () => props.instance.permissions.p03Operate && !props.instance.blocked && !deleted.value,
)
const dateTargets = shallowRef<ReceivedSummary[]>()
let batchRefreshPending = false
const selectableIds = computed(
  () => records.data.value?.items.filter((item) => !item.softDeleted).map((item) => item.id) ?? [],
)
function selectItem(item: ReceivedSummary, checked: boolean) {
  if (!canChangeDate.value || item.softDeleted) return
  if (!checked) selected.delete(item.id)
  else if (!selected.has(item.id)) selected.set(item.id, { ...item })
}
function selectPage(checked: boolean) {
  for (const item of records.data.value?.items ?? []) selectItem(item, checked)
}
function openBatchDate() {
  if (canChangeDate.value && selected.size) dateTargets.value = [...selected.values()]
}
function acceptBatchResult(resolvedIds: string[]) {
  for (const id of resolvedIds) selected.delete(id)
  // 先保留完整结果；刷新遇到权限失效时，不应提前卸载结果弹窗。
  batchRefreshPending = true
}
function closeBatchDate() {
  dateTargets.value = undefined
  if (batchRefreshPending) {
    batchRefreshPending = false
    void load()
  }
}
watch([() => props.instance.callsignId, () => JSON.stringify(filters.value), deleted], () => {
  selected.clear()
  dateTargets.value = undefined
  batchRefreshPending = false
})
watch(canChangeDate, (allowed) => {
  if (!allowed) selected.clear()
})
const load = () => {
  if (denied.value) {
    records.clear()
    return
  }
  validation.value = receivedFilterError(filters.value)
  if (validation.value) {
    records.clear()
    return
  }
  return records.run(() =>
    receivedApi.list(props.instance.callsignId, page.value, deleted.value, filters.value, {
      sortBy: sortBy.value,
      order: order.value,
    }),
  )
}
watch([page, deleted, denied, filters, sortBy, order, () => props.instance.callsignId], load, {
  immediate: true,
})
watch(records.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
async function applyFilters() {
  const selected = receivedFiltersFromQuery(draft.value)
  validation.value = receivedFilterError(selected)
  if (validation.value) {
    records.clear()
    return
  }
  const previous = route.fullPath
  await router.push({
    query: {
      callsignId: props.instance.callsignId,
      sortBy: sortBy.value,
      order: order.value,
      ...receivedFiltersQuery(selected),
      ...(deleted.value ? { deleted: 'true' } : {}),
    },
  })
  if (route.fullPath === previous) await load()
}
async function clearFilters() {
  const previous = route.fullPath
  await router.push({
    query: { callsignId: props.instance.callsignId, ...(deleted.value ? { deleted: 'true' } : {}) },
  })
  if (route.fullPath === previous) {
    draft.value = { keyword: '', kind: '', number: '', call: '', from: '', to: '' }
    await load()
  }
}
</script>
<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader :title="`${instance.callsign} · ${deleted ? '已删除实物' : '收卡记录'}`">
        <form class="qsl-list-toolbar" @submit.prevent="applyFilters">
          <ListFilterToggle
            v-if="canReadDeletedReceived(instance)"
            :active="deleted"
            :route="{
              name: 'QslReceivedItems',
              query: {
                callsignId: instance.callsignId,
                ...receivedFiltersQuery(filters),
                ...(!deleted ? { deleted: 'true' } : {}),
              },
            }"
            >已删除</ListFilterToggle
          >
          <HeaderSearchField
            v-model="draft.keyword"
            class="qsl-filter-wide"
            label="搜索实物编号或对方呼号"
            placeholder="实物编号或对方呼号"
            maxlength="253"
          />
          <VButton @click="applyFilters">搜索</VButton>
          <RecordExportButton
            :callsign-id="instance.callsignId"
            kind="received-items"
            :query="{ ...filters, deleted, sortBy, order }"
            :total="records.data.value?.total"
            :disabled="records.loading.value || !!records.failure.value || denied || !!validation"
            @access-denied="(value) => emit('access-denied', value)"
          />
          <VButton
            v-if="instance.permissions.p03Operate"
            type="secondary"
            :route="{ name: 'QslReceivedCreate', query: { callsignId: instance.callsignId } }"
            >登记收到实物</VButton
          >
        </form>
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="applyFilters">
        <FormKit
          v-model="draft.kind"
          type="select"
          label="实物类型"
          :options="[
            { label: '全部类型', value: '' },
            { label: 'QSL 卡', value: 'QSL' },
            { label: '眼球卡', value: 'EYEBALL' },
            { label: '其他纪念物', value: 'OTHER' },
          ]"
          :delay="0"
        />
        <FormKit v-model="draft.number" type="text" label="准确实物编号" :delay="0" />
        <FormKit v-model="draft.call" type="text" label="对方呼号（精确）" :delay="0" />
        <FormKit v-model="draft.from" type="date" label="收到日期从（UTC）" :delay="0" />
        <FormKit v-model="draft.to" type="date" label="收到日期至（UTC）" :delay="0" />
        <button type="submit" hidden></button>
        <VButton @click="applyFilters">应用筛选</VButton>
        <VButton @click="clearFilters">清空筛选</VButton>
      </form>
    </ListFilterBar>
    <div v-if="canChangeDate" class="qsl-flex qsl-flex-wrap qsl-gap-2 qsl-px-4 qsl-py-2">
      <VButton
        type="secondary"
        :disabled="!selectedIds.length || records.loading.value"
        @click="openBatchDate"
        >批量更正收卡日期{{ selectedIds.length ? `（${selectedIds.length} 条）` : '' }}</VButton
      >
      <VButton v-if="selectedIds.length" type="secondary" @click="selected.clear()"
        >清空选择</VButton
      >
      <span v-if="selectedIds.length" class="qsl-self-center qsl-text-xs qsl-text-gray-500"
        >已选择 {{ selectedIds.length }} 条，包含其他页的勾选记录。</span
      >
    </div>
    <p class="qsl-px-4 qsl-py-2 qsl-text-xs qsl-text-gray-500">
      按准确实物编号筛选时请填写完整编号，例如
      R-000001；收到日期包含开始和结束日期，可只填一边，不限制合法跨度。
    </p>

    <VAlert
      v-if="validation"
      type="error"
      :closable="false"
      title="请核对查询条件"
      :description="validation"
    />
    <VAlert v-if="denied" type="warning" :closable="false" title="无权查看已删除实物" />
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        :title="
          filtered ? '没有符合筛选的实物' : deleted ? '此页没有已删除实物' : '此页没有收到实物记录'
        "
        message="每件实物分别登记；图片可以稍后补充。"
      />
      <div v-else class="qsl-table-scroll">
        <table class="qsl-data-table qsl-min-w-[680px]">
          <thead>
            <tr>
              <PageSelectionHeader
                v-if="canChangeDate"
                :ids="selectableIds"
                :selected="selectedIds"
                :disabled="records.loading.value"
                @change="selectPage"
              />
              <TableSortHeader
                label="编号 / 类型"
                :direction="direction('NUMBER')"
                @sort="sortRows('NUMBER', $event)"
              />
              <TableSortHeader
                label="对方完整呼号"
                :direction="direction('CALL')"
                @sort="sortRows('CALL', $event)"
              />
              <TableSortHeader
                label="收到日期（UTC）"
                :direction="direction('DATE')"
                @sort="sortRows('DATE', $event)"
              />
              <th>当前图片</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in records.data.value.items" :key="item.id">
              <td v-if="canChangeDate">
                <FormKit
                  type="checkbox"
                  :model-value="selected.has(item.id)"
                  :disabled="item.softDeleted"
                  :aria-label="`选择 ${item.number}`"
                  @update:model-value="selectItem(item, Boolean($event))"
                />
              </td>
              <td>
                <strong>{{ item.number }}</strong>
                <p>{{ receivedTypeText(item.kind) }}</p>
                <p class="qsl-text-xs qsl-text-gray-500">{{ receivedSourceText(item.source) }}</p>
                <p v-if="item.name">{{ item.name }}</p>
                <p v-if="item.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td>{{ item.call || '未知' }}</td>
              <td>{{ item.receivedDate || '未记录' }}</td>
              <td>{{ item.imageCount }} 张</td>
              <td>
                <RouterLink
                  class="qsl-underline"
                  :to="{
                    name: 'QslReceivedDetail',
                    params: { receivedId: item.id },
                    query: { callsignId: instance.callsignId, ...receivedListQuery(route.query) },
                  }"
                  >查看</RouterLink
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
    <template v-if="records.data.value" #footer
      ><ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        @change="
          router.push({
            query: {
              callsignId: instance.callsignId,
              ...(deleted ? { deleted: 'true' } : {}),
              ...receivedFiltersQuery(filters),
              page: $event,
            },
          })
        "
    /></template>
  </VCard>
  <ReceivedBatchDateDialog
    v-if="dateTargets"
    :instance="instance"
    :records="dateTargets"
    @close="closeBatchDate"
    @completed="acceptBatchResult"
  />
</template>
