<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardDesign, type Page } from '../card-api'
import ListPagination from '../components/ListPagination.vue'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const { data, loading, failure, run } = useScopedRequest<Page<CardDesign>>()
const load = () => run(() => cardApi.designs(props.instance.callsignId, page.value))
watch(page, load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <VCard :title="`${instance.callsign} · 卡款与库存`" :body-class="['!qsl-p-0']">
    <template #actions
      ><VButton
        v-if="instance.permissions.p03Operate"
        type="secondary"
        size="sm"
        :route="{ name: 'QslDesignCreate', query: { callsignId: instance.callsignId } }"
        >新建卡款</VButton
      ></template
    >
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="!data.items.length"
        :title="page === 1 ? '尚无卡款' : '此页没有卡款'"
        message="先保存卡款，再登记该卡款的印刷批次与初始可用库存。"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li
          v-for="design in data.items"
          :key="design.cardDesignId"
          class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-p-4"
        >
          <ImagePreview :image="design.image" :alt="design.name" class="qsl-w-36 qsl-shrink-0" />
          <div class="qsl-min-w-0 qsl-flex-1">
            <RouterLink
              :to="{
                name: 'QslDesignDetail',
                params: { designId: design.cardDesignId },
                query: { callsignId: instance.callsignId },
              }"
              class="qsl-text-sm qsl-font-medium qsl-text-gray-900 hover:qsl-underline"
              >{{ design.name }}</RouterLink
            >
            <p class="qsl-mt-1 qsl-break-all qsl-text-xs qsl-text-gray-500">
              {{ design.cardDesignId }}
            </p>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
              {{ design.createdBy }} ·
              {{ displayTimeText(displayInstant(design.createdAt, timeZone)) }}
            </p>
            <p v-if="design.auditPending" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
              已保存，审计待补记；进入详情继续处理。
            </p>
          </div>
          <VButton
            size="sm"
            :route="{
              name: 'QslDesignDetail',
              params: { designId: design.cardDesignId },
              query: { callsignId: instance.callsignId },
            }"
            >查看批次与库存</VButton
          >
        </li>
      </ul>
    </template>
    <template v-if="data" #footer
      ><ListPagination
        :page="page"
        :size="data.size"
        :total="data.total"
        @change="
          (value) => router.push({ query: { callsignId: instance.callsignId, page: value } })
        "
    /></template>
  </VCard>
</template>
