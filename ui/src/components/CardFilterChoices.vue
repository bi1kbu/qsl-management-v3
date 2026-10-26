<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  cardDesignId: string
  batchId: string
}>()
const emit = defineEmits<{
  design: [id: string]
  batch: [id: string]
  'access-denied': [failure: RequestFailure]
}>()
const designPage = ref(1)
const batchPage = ref(1)
const batchLookupId = ref(props.cardDesignId)
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
watch(
  [() => props.instance.callsignId, designPage],
  () => designs.run(() => cardApi.designs(props.instance.callsignId, designPage.value)),
  { immediate: true },
)
watch(
  [() => props.instance.callsignId, batchLookupId, batchPage],
  () =>
    batchLookupId.value
      ? batches.run(() =>
          cardApi.batches(props.instance.callsignId, batchLookupId.value, batchPage.value),
        )
      : batches.clear(),
  { immediate: true },
)
watch([designs.failure, batches.failure], (failures) => {
  failures.forEach((failure) => {
    if (failure?.forbidden) emit('access-denied', failure)
  })
})
function selectDesign(id: string) {
  batchPage.value = 1
  batchLookupId.value = id
  emit('design', id)
}
function lookupBatches() {
  batchPage.value = 1
  batchLookupId.value = props.cardDesignId.trim()
}
</script>

<template>
  <div class="qsl-grid qsl-gap-4 lg:qsl-grid-cols-2">
    <VCard title="选择卡款">
      <RequestState
        :loading="designs.loading.value"
        :failure="designs.failure.value"
        @retry="designs.run(() => cardApi.designs(instance.callsignId, designPage))"
      />
      <VEmpty v-if="designs.data.value && !designs.data.value.items.length" title="没有卡款" />
      <ul v-if="designs.data.value" class="qsl-space-y-2">
        <li v-for="design in designs.data.value.items" :key="design.cardDesignId">
          <VButton
            size="sm"
            :type="cardDesignId === design.cardDesignId ? 'secondary' : 'default'"
            @click="selectDesign(design.cardDesignId)"
          >
            {{ design.name }}{{ design.enabled ? '' : '（已停用）' }}
          </VButton>
          <span class="qsl-ml-2 qsl-break-all qsl-text-xs qsl-text-gray-500">{{
            design.cardDesignId
          }}</span>
        </li>
      </ul>
      <ListPagination
        v-if="designs.data.value"
        :page="designPage"
        :size="designs.data.value.size"
        :total="designs.data.value.total"
        @change="designPage = $event"
      />
    </VCard>
    <VCard title="选择批次">
      <p v-if="!cardDesignId" class="qsl-text-sm qsl-text-gray-500">先选择或输入卡款编号。</p>
      <template v-else>
        <VButton v-if="batchLookupId !== cardDesignId" size="sm" @click="lookupBatches"
          >按当前卡款编号读取批次</VButton
        >
        <template v-else>
          <RequestState
            :loading="batches.loading.value"
            :failure="batches.failure.value"
            @retry="
              batches.run(() => cardApi.batches(instance.callsignId, batchLookupId, batchPage))
            "
          />
          <VEmpty v-if="batches.data.value && !batches.data.value.items.length" title="没有批次" />
          <ul v-if="batches.data.value" class="qsl-space-y-2">
            <li v-for="batch in batches.data.value.items" :key="batch.batchId">
              <VButton
                size="sm"
                :type="batchId === batch.batchId ? 'secondary' : 'default'"
                @click="emit('batch', batch.batchId)"
              >
                {{ batch.name }}{{ batch.enabled ? '' : '（已停用）' }}
              </VButton>
              <span class="qsl-ml-2 qsl-break-all qsl-text-xs qsl-text-gray-500">{{
                batch.batchId
              }}</span>
            </li>
          </ul>
          <ListPagination
            v-if="batches.data.value"
            :page="batchPage"
            :size="batches.data.value.size"
            :total="batches.data.value.total"
            @change="batchPage = $event"
          />
        </template>
      </template>
    </VCard>
  </div>
</template>
