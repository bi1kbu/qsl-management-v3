<script setup lang="ts">
import { VButton, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { Qso, QsoPage, RequestFailure } from '../api'
import { qsoQueryApi } from '../qso-query-api'
import { defaultQsoOrder, qsoFiltersFromQuery, qsoRequest, type QsoOrder } from '../qso-query'
import { useScopedRequest } from '../use-scoped-request'
import HeaderSearchField from './HeaderSearchField.vue'
import ListPagination from './ListPagination.vue'
import QsoTable from './QsoTable.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; selectedId?: string }>()
const emit = defineEmits<{ select: [qso: Qso]; 'access-denied': [failure: RequestFailure] }>()
const qsos = useScopedRequest<QsoPage>()
const keyword = ref('')
const appliedKeyword = ref('')
const page = ref(1)
const order = ref<QsoOrder>(defaultQsoOrder)
const load = () =>
  qsos.run(() =>
    qsoQueryApi.list(
      props.callsignId,
      qsoRequest(
        { ...qsoFiltersFromQuery({}), keyword: appliedKeyword.value },
        page.value,
        order.value,
      ),
    ),
  )
watch([page, () => props.callsignId], load, { immediate: true })
watch(qsos.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function search() {
  appliedKeyword.value = keyword.value
  if (page.value !== 1) page.value = 1
  else void load()
}
function select(id: string, checked: boolean) {
  const qso = qsos.data.value?.items.find((item) => item.qsoId === id)
  if (checked && qso) emit('select', qso)
}
function sortRows(next: QsoOrder) {
  order.value = next
  if (page.value !== 1) page.value = 1
  else void load()
}
</script>

<template>
  <div class="qsl-space-y-3">
    <form class="qsl-list-toolbar" @submit.prevent="search">
      <HeaderSearchField
        v-model="keyword"
        label="搜索预览通联"
        placeholder="搜索通联呼号、模式或地点"
      />
      <VButton @click="search">查询通联</VButton>
    </form>
    <RequestState :loading="qsos.loading.value" :failure="qsos.failure.value" @retry="load" />
    <template v-if="qsos.data.value">
      <VEmpty
        v-if="!qsos.data.value.items.length"
        title="没有符合条件的通联"
        message="请调整查询条件。"
      />
      <QsoTable
        v-else
        :items="qsos.data.value.items"
        :page="page"
        :selected-ids="selectedId ? [selectedId] : []"
        :order="order"
        :busy="qsos.loading.value"
        @select="select"
        @sort="sortRows"
      />
      <ListPagination
        :page="page"
        :size="qsos.data.value.size"
        :total="qsos.data.value.total"
        @change="(value) => (page = value)"
      />
    </template>
  </div>
</template>
