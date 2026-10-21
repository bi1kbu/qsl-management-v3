<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { activityApi } from '../activity-api'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const records = useScopedRequest<Awaited<ReturnType<typeof activityApi.list>>>()
const query = ref('')
const appliedQuery = ref('')
const deleted = ref(false)
const page = ref(1)
const load = () =>
  records.run(() =>
    activityApi.list(props.instance.callsignId, {
      query: appliedQuery.value,
      deleted: deleted.value,
      page: page.value,
      size: 20,
    }),
  )
watch([appliedQuery, deleted, page], load, { immediate: true })
watch(records.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
</script>

<template>
  <div class="qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      {{ instance.callsign }} · 活动与台站模板仅供本实例使用；维护活动不会回写已有QSO和卡片快照。
    </p>
    <form class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-3" @submit.prevent="search">
      <FormKit v-model="query" type="search" label="活动名称搜索" :delay="0" />
      <VButton type="secondary" @click="search">查询</VButton>
      <label class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
        ><input v-model="deleted" type="checkbox" @change="page = 1" />已软删除</label
      >
      <VButton
        v-if="instance.permissions.p02Operate && !instance.blocked"
        :route="{ name: 'QslActivityCreate', query: { callsignId: instance.callsignId } }"
        >新建活动</VButton
      >
    </form>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <VCard v-if="records.data.value" title="活动列表" :body-class="['!qsl-p-0']">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="没有符合条件的活动"
        message="可调整搜索或删除筛选。默认活动始终保留，每个活动可维护一套台站模板。"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li
          v-for="item in records.data.value.items"
          :key="item.id"
          class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-p-4"
        >
          <div class="qsl-min-w-0">
            <strong class="qsl-break-words qsl-text-sm">{{ item.name }}</strong>
            <p class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500">
              {{ item.defaultActivity ? '默认活动' : '普通活动'
              }}{{ item.callsignSuffix ? ` · 后缀 ${item.callsignSuffix}` : ''
              }}{{ item.deleted ? ' · 已软删除' : ''
              }}{{ item.auditPending ? ' · 审计待补记' : '' }}
            </p>
          </div>
          <VButton
            size="sm"
            :route="{
              name: 'QslActivityDetail',
              params: { activityId: item.id },
              query: { callsignId: instance.callsignId },
            }"
            >查看活动与模板</VButton
          >
        </li>
      </ul>
      <template #footer
        ><ListPagination
          :page="page"
          :size="records.data.value.size"
          :total="records.data.value.total"
          @change="(value) => (page = value)"
      /></template>
    </VCard>
  </div>
</template>
