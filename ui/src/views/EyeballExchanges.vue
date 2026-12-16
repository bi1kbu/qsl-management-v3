<script setup lang="ts">
import TableSortHeader from '../components/TableSortHeader.vue'
import { orderDirection, type OrderDirection } from '../table-order'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { eyeballApi, type EyeballKind } from '../eyeball-api'
import { eyeballKindText, givingFactText } from '../eyeball-presentation'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import RecordExportButton from '../components/RecordExportButton.vue'
import { useScopedRequest } from '../use-scoped-request'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const order = computed(() => orderDirection(route.query.idOrder))
function sortRows(next: OrderDirection) {
  void router.push({ query: { ...route.query, idOrder: next, page: '1' } })
}
const { timeZone } = useTimeDisplay()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const kind = computed(() =>
  route.query.kind === 'ONLINE' || route.query.kind === 'OFFLINE' ? route.query.kind : undefined,
)
const draftKind = ref<EyeballKind | ''>(kind.value || '')
watch(kind, (value) => {
  draftKind.value = value || ''
})
function filterKind() {
  return router.push({
    query: {
      callsignId: props.instance.callsignId,
      idOrder: order.value,
      ...(draftKind.value ? { kind: draftKind.value } : {}),
    },
  })
}
const records = useScopedRequest<Awaited<ReturnType<typeof eyeballApi.list>>>()
const load = () =>
  records.run(() => eyeballApi.list(props.instance.callsignId, page.value, kind.value, order.value))
watch([page, kind, order, () => props.instance.callsignId], load, { immediate: true })
watch(records.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>
<template>
  <VCard>
    <template #header>
      <ListCardHeader :title="`${instance.callsign} · 眼球登记`">
        <RecordExportButton
          :callsign-id="instance.callsignId"
          kind="eyeball-exchanges"
          :query="{ kind, idOrder: order }"
          :total="records.data.value?.total"
          :disabled="records.loading.value || !!records.failure.value"
          @access-denied="(value) => emit('access-denied', value)"
        />
        <VButton
          v-if="instance.permissions.p03Operate"
          type="secondary"
          :route="{ name: 'QslEyeballCreate', query: { callsignId: instance.callsignId } }"
          >新建眼球登记</VButton
        >
      </ListCardHeader>
    </template>
    <ListFilterBar>
      <form class="qsl-list-toolbar" @submit.prevent="filterKind">
        <FormKit
          v-model="draftKind"
          type="select"
          label="交换类型"
          :options="[
            { label: '全部类型', value: '' },
            { label: '线上眼球', value: 'ONLINE' },
            { label: '线下眼球', value: 'OFFLINE' },
          ]"
          :delay="0"
        />
        <VButton @click="filterKind">筛选登记</VButton>
      </form>
    </ListFilterBar>

    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="此页没有眼球登记"
        message="新增登记后，可在详情核对内容并创建卡片。"
      />
      <div v-else class="qsl-table-scroll">
        <table class="qsl-data-table qsl-min-w-[680px]">
          <thead>
            <tr>
              <th>类型 / 场合</th>
              <th>换卡活动</th>
              <th>双方完整呼号</th>
              <th>交换时间</th>
              <TableSortHeader label="登记编号" :direction="order" @sort="sortRows" />
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="record in records.data.value.items" :key="record.id">
              <td>
                {{ eyeballKindText(record.kind) }}
                <p v-if="record.occasion">{{ record.occasion }}</p>
                <p
                  v-if="record.kind === 'OFFLINE' && record.ownGiving && record.partnerGiving"
                  class="qsl-text-gray-500"
                >
                  我方声明：{{ givingFactText(record.ownGiving) }} / 对方：{{
                    givingFactText(record.partnerGiving)
                  }}
                </p>
              </td>
              <td>{{ record.activity?.name ?? '未记录' }}</td>
              <td>{{ record.stationCallsign }} ↔ {{ record.call }}</td>
              <td>
                {{
                  displayTimeText(
                    displayQsoTime(record.exchangeDate, record.exchangeTime, timeZone),
                  )
                }}
              </td>
              <td class="qsl-break-all">
                {{ record.id }}
                <p v-if="record.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td>
                <RouterLink
                  class="qsl-underline"
                  :to="{
                    name: 'QslEyeballDetail',
                    params: { exchangeId: record.id },
                    query: { callsignId: instance.callsignId, ...(kind ? { kind } : {}) },
                  }"
                  >查看与建卡</RouterLink
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        @change="
          router.push({
            query: {
              callsignId: instance.callsignId,
              page: $event,
              idOrder: order,
              ...(kind ? { kind } : {}),
            },
          })
        "
      />
    </template>
  </VCard>
</template>
