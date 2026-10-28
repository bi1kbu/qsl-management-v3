<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import { cardApi, type CardBatch, type CardDesign, type CardType, type Page } from '../card-api'
import type { RequestFailure } from '../api'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import ImagePreview from './ImagePreview.vue'

const props = defineProps<{ callsignId: string; usage: CardType; disabled: boolean }>()
const design = defineModel<CardDesign>('design')
const batch = defineModel<CardBatch>('batch')
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
const designPage = ref(1)
const batchPage = ref(1)
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.callsignId, designPage.value, { selectable: true, usage: props.usage }),
  )
const loadBatches = () => {
  const selected = design.value
  if (!selected) return batches.clear()
  return batches.run(() =>
    cardApi.batches(props.callsignId, selected.cardDesignId, batchPage.value, {
      selectable: true,
      usage: props.usage,
    }),
  )
}
watch(
  [() => props.callsignId, () => props.usage],
  () => {
    design.value = undefined
    batch.value = undefined
    designs.clear()
    batches.clear()
    designPage.value = 1
    batchPage.value = 1
    void loadDesigns()
  },
  { immediate: true },
)
watch(designPage, loadDesigns)
watch(batchPage, loadBatches)
watch(design, () => {
  batch.value = undefined
  batchPage.value = 1
  void loadBatches()
})
watch([designs.failure, batches.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
</script>
<template>
  <VCard title="选择回卡卡款与印刷批次">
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
        message="请先到库存管理登记支持此类型的已上架卡款和可用批次。"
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
          <span>{{ item.name }} · {{ item.designVersion || '未记录卡款版本' }}</span>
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
        :loading="batches.loading.value"
        :failure="batches.failure.value"
        @retry="loadBatches"
      />
      <template v-if="batches.data.value">
        <VEmpty
          v-if="!batches.data.value.items.length"
          title="没有可选印刷批次"
          message="请先到库存管理登记可用批次。"
        />
        <fieldset v-else :disabled="disabled" class="qsl-space-y-3">
          <label
            v-for="item in batches.data.value.items"
            :key="item.batchId"
            class="qsl-flex qsl-gap-3 qsl-text-sm"
          >
            <input
              v-model="batch"
              type="radio"
              name="reply-batch"
              :value="item"
              :disabled="
                item.auditPending ||
                item.deleted ||
                !item.enabled ||
                item.anomaly ||
                item.available <= 0
              "
            />
            <span>{{ item.name }} · 当前可用 {{ item.available }}</span>
          </label>
        </fieldset>
        <ListPagination
          :page="batchPage"
          :size="batches.data.value.size"
          :total="batches.data.value.total"
          :disabled="disabled"
          @change="batchPage = $event"
        />
      </template>
    </template>
  </VCard>
</template>
