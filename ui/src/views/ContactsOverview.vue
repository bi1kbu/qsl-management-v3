<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, shallowRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type CallsignInstance, type Qso, type QsoPage, type RequestFailure } from '../api'
import RequestState from '../components/RequestState.vue'
import QsoTable from '../components/QsoTable.vue'
import { defaultQsoOrder, type QsoOrder, type QsoSortColumn } from '../qso-query'
import { sortRowsBy } from '../table-order'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { data, loading, failure, run } = useScopedRequest<QsoPage>()
const order = shallowRef<QsoOrder>(defaultQsoOrder)
const sortKeys: Record<QsoSortColumn, (row: Qso) => string | null> = {
  TIME: (row) => (row.qsoDate && row.timeOn ? `${row.qsoDate}T${row.timeOn}` : null),
  STATION: (row) => row.stationCallsign,
  CALL: (row) => row.call,
  MODE: (row) => row.mode,
  BAND: (row) => row.band,
}
const recent = computed(() =>
  sortRowsBy(data.value?.items.slice(0, 5) ?? [], sortKeys[order.value.sortBy], order.value.order),
)
const load = () => run(() => api.qsos(props.instance.callsignId))
onMounted(load)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <div class="qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      {{ instance.callsign }} · 默认活动：{{ instance.defaultActivity.name }}
    </p>
    <VCard title="活动与分类候选">
      <VButton :route="{ name: 'QslActivities', query: { callsignId: instance.callsignId } }"
        >活动管理</VButton
      >
    </VCard>
    <VCard title="近期通联" :body-class="['!qsl-p-0']">
      <template #actions>
        <VButton
          v-if="instance.permissions.p02Operate"
          type="secondary"
          size="sm"
          :route="{ name: 'QslQsoCreate', query: { callsignId: instance.callsignId } }"
          >录入日志</VButton
        >
      </template>
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <VEmpty
          v-if="data.items.length === 0"
          title="尚无通联记录"
          message="录入一条真实通联后，可在这里查看保存的记录。"
        />
        <QsoTable v-else :items="recent" :order="order" @sort="order = $event" />
      </template>
      <template v-if="data" #footer>
        <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
          <span class="qsl-text-xs qsl-text-gray-500">共 {{ data.total }} 条通联</span>
          <RouterLink
            :to="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
            class="qsl-text-sm qsl-font-medium qsl-text-gray-700 hover:qsl-text-gray-900 hover:qsl-underline"
            >查看通联记录 →</RouterLink
          >
        </div>
      </template>
    </VCard>
  </div>
</template>
