<script setup lang="ts">
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { type CallsignInstance, type QsoPage, type RequestFailure } from '../api'
import ActivityPicker from '../components/ActivityPicker.vue'
import QsoExportDialog from '../components/QsoExportDialog.vue'
import QsoCardBuildDialog from '../components/QsoCardBuildDialog.vue'
import { canOpenCardBuild } from '../card-build-api'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'
import { qsoQueryApi } from '../qso-query-api'
import {
  qsoFiltersFromQuery,
  qsoPageFromQuery,
  qsoRangeError,
  qsoRequest,
  qsoRouteQuery,
  type QsoFilters,
} from '../qso-query'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const filters = ref<QsoFilters>(qsoFiltersFromQuery(route.query))
const appliedFilters = ref<QsoFilters>(qsoFiltersFromQuery(route.query))
const page = computed(() => qsoPageFromQuery(route.query))
const rangeError = computed(() => qsoRangeError(filters.value))
const activityFilterName = ref('')
const activityFilterPicker = ref<InstanceType<typeof ActivityPicker>>()
const selectedIds = ref<string[]>([])
const canFill = computed(
  () =>
    props.instance.permissions.p02Operate &&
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
const exportContext = ref<{
  callsignId: string
  filters: QsoFilters
  selectedIds: string[]
  total: number
} | null>(null)
const cardBuildContext = ref<{
  callsignId: string
  filters: QsoFilters
  selectedIds: string[]
  total: number
} | null>(null)
watch(canExport, (allowed) => {
  if (!allowed) exportContext.value = null
})
watch(canBuildCards, (allowed) => {
  if (!allowed) cardBuildContext.value = null
})
function openExport() {
  if (!canExport.value || !data.value) return
  exportContext.value = {
    callsignId: props.instance.callsignId,
    filters: { ...appliedFilters.value },
    selectedIds: [...selectedIds.value],
    total: data.value.total,
  }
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
function selectQso(id: string, selected: boolean) {
  selectedIds.value = selected
    ? [...new Set([...selectedIds.value, id])]
    : selectedIds.value.filter((value) => value !== id)
}
watch([() => props.instance.callsignId, () => JSON.stringify(appliedFilters.value)], () => {
  selectedIds.value = []
  exportContext.value = null
  cardBuildContext.value = null
})
const { data, loading, failure, clear, run } = useScopedRequest<QsoPage>()
const load = () =>
  run(() => {
    const params = qsoRequest(appliedFilters.value, page.value)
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
          <HeaderSearchField
            v-model="filters.keyword"
            class="qsl-filter-wide"
            maxlength="253"
            label="搜索对方呼号、波段或模式"
            placeholder="对方呼号、波段或模式"
          />
          <VButton :disabled="loading" @click="applyFilters">查询</VButton>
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
        <FormKit v-model="filters.call" type="text" label="对方完整呼号（精确）" :delay="0" />
        <FormKit v-model="filters.from" type="date" label="UTC 起始日期（含）" :delay="0" />
        <FormKit v-model="filters.to" type="date" label="UTC 结束日期（含）" :delay="0" />
        <span class="qsl-text-xs qsl-text-gray-500">活动</span>
        <VButton :disabled="loading" @click="activityFilterPicker?.open()">
          <span
            class="qsl-block qsl-max-w-40 qsl-truncate"
            :title="activityFilterName || filters.activityId"
            >{{ activityFilterName || filters.activityId || '按活动筛选' }}</span
          >
        </VButton>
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
              deleted: appliedFilters.deleted,
            }
          "
          >清空筛选</VButton
        >
        <VButton
          v-if="
            instance.permissions.p02Manage || (instance.blocked && instance.permissions.readAudit)
          "
          type="secondary"
          :route="{
            name: 'QslQsoRecords',
            query: qsoRouteQuery(
              route.query,
              { ...appliedFilters, deleted: !appliedFilters.deleted },
              1,
              instance.callsignId,
            ),
          }"
          >{{ filters.deleted ? '正常记录' : '已删除记录' }}</VButton
        >
      </form>
      <template #actions>
        <VButton v-if="selectedIds.length" type="secondary" @click="selectedIds = []"
          >清除勾选</VButton
        >
        <VButton
          v-if="instance.permissions.p02Operate && !instance.blocked && !filters.deleted"
          type="secondary"
          :route="{ name: 'QslQsoImports', query: { callsignId: instance.callsignId } }"
          >导入 ADIF</VButton
        >
        <VButton
          v-if="canFill"
          type="secondary"
          :route="{
            name: 'QslQsoFills',
            query: {
              callsignId: instance.callsignId,
              ...(selectedIds.length
                ? { scope: 'SELECTED', qsoIds: selectedIds.join(',') }
                : appliedFilters.activityId
                  ? { scope: 'ACTIVITY', activityId: appliedFilters.activityId }
                  : {}),
            },
          }"
          >{{ selectedIds.length ? `补空所选 ${selectedIds.length} 条` : '批量补空' }}</VButton
        >
        <VButton v-if="canExport" type="secondary" :disabled="!data" @click="openExport"
          >导出日志</VButton
        >
        <VButton
          v-if="canBuildCards"
          type="secondary"
          :disabled="!data || loading"
          @click="openCardBuild"
          >{{ selectedIds.length ? `批量建卡所选 ${selectedIds.length} 条` : '批量建卡' }}</VButton
        >
      </template>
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
      <VEmpty
        v-if="data.items.length === 0"
        :title="data.total === 0 ? '没有符合条件的通联' : '此页没有记录'"
        :message="
          filters.deleted
            ? '当前实例没有符合条件的已软删除通联。'
            : '可调整筛选条件或录入新的真实通联。'
        "
      />
      <QsoTable
        v-else
        :items="data.items"
        :page="page"
        :route-query="route.query"
        :deleted="appliedFilters.deleted"
        :selected-ids="canExport || canBuildCards ? selectedIds : undefined"
        @select="selectQso"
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
    <QsoExportDialog
      v-if="exportContext && exportContext.callsignId === instance.callsignId"
      :instance="instance"
      :filters="exportContext.filters"
      :selected-ids="exportContext.selectedIds"
      :total="exportContext.total"
      @close="exportContext = null"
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
