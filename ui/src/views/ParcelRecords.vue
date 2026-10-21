<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import type { Page } from '../card-api'
import { parcelApi, type ParcelSummary } from '../parcel-api'
import { parcelStageText, parcelReceiptText } from '../parcel-presentation'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const pending = computed(() => route.query.pending === 'true')
const parcels = useScopedRequest<Page<ParcelSummary>>()
const { timeZone } = useTimeDisplay()
const load = () =>
  parcels.run(() => parcelApi.list(props.instance.callsignId, page.value, pending.value))
watch([page, pending], load, { immediate: true })
watch(parcels.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function turnPage(value: number) {
  router.push({
    query: {
      callsignId: props.instance.callsignId,
      page: value,
      ...(pending.value ? { pending: 'true' } : {}),
    },
  })
}
</script>

<template>
  <VCard :title="pending ? '待处理包裹' : '包裹投递'" :body-class="['!qsl-p-0']">
    <template #actions>
      <div class="qsl-flex qsl-gap-2">
        <VButton
          size="sm"
          :route="{
            name: 'QslParcels',
            query: { callsignId: instance.callsignId, ...(pending ? {} : { pending: 'true' }) },
          }"
          >{{ pending ? '全部包裹' : '待处理' }}</VButton
        >
        <VButton
          v-if="instance.permissions.p03Operate"
          type="secondary"
          size="sm"
          :route="{ name: 'QslParcelCreate', query: { callsignId: instance.callsignId } }"
          >卡片打包</VButton
        >
      </div>
    </template>
    <RequestState :loading="parcels.loading.value" :failure="parcels.failure.value" @retry="load" />
    <template v-if="parcels.data.value">
      <VEmpty
        v-if="!parcels.data.value.items.length"
        :title="pending ? '没有待处理包裹' : '此页没有包裹'"
        :message="
          pending
            ? '此列表显示待补审计或退回未完成的包裹。'
            : '已制卡后可在卡片打包中核对收件资料，建立直邮包裹。'
        "
      />
      <div v-else class="qsl-overflow-x-auto">
        <table class="qsl-w-full qsl-min-w-[680px] qsl-border-collapse qsl-text-left qsl-text-xs">
          <thead class="qsl-border-b qsl-bg-gray-50 qsl-text-gray-500">
            <tr>
              <th class="qsl-px-4 qsl-py-3">包裹 / 接收主呼号</th>
              <th class="qsl-px-4 qsl-py-3">投递</th>
              <th class="qsl-px-4 qsl-py-3">收件确认</th>
              <th class="qsl-px-4 qsl-py-3">操作</th>
            </tr>
          </thead>
          <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
            <tr v-for="parcel in parcels.data.value.items" :key="parcel.parcelId">
              <td class="qsl-px-4 qsl-py-3">
                <p>{{ parcel.groups.map((group) => group.recipientCallsign).join('、') }}</p>
                <p class="qsl-mt-1 qsl-break-all qsl-text-gray-500">{{ parcel.parcelId }}</p>
                <p v-if="parcel.auditPending" class="qsl-text-amber-700">审计待补记</p>
              </td>
              <td class="qsl-px-4 qsl-py-3">
                {{ parcelStageText(parcel) }}
                <p v-if="parcel.dispatch">
                  {{ displayTimeText(displayInstant(parcel.dispatch.at, timeZone)) }}
                </p>
              </td>
              <td class="qsl-px-4 qsl-py-3">
                {{ parcelReceiptText(parcel) }}
              </td>
              <td class="qsl-px-4 qsl-py-3">
                <RouterLink
                  class="qsl-underline"
                  :to="{
                    name: 'QslParcelDetail',
                    params: { parcelId: parcel.parcelId },
                    query: {
                      callsignId: instance.callsignId,
                      page,
                      ...(pending ? { pending: 'true' } : {}),
                    },
                  }"
                  >查看</RouterLink
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
    <template v-if="parcels.data.value" #footer>
      <ListPagination
        :page="page"
        :size="parcels.data.value.size"
        :total="parcels.data.value.total"
        @change="turnPage"
      />
    </template>
  </VCard>
</template>
