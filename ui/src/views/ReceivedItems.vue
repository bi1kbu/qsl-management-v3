<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { receivedApi, type ReceivedSummary } from '../received-api'
import type { Page } from '../card-api'
import { canReadDeletedReceived, receivedTypeText } from '../received-form'
import {
  receivedListQuery,
  receivedFiltersFromQuery,
  receivedFiltersQuery,
  receivedFilterError,
} from '../received-navigation'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const number = Number(route.query.page || 1)
  return Number.isSafeInteger(number) && number > 0 ? number : 1
})
const deleted = computed(() => route.query.deleted === 'true')
const denied = computed(() => deleted.value && !canReadDeletedReceived(props.instance))
const filters = computed(() => receivedFiltersFromQuery(route.query))
const draft = ref({ kind: '', number: '', call: '', from: '', to: '' })
const validation = ref('')
const filtered = computed(() => Object.keys(filters.value).length > 0)
watch(
  [filters, () => props.instance.callsignId],
  () => {
    draft.value = {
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
    receivedApi.list(props.instance.callsignId, page.value, deleted.value, filters.value),
  )
}
watch([page, deleted, denied, filters, () => props.instance.callsignId], load, { immediate: true })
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
    draft.value = { kind: '', number: '', call: '', from: '', to: '' }
    await load()
  }
}
</script>
<template>
  <VCard
    :title="`${instance.callsign} · ${deleted ? '已软删除实物' : '已收卡片'}`"
    :body-class="['!qsl-p-0']"
  >
    <template #actions
      ><div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-if="canReadDeletedReceived(instance)"
          size="sm"
          :route="{
            name: 'QslReceivedItems',
            query: {
              callsignId: instance.callsignId,
              ...receivedFiltersQuery(filters),
              ...(!deleted ? { deleted: 'true' } : {}),
            },
          }"
          >{{ deleted ? '正常记录' : '已软删除' }}</VButton
        >
        <VButton
          v-if="instance.permissions.p03Operate"
          size="sm"
          type="secondary"
          :route="{ name: 'QslReceivedCreate', query: { callsignId: instance.callsignId } }"
          >登记收到实物</VButton
        >
      </div></template
    >
    <p class="qsl-p-4 qsl-text-sm qsl-text-gray-600">
      逐件登记收到的QSL卡、眼球卡或其他纪念物。每件独立编号，不创建我方卡片，也不占用库存。
    </p>
    <form class="qsl-border-y qsl-border-gray-100 qsl-p-4" @submit.prevent="applyFilters">
      <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2 xl:qsl-grid-cols-3">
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
        <FormKit
          v-model="draft.number"
          type="text"
          label="准确实物编号"
          help="按完整编号查询，例如 R-000001。"
          :delay="0"
        />
        <FormKit v-model="draft.call" type="text" label="对方完整呼号" :delay="0" />
        <FormKit v-model="draft.from" type="date" label="收到日期从（UTC）" :delay="0" />
        <FormKit
          v-model="draft.to"
          type="date"
          label="收到日期至（UTC）"
          help="包含开始和结束日期，可只填一边，不限制合法跨度。"
          :delay="0"
        />
      </div>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton type="secondary" @click="applyFilters">查询收到实物</VButton
        ><VButton @click="clearFilters">清空筛选</VButton>
      </div>
    </form>
    <VAlert
      v-if="validation"
      type="error"
      :closable="false"
      title="请核对查询条件"
      :description="validation"
    />
    <VAlert v-if="denied" type="warning" :closable="false" title="无权查看已软删除实物" />
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        :title="
          filtered
            ? '没有符合筛选的实物'
            : deleted
              ? '此页没有已软删除实物'
              : '此页没有收到实物记录'
        "
        message="每件实物分别登记；图片可以稍后补充。"
      />
      <div v-else class="qsl-overflow-x-auto">
        <table class="qsl-w-full qsl-min-w-[680px] qsl-text-left qsl-text-xs">
          <thead class="qsl-border-b qsl-bg-gray-50 qsl-text-gray-500">
            <tr>
              <th class="qsl-p-4">编号 / 类型</th>
              <th class="qsl-p-4">对方完整呼号</th>
              <th class="qsl-p-4">收到日期（UTC）</th>
              <th class="qsl-p-4">当前图片</th>
              <th class="qsl-p-4">操作</th>
            </tr>
          </thead>
          <tbody class="qsl-divide-y qsl-divide-gray-100">
            <tr v-for="item in records.data.value.items" :key="item.id">
              <td class="qsl-p-4">
                <strong>{{ item.number }}</strong>
                <p>{{ receivedTypeText(item.kind) }}</p>
                <p v-if="item.name">{{ item.name }}</p>
                <p v-if="item.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td class="qsl-p-4">{{ item.call || '未知' }}</td>
              <td class="qsl-p-4">{{ item.receivedDate }}</td>
              <td class="qsl-p-4">{{ item.imageCount }} 张</td>
              <td class="qsl-p-4">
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
</template>
