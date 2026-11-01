<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { api, RequestFailure } from '../api'
import { auditApi, type AuditObject, type AuditPage } from '../audit-api'
import {
  auditFiltersFromQuery,
  auditPageFromQuery,
  auditRangeError,
  auditRequest,
  auditRouteQuery,
  recentAuditDays,
} from '../audit-query'
import { auditActionText, auditResourceText, auditValueText } from '../audit-presentation'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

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
const records = useScopedRequest<AuditPage>()
const { timeZone, label } = useTimeDisplay()
const page = computed(() => auditPageFromQuery(route.query))
const scope = computed(() => ({ callsignId: props.callsignId, object: props.object }))
const instances = computed(() => [
  ...(props.instances?.items ?? []),
  ...(props.instances?.incompleteItems ?? []),
])

async function load() {
  const applied = auditFiltersFromQuery(route.query)
  validation.value = auditRangeError(applied)
  if (validation.value) {
    records.clear()
    return
  }
  await records.run(() =>
    auditApi.list(auditRequest(applied, page.value, scope.value), props.callsignId),
  )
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

async function search() {
  validation.value = auditRangeError(filters)
  if (validation.value) return
  const previous = route.fullPath
  await router.replace({ query: auditRouteQuery(route.query, filters, 1, scope.value) })
  // An unchanged query is still an explicit refresh requested by the user.
  if (route.fullPath === previous) await load()
}

function recent(days: 7 | 30) {
  Object.assign(filters, recentAuditDays(days))
  void search()
}

function turnPage(value: number) {
  return router.replace({
    query: auditRouteQuery(route.query, auditFiltersFromQuery(route.query), value, scope.value),
  })
}
</script>

<template>
  <div class="qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      按原操作的 UTC 日期筛选，包含开始和结束日期；记录按实际写入顺序倒序。显示时间：{{ label }}。
      这里只显示仍在保留中的审计记录。
    </p>
    <form class="qsl-space-y-3" @submit.prevent="search">
      <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3">
        <FormKit
          outer-class="!qsl-py-0"
          v-model="filters.from"
          type="date"
          label="开始日期（UTC）"
          :delay="0"
        />
        <FormKit
          outer-class="!qsl-py-0"
          v-model="filters.to"
          type="date"
          label="结束日期（UTC）"
          :delay="0"
        />
        <VButton size="sm" @click="recent(7)">最近 7 天</VButton>
        <VButton size="sm" @click="recent(30)">最近 30 天</VButton>
      </div>
      <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3">
        <label v-if="callsignId === undefined && props.instances" class="qsl-block qsl-max-w-xl">
          <span class="qsl-mb-2 qsl-block qsl-text-sm">呼号实例</span>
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
          label="动作（准确名称）"
          :delay="0"
        />
        <FormKit
          outer-class="!qsl-py-0"
          v-if="!object"
          v-model="filters.objectId"
          type="text"
          label="对象 ID（准确值）"
          :delay="0"
        />
        <VButton type="secondary" @click="search">查询</VButton>
      </div>
      <p v-if="object" class="qsl-break-all qsl-text-xs qsl-text-gray-500">
        固定对象：{{ auditResourceText(object.resource) }} · {{ object.objectId }}
      </p>
      <p class="qsl-text-xs qsl-text-gray-500">
        操作者、资源类型、动作和对象 ID
        均按完整值匹配；留空表示不限制。资源类型与动作可参照下方记录中的原名填写。
      </p>
      <VAlert
        v-if="validation"
        :closable="false"
        type="warning"
        title="请核对查询条件"
        :description="validation"
      />
    </form>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <VCard v-if="records.data.value" title="操作审计" :body-class="['!qsl-p-0']">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="没有符合条件的审计记录"
        message="可调整日期或筛选条件。未查到记录不表示从未发生过操作。"
      />
      <div v-else class="qsl-overflow-x-auto">
        <table class="qsl-w-full qsl-min-w-[860px] qsl-border-collapse qsl-text-left qsl-text-xs">
          <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
            <tr>
              <th scope="col" class="qsl-px-4 qsl-py-3">操作时间（{{ label }}）</th>
              <th scope="col" class="qsl-px-4 qsl-py-3">操作者</th>
              <th scope="col" class="qsl-px-4 qsl-py-3">资源 / 动作</th>
              <th scope="col" class="qsl-px-4 qsl-py-3">对象 / 实例</th>
              <th scope="col" class="qsl-px-4 qsl-py-3">前后值</th>
            </tr>
          </thead>
          <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
            <tr
              v-for="item in records.data.value.items"
              :key="`${item.recordedAt ?? item.occurredAt}:${item.id}`"
            >
              <td class="qsl-whitespace-nowrap qsl-px-4 qsl-py-3 qsl-align-top qsl-tabular-nums">
                {{ displayTimeText(displayInstant(item.occurredAt, timeZone)) }}
              </td>
              <td class="qsl-break-words qsl-px-4 qsl-py-3 qsl-align-top">{{ item.actor }}</td>
              <td class="qsl-px-4 qsl-py-3 qsl-align-top">
                <p>{{ auditResourceText(item.resource) }}</p>
                <p class="qsl-mt-1 qsl-break-all">
                  {{ auditActionText(item.resource, item.action) }}
                </p>
              </td>
              <td class="qsl-break-all qsl-px-4 qsl-py-3 qsl-align-top">
                <p>{{ item.objectId }}</p>
                <p class="qsl-mt-1 qsl-text-gray-500">{{ item.callsignId ?? '站点范围' }}</p>
              </td>
              <td class="qsl-min-w-[22rem] qsl-px-4 qsl-py-3 qsl-align-top">
                <details>
                  <summary class="qsl-cursor-pointer qsl-underline qsl-underline-offset-2">
                    展开详情 · {{ item.changes.length }} 项字段
                  </summary>
                  <p class="qsl-my-3 qsl-break-all qsl-text-gray-500">事件 ID：{{ item.id }}</p>
                  <p v-if="!item.changes.length">此事件未记录字段前后值。</p>
                  <table v-else class="qsl-w-full qsl-border-collapse qsl-text-left">
                    <thead>
                      <tr>
                        <th scope="col" class="qsl-p-2">字段</th>
                        <th scope="col" class="qsl-p-2">变更前</th>
                        <th scope="col" class="qsl-p-2">变更后</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr
                        v-for="(change, index) in item.changes"
                        :key="index"
                        class="qsl-border-t qsl-border-gray-100"
                      >
                        <td class="qsl-break-all qsl-p-2 qsl-align-top">{{ change.field }}</td>
                        <td class="qsl-whitespace-pre-wrap qsl-break-all qsl-p-2 qsl-align-top">
                          {{ auditValueText(change.before) }}
                        </td>
                        <td class="qsl-whitespace-pre-wrap qsl-break-all qsl-p-2 qsl-align-top">
                          {{ auditValueText(change.after) }}
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </details>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <template #footer>
        <div class="qsl-space-y-3">
          <p class="qsl-text-xs qsl-text-gray-500">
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
