<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, reactive, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, Qso, QsoPage, RequestFailure } from '../api'
import ActivityPicker from '../components/ActivityPicker.vue'
import QsoBatchEditDialog from '../components/QsoBatchEditDialog.vue'
import QsoCardBuildDialog from '../components/QsoCardBuildDialog.vue'
import QsoExchangeDialog from '../components/QsoExchangeDialog.vue'
import { canOpenCardBuild } from '../card-build-api'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'
import RecordExportButton from '../components/RecordExportButton.vue'
import { useScopedRequest } from '../use-scoped-request'
import { qsoQueryApi } from '../qso-query-api'
import {
  qsoFiltersFromQuery,
  qsoPageFromQuery,
  qsoOrderFromQuery,
  qsoRangeError,
  qsoRequest,
  qsoFilterParams,
  qsoRouteQuery,
  type QsoFilters,
  type QsoOrder,
} from '../qso-query'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const filters = ref<QsoFilters>(qsoFiltersFromQuery(route.query))
const appliedFilters = ref<QsoFilters>(qsoFiltersFromQuery(route.query))
const page = computed(() => qsoPageFromQuery(route.query))
const order = computed(() => qsoOrderFromQuery(route.query))
const rangeError = computed(() => qsoRangeError(filters.value))
const activityFilterName = ref('')
const activityFilterPicker = ref<InstanceType<typeof ActivityPicker>>()
const selected = reactive(new Map<string, Qso>())
const selectedIds = computed(() => [...selected.keys()])
const canEdit = computed(
  () =>
    props.instance.permissions.p02Operate &&
    !props.instance.blocked &&
    !appliedFilters.value.deleted,
)
const canDelete = computed(
  () =>
    props.instance.permissions.p02Manage &&
    !props.instance.blocked &&
    !appliedFilters.value.deleted,
)
const canBuildCards = computed(() =>
  canOpenCardBuild(
    props.instance.permissions.p03Operate,
    props.instance.blocked,
    appliedFilters.value.deleted,
  ),
)
const canExport = computed(
  () =>
    (!props.instance.blocked || props.instance.permissions.readAudit) &&
    (!appliedFilters.value.deleted ||
      props.instance.permissions.p02Manage ||
      (props.instance.blocked && props.instance.permissions.readAudit)),
)
const exchangeOpen = ref(false)
const importStarted = ref(false)
const editTargets = shallowRef<{ records: Qso[]; initialMode: 'fill' | 'delete' }>()
const cardBuildContext = ref<{
  callsignId: string
  filters: QsoFilters
  selectedIds: string[]
  total: number
} | null>(null)
watch([canEdit, canExport], () => {
  exchangeOpen.value = false
})
watch(canBuildCards, (allowed) => {
  if (!allowed) cardBuildContext.value = null
})
function openExchange() {
  importStarted.value = false
  exchangeOpen.value = true
}
function closeExchange() {
  exchangeOpen.value = false
  if (importStarted.value) void load()
}
function openCardBuild() {
  if (!canBuildCards.value || !data.value) return
  cardBuildContext.value = {
    callsignId: props.instance.callsignId,
    filters: { ...appliedFilters.value },
    selectedIds: [...selectedIds.value],
    total: data.value.total,
  }
}
function selectQso(id: string, checked: boolean) {
  if (!checked) {
    selected.delete(id)
    return
  }
  const row = data.value?.items.find((item) => item.qsoId === id)
  if (row && !selected.has(id)) selected.set(id, row)
}
watch([() => props.instance.callsignId, () => JSON.stringify(appliedFilters.value)], () => {
  selected.clear()
  exchangeOpen.value = false
  editTargets.value = undefined
  cardBuildContext.value = null
})
const { data, loading, failure, clear, run } = useScopedRequest<QsoPage>()
const exportOptions = computed(() =>
  canExport.value && data.value
    ? { filters: appliedFilters.value, selectedIds: selectedIds.value, total: data.value.total }
    : undefined,
)
const selectableIds = computed(() => data.value?.items.map((item) => item.qsoId) ?? [])
function selectPage(checked: boolean) {
  for (const row of data.value?.items ?? []) {
    if (!checked) selected.delete(row.qsoId)
    else if (!selected.has(row.qsoId)) selected.set(row.qsoId, row)
  }
}
function acceptBatchResult(resolvedIds: string[]) {
  for (const id of resolvedIds) selected.delete(id)
}
function closeBatchEdit() {
  editTargets.value = undefined
  void load()
}
function sortRows(next: QsoOrder) {
  void router.push({ query: { ...route.query, ...next, page: '1' } })
}
const load = () =>
  run(() => {
    const params = qsoRequest(appliedFilters.value, page.value, order.value)
    return appliedFilters.value.deleted
      ? qsoQueryApi.deleted(props.instance.callsignId, params)
      : qsoQueryApi.list(props.instance.callsignId, params)
  })
