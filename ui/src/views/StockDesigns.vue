<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardDesign, type DesignInventory, type Page } from '../card-api'
import { cardUsageLabel } from '../card-design-usages'
import ListFilterBar from '../components/ListFilterBar.vue'
import ListFilterToggle from '../components/ListFilterToggle.vue'
import ListPagination from '../components/ListPagination.vue'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'
import StockDesignOrderModal from '../components/StockDesignOrderModal.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const orderVisible = ref(false)
const orderDirty = ref(false)
const orderBusy = ref(false)
useUnsavedForm(orderDirty, orderBusy)
const canViewHidden = computed(
  () =>
    props.instance.permissions.p03Manage ||
    (props.instance.blocked && props.instance.permissions.readAudit),
)
const canOpenOrder = computed(
  () =>
    props.instance.permissions.p03Operate ||
    (props.instance.blocked && props.instance.permissions.readAudit),
)
function closeOrder() {
  orderVisible.value = false
  orderDirty.value = false
  orderBusy.value = false
}
function setOrderState(dirty: boolean, busy: boolean) {
  orderDirty.value = dirty
  orderBusy.value = busy
}
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const showDeleted = computed(() => route.query.deleted === 'true' && canViewHidden.value)
const { data, loading, failure, run } = useScopedRequest<Page<CardDesign>>()
const stock = useScopedRequest<{ items: DesignInventory[] }>()
const stockByDesign = computed(
  () => new Map(stock.data.value?.items.map((item) => [item.cardDesignId, item])),
)
const load = async () => {
  stock.clear()
  const result = await run(() =>
    cardApi.designs(
      props.instance.callsignId,
      page.value,
      showDeleted.value ? { deleted: true } : {},
    ),
  )
  if (result?.items.length) {
    await stock.run(() =>
      cardApi.stockSummary(
        props.instance.callsignId,
        result.items.map((item) => item.cardDesignId),
      ),
    )
  }
}
watch([page, showDeleted, () => props.instance.callsignId], load, { immediate: true })
watch([failure, stock.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})
</script>

<template>
  <VCard :title="`${instance.callsign} · 卡款与库存`" :body-class="['!qsl-p-0']">
    <template v-if="instance.permissions.p03Operate" #actions>
      <VButton
        type="secondary"
        :route="{ name: 'QslDesignCreate', query: { callsignId: instance.callsignId } }"
        >新建卡款</VButton
      >
    </template>
    <ListFilterBar v-if="canViewHidden || (canOpenOrder && !showDeleted)">
      <ListFilterToggle
        v-if="canViewHidden"
        :active="showDeleted"
        :route="{
          name: 'QslStock',
          query: { callsignId: instance.callsignId, ...(showDeleted ? {} : { deleted: 'true' }) },
        }"
        >查看已删除</ListFilterToggle
      >
      <template v-if="canOpenOrder && !showDeleted" #actions>
        <VButton @click="orderVisible = true">卡款顺序</VButton>
      </template>
    </ListFilterBar>
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <RequestState :loading="stock.loading.value" :failure="stock.failure.value" @retry="load" />
    <template v-if="data">
      <VEmpty
        v-if="!data.items.length"
        :title="page === 1 ? (showDeleted ? '没有已删除卡款' : '尚无卡款') : '此页没有卡款'"
        :message="
          showDeleted
            ? '软删除的卡款不再用于新建卡片，历史记录保留。'
            : '保存卡款时填写总数，可用量由总数、已占用和申请预占派生。'
        "
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="design in data.items" :key="design.cardDesignId" class="qsl-list-row">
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
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
              每卡 {{ design.qsoCapacity }} 条 ·
              {{ cardUsageLabel(design.usages) }}
              · {{ design.designVersion || '未标设计版本' }} ·
              {{ design.deleted ? '已删除' : design.enabled ? '已上架' : '已下架' }}
            </p>
            <p v-if="design.auditPending" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
              已保存，审计待补记；进入详情继续处理。
            </p>
            <p
              v-if="stockByDesign.get(design.cardDesignId)"
              class="qsl-mt-1 qsl-text-sm qsl-text-gray-700"
            >
              总数 {{ design.totalQuantity }} · 已占用
              {{ stockByDesign.get(design.cardDesignId)?.occupied }} · 申请预占
              {{ stockByDesign.get(design.cardDesignId)?.reserved }} · 可用
              {{ stockByDesign.get(design.cardDesignId)?.available }} · 可用于新建
              {{ stockByDesign.get(design.cardDesignId)?.creatable }}
              <span v-if="stockByDesign.get(design.cardDesignId)?.anomaly" class="qsl-text-red-600">
                · 库存异常，请进入详情核对</span
              >
            </p>
          </div>
          <VButton
            size="sm"
            :route="{
              name: 'QslDesignDetail',
              params: { designId: design.cardDesignId },
              query: { callsignId: instance.callsignId },
            }"
            >查看卡款与库存</VButton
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
          (value) =>
            router.push({
              query: {
                callsignId: instance.callsignId,
                page: value,
                ...(showDeleted ? { deleted: 'true' } : {}),
              },
            })
        "
    /></template>
  </VCard>
  <StockDesignOrderModal
    v-if="orderVisible"
    :instance="instance"
    @state="setOrderState"
    @close="closeOrder"
    @saved="load"
    @access-denied="(failure) => emit('access-denied', failure)"
  />
</template>
