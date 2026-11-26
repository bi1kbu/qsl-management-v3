<script setup lang="ts">
import TableSortHeader from './TableSortHeader.vue'
import { orderDirection, type OrderDirection } from '../table-order'
import HeaderSearchField from './HeaderSearchField.vue'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { api, RequestFailure } from '../api'
import type { AuditObject } from '../audit-api'
import {
  auditFiltersFromQuery,
  auditPageFromQuery,
  auditSearchError,
  auditViewRequest,
  auditRouteQuery,
  recentAuditDays,
} from '../audit-query'
import { auditActionText, auditResourceText } from '../audit-presentation'
import { displayInstant, displayTimeText } from '../time-display'
import { useAuditRead } from '../use-audit-read'
import { useTimeDisplay } from '../use-time-display'
import ListPagination from './ListPagination.vue'
import ListCardHeader from './ListCardHeader.vue'
import ListFilterBar from './ListFilterBar.vue'
import AuditEntryDetails from './AuditEntryDetails.vue'
import RequestState from './RequestState.vue'
import ListDisclosure from './ListDisclosure.vue'
import { useListExpansion } from '../use-list-expansion'

const props = defineProps<{
  callsignId?: string
  object?: AuditObject
  instances?: Awaited<ReturnType<typeof api.instances>>
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const filters = reactive(auditFiltersFromQuery(route.query))
const validation = ref('')
const records = useAuditRead()
const { expandedId, toggle } = useListExpansion(() => records.data.value)
const { timeZone, label } = useTimeDisplay()
const page = computed(() => auditPageFromQuery(route.query))
const scope = computed(() => ({ callsignId: props.callsignId, object: props.object }))
const instances = computed(() => [
  ...(props.instances?.items ?? []),
  ...(props.instances?.incompleteItems ?? []),
])

async function load(refresh = false) {
  const applied = auditFiltersFromQuery(route.query)
  validation.value = auditSearchError(applied)
  if (validation.value) {
    records.clear()
    return
  }
  await records.load(auditViewRequest(applied, page.value, scope.value), props.callsignId, refresh)
}

watch(
  [
    () => route.query,
    () => props.callsignId,
    () => props.object?.resource,
    () => props.object?.objectId,
  ],
  () => {
    Object.assign(filters, auditFiltersFromQuery(route.query))
    void load()
  },
  { immediate: true },
)
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})

function detailDenied(failure: RequestFailure) {
  records.clear()
  records.failure.value = failure
}

async function search() {
  validation.value = auditSearchError(filters)
  if (validation.value) return
  const previous = route.fullPath
  await router.replace({ query: auditRouteQuery(route.query, filters, 1, scope.value) })
  // An unchanged query uses the loaded range; the separate refresh action fetches new records.
  if (route.fullPath === previous) await load()
}

function recent(days: 7 | 30) {
  Object.assign(filters, recentAuditDays(days))
  void search()
}

function sortRows(order: OrderDirection) {
  const applied = { ...auditFiltersFromQuery(route.query), order }
  void router.replace({ query: auditRouteQuery(route.query, applied, 1, scope.value) })
}

