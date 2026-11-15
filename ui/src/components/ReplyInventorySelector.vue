<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import {
  cardApi,
  type DesignInventory,
  type CardDesign,
  type CardType,
  type Page,
} from '../card-api'
import type { RequestFailure } from '../api'
import { cardUsageLabel } from '../card-design-usages'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import ImagePreview from './ImagePreview.vue'

const props = defineProps<{ callsignId: string; usage: CardType; disabled: boolean }>()
const design = defineModel<CardDesign>('design')
const inventory = defineModel<DesignInventory>('inventory')
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const designs = useScopedRequest<Page<CardDesign>>()
const stock = useScopedRequest<DesignInventory>()
const designPage = ref(1)
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.callsignId, designPage.value, { selectable: true, usage: props.usage }),
  )
const loadStock = () => {
  const selected = design.value
  inventory.value = undefined
  return selected
    ? stock.run(() => cardApi.designInventory(props.callsignId, selected.cardDesignId))
    : stock.clear()
}
watch(stock.data, (value) => (inventory.value = value))
watch(
  [() => props.callsignId, () => props.usage],
  () => {
    design.value = undefined
    inventory.value = undefined
    designs.clear()
    stock.clear()
    designPage.value = 1
    void loadDesigns()
  },
  { immediate: true },
)
watch(designPage, loadDesigns)
watch(design, loadStock)
watch([designs.failure, stock.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
</script>
<template>
  <VCard title="选择回卡卡款">
    <VButton :disabled="disabled" @click="loadDesigns">重新读取卡款候选</VButton>
    <RequestState
      :loading="designs.loading.value"
      :failure="designs.failure.value"
      @retry="loadDesigns"
    />
    <template v-if="designs.data.value">
      <VEmpty
        v-if="!designs.data.value.items.length"
        title="没有可选卡款"
        message="请先到库存管理登记支持此类型的已上架卡款及总数。"
      />
      <fieldset v-else :disabled="disabled" class="qsl-space-y-3">
        <label
          v-for="item in designs.data.value.items"
          :key="item.cardDesignId"
          class="qsl-flex qsl-gap-3 qsl-text-sm"
        >
          <input
            v-model="design"
            type="radio"
            name="reply-design"
            :value="item"
            :disabled="item.auditPending || item.deleted || !item.enabled"
          />
          <span
            >{{ item.name }} · {{ cardUsageLabel(item.usages) }} ·
            {{ item.designVersion || '未记录卡款版本' }}</span
          >
        </label>
      </fieldset>
      <ListPagination
        :page="designPage"
        :size="designs.data.value.size"
        :total="designs.data.value.total"
        :disabled="disabled"
        @change="designPage = $event"
      />
    </template>
    <template v-if="design">
      <ImagePreview :image="design.image" :alt="design.name" class="qsl-my-3" />
      <RequestState
        :loading="stock.loading.value"
        :failure="stock.failure.value"
        @retry="loadStock"
      />
      <p
        v-if="inventory"
        class="qsl-my-3 qsl-text-sm"
        :class="{ 'qsl-text-red-600': inventory.anomaly }"
      >
        总数 {{ inventory.totalQuantity }} · 已占用 {{ inventory.occupied }} · 申请预占
        {{ inventory.reserved }} · 可用 {{ inventory.available }}
        <span v-if="inventory.anomaly"> · 库存异常，暂停建卡</span>
      </p>
    </template>
  </VCard>
</template>