watch(
  () => [route.query, props.instance.callsignId] as const,
  ([query]) => {
    const nextFilters = qsoFiltersFromQuery(query)
    if (nextFilters.activityId !== filters.value.activityId) activityFilterName.value = ''
    filters.value = { ...nextFilters }
    appliedFilters.value = { ...nextFilters }
    if (qsoRangeError(nextFilters)) clear()
    else void load()
  },
  { immediate: true },
)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
async function applyFilters() {
  if (loading.value || rangeError.value) return
  await router.push({
    query: qsoRouteQuery(route.query, filters.value, 1, props.instance.callsignId),
  })
}

function selectActivityFilter(id: string, name?: string) {
  filters.value.activityId = id
  activityFilterName.value = name ?? ''
}

function clearActivityFilter() {
  filters.value.activityId = ''
  activityFilterName.value = ''
}

function turnPage(value: number) {
  void router.push({
    query: qsoRouteQuery(route.query, appliedFilters.value, value, props.instance.callsignId),
  })
}
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader
        :title="`${instance.callsign} · ${filters.deleted ? '已删除通联' : '通联记录'}`"
      >
        <form class="qsl-list-toolbar" @submit.prevent="applyFilters">
          <ListFilterToggle
            v-if="
              instance.permissions.p02Manage || (instance.blocked && instance.permissions.readAudit)
            "
            :active="appliedFilters.deleted"
            :route="{
              name: 'QslQsoRecords',
              query: qsoRouteQuery(
                route.query,
                { ...appliedFilters, deleted: !appliedFilters.deleted },
                1,
                instance.callsignId,
              ),
            }"
            >已删除记录</ListFilterToggle
          >
          <HeaderSearchField
            v-model="filters.keyword"
            class="qsl-filter-wide"
            maxlength="253"
            label="搜索对方呼号、波段或模式"
            placeholder="对方呼号、波段或模式"
          />
          <VButton :disabled="loading" @click="applyFilters">查询</VButton>
          <RecordExportButton
            v-if="canExport"
            :callsign-id="instance.callsignId"
            kind="qsos"
            :query="{
              ...qsoFilterParams(appliedFilters),
              deleted: appliedFilters.deleted,
              ...order,
            }"
            :total="data?.total"
            :disabled="loading || !!failure"
            @access-denied="(value) => emit('access-denied', value)"
          />
          <VButton
            v-if="instance.permissions.p02Operate && !instance.blocked && !filters.deleted"
            type="secondary"
            :route="{ name: 'QslQsoCreate', query: { callsignId: instance.callsignId } }"
            >录入日志</VButton
          >
        </form>
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="applyFilters">
        <FormKit v-model="filters.call" type="text" label="对方呼号（精确）" :delay="0" />
        <FormKit v-model="filters.from" type="date" label="UTC 起始日期（含）" :delay="0" />
        <FormKit v-model="filters.to" type="date" label="UTC 结束日期（含）" :delay="0" />
        <div class="qsl-filter-activity qsl-flex qsl-items-center qsl-gap-2">
          <span class="qsl-text-xs qsl-text-gray-500">活动</span>
          <VButton :disabled="loading" @click="activityFilterPicker?.open()">
            <span
              class="qsl-block qsl-max-w-40 qsl-truncate"
              :title="activityFilterName || filters.activityId"
              >{{ activityFilterName || filters.activityId || '按活动筛选' }}</span
            >
          </VButton>
        </div>
        <VButton
          v-if="filters.activityId"
          type="secondary"
          :disabled="loading"
          @click="clearActivityFilter"
          >清除活动筛选</VButton
        >
        <FormKit
          v-model="filters.band"
          outer-class="qsl-filter-short"
          type="text"
          label="波段"
          :delay="0"
        />
        <FormKit
          v-model="filters.mode"
          outer-class="qsl-filter-short"
          type="text"
          label="模式"
          :delay="0"
        />
        <FormKit
          v-model="filters.tag"
          type="text"
          label="标签（精确）"
          maxlength="253"
          :delay="0"
        />
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <button type="submit" class="btn btn-md btn-default" :disabled="loading">应用筛选</button>
          <VButton
            type="secondary"
            :disabled="loading"
            @click="
              filters = {
                keyword: '',
                from: '',
                to: '',
                activityId: '',
                band: '',
                mode: '',
                call: '',
                tag: '',
                deleted: appliedFilters.deleted,
              }
            "
            >清空筛选</VButton
          >
        </div>
        <div
          v-if="selectedIds.length || canEdit || canDelete || canExport || canBuildCards"
          class="qsl-batch-actions qsl-ml-auto qsl-flex qsl-min-w-0 qsl-flex-wrap qsl-justify-end qsl-gap-2"
        >
          <VButton v-if="selectedIds.length" type="secondary" @click="selected.clear()"
            >清除勾选</VButton
          >
          <VButton
            v-if="canEdit || canExport"
            type="secondary"
            :disabled="!canEdit && !exportOptions"
            @click="openExchange"
            >导入导出</VButton
          >
          <VButton
            v-if="canEdit"
            type="secondary"
            @click="editTargets = { records: [...selected.values()], initialMode: 'fill' }"
            >{{ selectedIds.length ? `批量编辑（${selectedIds.length} 条）` : '批量编辑' }}</VButton
          >
          <VButton
            v-if="canDelete"
            type="danger"
            :disabled="!selectedIds.length"
            @click="editTargets = { records: [...selected.values()], initialMode: 'delete' }"
            >批量删除{{ selectedIds.length ? `（${selectedIds.length} 条）` : '' }}</VButton
          >
          <VButton
            v-if="canBuildCards"
            type="secondary"
            :disabled="!data || loading"
            @click="openCardBuild"
            >{{
              selectedIds.length ? `批量建卡所选 ${selectedIds.length} 条` : '批量建卡'
            }}</VButton
          >
        </div>
      </form>
    </ListFilterBar>
    <ActivityPicker
      ref="activityFilterPicker"
      header-trigger
      :callsign-id="instance.callsignId"
      :selected-id="filters.activityId || undefined"
      :selected-name="activityFilterName"
      button-label="按活动筛选"
      title="选择筛选活动"
      :disabled="loading"
      @select="selectActivityFilter"
      @select-name="activityFilterName = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <VAlert
      v-if="rangeError"
      :closable="false"
      type="error"
      :description="rangeError"
      role="alert"
    />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VAlert
        v-if="data.unavailableTagSources?.length"
        :closable="false"
        type="warning"
        title="部分通联标签暂不可用"
        :description="data.unavailableTagSources.join('、')"
      />
      <VEmpty
        v-if="data.items.length === 0"
        :title="data.total === 0 ? '没有符合条件的通联' : '此页没有记录'"
        :message="
          filters.deleted
            ? '当前实例没有符合条件的已删除通联。'
            : '可调整筛选条件或录入新的真实通联。'
        "
      />
      <QsoTable
        v-else
        :items="data.items"
        :activity-tags="data.activityTags ?? {}"
        :dynamic-tags="data.dynamicTags"
        :page="page"
        :route-query="route.query"
        :deleted="appliedFilters.deleted"
        :selected-ids="canEdit || canDelete || canExport || canBuildCards ? selectedIds : undefined"
        :selectable-ids="selectableIds"
        :order="order"
        :busy="loading"
        @select="selectQso"
        @select-page="selectPage"
        @sort="sortRows"
      />
    </template>
    <template v-if="data" #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
        <span class="qsl-text-xs qsl-text-gray-500"
          >共 {{ data.total }} 条 · 第 {{ page }} 页 · 每页 {{ data.size }} 条</span
        >
        <div class="qsl-flex qsl-items-center qsl-gap-2">
          <VButton size="sm" :disabled="page <= 1" @click="turnPage(page - 1)">上一页</VButton>
          <VButton size="sm" :disabled="page * data.size >= data.total" @click="turnPage(page + 1)"
            >下一页</VButton
          >
        </div>
      </div>
    </template>
    <QsoExchangeDialog
      v-if="exchangeOpen"
      :instance="instance"
      :can-import="canEdit"
      :export-options="exportOptions"
      @import-started="importStarted = true"
      @import-completed="load"
      @close="closeExchange"
      @access-denied="emit('access-denied', $event)"
    />
    <QsoBatchEditDialog
      v-if="editTargets"
      :instance="instance"
      :records="editTargets.records"
      :initial-mode="editTargets.initialMode"
      :activity-filter="appliedFilters.activityId"
      @close="closeBatchEdit"
      @completed="acceptBatchResult"
      @access-denied="emit('access-denied', $event)"
    />
    <QsoCardBuildDialog
      v-if="cardBuildContext && cardBuildContext.callsignId === instance.callsignId"
      :instance="instance"
      :filters="cardBuildContext.filters"
      :selected-ids="cardBuildContext.selectedIds"
      :total="cardBuildContext.total"
      @close="cardBuildContext = null"
      @access-denied="emit('access-denied', $event)"
    />
  </VCard>
</template>