function turnPage(value: number) {
  return router.replace({
    query: auditRouteQuery(route.query, auditFiltersFromQuery(route.query), value, scope.value),
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VCard title="操作审计" :body-class="['!qsl-p-0']">
      <template #header>
        <ListCardHeader title="操作审计">
          <form class="qsl-list-toolbar" role="search" @submit.prevent="search">
            <HeaderSearchField
              v-model="filters.keyword"
              label="搜索审计记录"
              maxlength="253"
              placeholder="操作者、类型、操作或对象编号"
              class="qsl-filter-wide"
            />
            <VButton type="secondary" @click="search">搜索</VButton>
          </form>
        </ListCardHeader>
      </template>
      <ListFilterBar>
        <form class="qsl-list-toolbar" @submit.prevent="search">
          <FormKit
            outer-class="!qsl-py-0"
            v-model="filters.from"
            type="date"
            label="UTC 开始日期（含）"
            :delay="0"
          />
          <FormKit
            outer-class="!qsl-py-0"
            v-model="filters.to"
            type="date"
            label="UTC 结束日期（含）"
            :delay="0"
          />
          <VButton @click="recent(7)">最近 7 天</VButton>
          <VButton @click="recent(30)">最近 30 天</VButton>
          <label
            v-if="callsignId === undefined && props.instances"
            class="qsl-block qsl-w-48 qsl-max-w-full"
          >
            <span class="qsl-filter-label">呼号实例</span>
            <select
              v-model="filters.callsignId"
              class="qsl-h-9 qsl-w-full qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm"
            >
              <option value="">全部实例及站点记录</option>
              <option
                v-if="
                  filters.callsignId &&
                  !instances.some((item) => item.callsignId === filters.callsignId)
                "
                :value="filters.callsignId"
              >
                所请求的实例：{{ filters.callsignId }}
              </option>
              <option v-for="item in instances" :key="item.callsignId" :value="item.callsignId">
                {{ item.callsign }} · {{ item.callsignId }}
              </option>
            </select>
          </label>
          <FormKit
            outer-class="!qsl-py-0"
            v-model="filters.actor"
            type="text"
            label="操作者（准确用户名）"
            :delay="0"
          />
          <FormKit
            outer-class="!qsl-py-0"
            v-if="!object"
            v-model="filters.resource"
            type="text"
            label="资源类型（准确名称）"
            :delay="0"
          />
          <FormKit
            outer-class="!qsl-py-0"
            v-model="filters.action"
            type="text"
            label="操作（准确名称）"
            :delay="0"
          />
          <FormKit
            outer-class="!qsl-py-0"
            v-if="!object"
            v-model="filters.objectId"
            type="text"
            label="对象编号（准确值）"
            :delay="0"
          />
          <label class="qsl-block">
            <span class="qsl-filter-label">排列顺序</span>
            <select
              v-model="filters.order"
              class="qsl-h-9 qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm"
            >
              <option value="DESC">最近追加在前</option>
              <option value="ASC">最早追加在前</option>
            </select>
          </label>
          <button type="submit" class="btn btn-md btn-default">应用筛选</button>
        </form>
        <template #actions
          ><VButton :disabled="records.loading.value" @click="load(true)">刷新</VButton></template
        >
      </ListFilterBar>
      <div
        v-if="
          object ||
          validation ||
          records.loading.value ||
          records.failure.value ||
          records.data.value
        "
        class="qsl-space-y-3 qsl-p-4"
      >
        <p v-if="object" class="qsl-break-all qsl-text-xs qsl-text-gray-500">
          固定对象：{{ auditResourceText(object.resource) }} · {{ object.objectId }}
        </p>
        <VAlert
          v-if="validation"
          :closable="false"
          type="warning"
          title="请核对查询条件"
          :description="validation"
        />
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load(true)"
        />
        <p v-if="records.data.value" class="qsl-text-xs qsl-text-gray-500">
          {{
            records.data.value.complete
              ? '查看新增的审计记录，请点击「刷新」。'
              : '此范围内的审计记录较多，可缩小日期范围或添加筛选条件。'
          }}
        </p>
      </div>
      <template v-if="records.data.value">
        <VEmpty
          v-if="!records.data.value.items.length"
          title="没有符合条件的审计记录"
          message="可调整日期或筛选条件。未查到记录不表示从未发生过操作。"
        />
        <div v-else class="qsl-table-scroll">
          <table class="qsl-data-table qsl-min-w-[860px]">
            <thead>
              <tr>
                <TableSortHeader
                  :label="`操作时间（${label}） · 追加顺序`"
                  :direction="orderDirection(auditFiltersFromQuery(route.query).order)"
                  @sort="sortRows"
                />
                <th scope="col">操作者</th>
                <th scope="col">对象类型 / 操作</th>
                <th scope="col">对象 / 实例</th>
                <th scope="col">变更详情</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="item in records.data.value.items"
                :key="`${records.data.value.loadedAt}:${item.shardName}:${item.entryIndex}`"
              >
                <td class="qsl-whitespace-nowrap qsl-tabular-nums">
                  {{ displayTimeText(displayInstant(item.occurredAt, timeZone)) }}
                </td>
                <td class="qsl-break-words">{{ item.actor }}</td>
                <td>
                  <p>{{ auditResourceText(item.resource) }}</p>
                  <p class="qsl-mt-1 qsl-break-all">
                    {{ auditActionText(item.resource, item.action) }}
                  </p>
                </td>
                <td class="qsl-break-all">
                  <p>{{ item.objectId }}</p>
                  <p class="qsl-mt-1 qsl-text-gray-500">{{ item.callsignId ?? '站点范围' }}</p>
                </td>
                <td class="qsl-min-w-[22rem]">
                  <ListDisclosure
                    :open="expandedId === `${item.shardName}:${item.entryIndex}`"
                    :label="`详情 · ${item.changeCount} 项字段`"
                    @toggle="toggle(`${item.shardName}:${item.entryIndex}`)"
                  >
                    <AuditEntryDetails
                      :item="item"
                      :callsign-id="callsignId"
                      @access-denied="detailDenied"
                    />
                  </ListDisclosure>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="records.data.value" #footer>
        <div class="qsl-space-y-3">
          <p class="qsl-text-xs qsl-text-gray-500">
            加载时间：{{ displayTimeText(displayInstant(records.data.value.loadedAt, timeZone)) }}。
            查询范围：{{ records.data.value.from }} 至 {{ records.data.value.to }}（{{
              records.data.value.zone
            }}）
          </p>
          <ListPagination
            :page="records.data.value.page"
            :size="records.data.value.size"
            :total="records.data.value.total"
            :disabled="records.loading.value"
            @change="turnPage"
          />
        </div>
      </template>
    </VCard>
  </div>
</template>
