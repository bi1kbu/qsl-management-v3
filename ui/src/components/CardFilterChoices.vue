<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { CallsignInstance } from '../api'
import { cardApi, type CardDesign, type Page } from '../card-api'
import { cardUsageLabel } from '../card-design-usages'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{
  instance: CallsignInstance
  cardDesignId: string
}>()
const emit = defineEmits<{
  design: [id: string]
}>()
const designPage = ref(1)
const designs = useScopedRequest<Page<CardDesign>>()
watch(
  [() => props.instance.callsignId, designPage],
  () => designs.run(() => cardApi.designs(props.instance.callsignId, designPage.value)),
  { immediate: true },
)
</script>

<template>
  <div class="qsl-space-y-4">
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
            @click="emit('design', design.cardDesignId)"
          >
            {{ design.name }} · {{ cardUsageLabel(design.usages)
            }}{{ design.enabled ? '' : '（已停用）' }}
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
  </div>
</template>
