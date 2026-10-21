<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import { activityApi } from '../activity-api'
import type { RequestFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; selectedId?: string; disabled: boolean }>()
const emit = defineEmits<{ select: [id: string]; 'access-denied': [failure: RequestFailure] }>()
const records = useScopedRequest<Awaited<ReturnType<typeof activityApi.list>>>()
const open = ref(false)
const query = ref('')
const appliedQuery = ref('')
const page = ref(1)
const load = () =>
  records.run(() =>
    activityApi.list(props.callsignId, {
      query: appliedQuery.value,
      deleted: false,
      page: page.value,
      size: 10,
    }),
  )
watch(open, (value) => {
  if (value && !records.data.value) void load()
})
watch([appliedQuery, page], () => {
  if (open.value) void load()
})
watch(records.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
function select(id: string) {
  if (props.disabled) return
  open.value = false
  emit('select', id)
}
</script>

<template>
  <div class="qsl-space-y-3">
    <VButton :disabled="disabled" @click="open = !open">{{
      open ? '收起活动选择' : '选择其他活动'
    }}</VButton>
    <VCard v-if="open" title="选择本次活动">
      <div class="qsl-mb-3 qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3">
        <FormKit
          v-model="query"
          type="search"
          label="活动名称搜索"
          :disabled="disabled"
          :delay="0"
          @keydown.enter.prevent="search"
        />
        <VButton :disabled="disabled" @click="search">查询</VButton>
      </div>
      <RequestState
        :loading="records.loading.value"
        :failure="records.failure.value"
        @retry="load"
      />
      <template v-if="records.data.value">
        <VEmpty
          v-if="!records.data.value.items.length"
          title="没有符合条件的活动"
          message="可调整搜索条件；软删除的活动不可供新日志选择。"
        />
        <ul v-else class="qsl-divide-y qsl-divide-gray-100">
          <li
            v-for="item in records.data.value.items"
            :key="item.id"
            class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-3"
          >
            <p class="qsl-break-words qsl-text-sm">
              {{ item.name }}{{ item.defaultActivity ? ' · 默认活动' : ''
              }}{{ item.auditPending ? ' · 审计待补记，暂不可选择' : '' }}
            </p>
            <VButton
              size="sm"
              :disabled="disabled || item.auditPending || item.id === selectedId"
              @click="select(item.id)"
              >{{ item.id === selectedId ? '当前活动' : '选择' }}</VButton
            >
          </li>
        </ul>
        <ListPagination
          :page="page"
          :size="records.data.value.size"
          :total="records.data.value.total"
          @change="(value) => (page = value)"
        />
      </template>
    </VCard>
  </div>
</template>
