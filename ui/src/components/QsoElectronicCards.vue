<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardRecordsApi, electronicAttemptStatus, electronicCardStatus } from '../card-records-api'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'
const props = defineProps<{ instance: CallsignInstance; qsoId: string }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const state = useScopedRequest<Awaited<ReturnType<typeof cardRecordsApi.forQso>>>()
const load = () => state.run(() => cardRecordsApi.forQso(props.instance.callsignId, props.qsoId))
watch([() => props.instance.callsignId, () => props.qsoId], load, { immediate: true })
watch(state.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>
<template>
  <VCard title="电子卡办理">
    <RequestState :loading="state.loading.value" :failure="state.failure.value" @retry="load" />
    <template v-if="state.data.value">
      <p v-if="!state.data.value.items.length" class="qsl-text-sm qsl-text-gray-500">
        尚无电子卡记录。
      </p>
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li
          v-for="card in state.data.value.items"
          :key="card.cardId"
          class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-3"
        >
          <div>
            <p>{{ electronicCardStatus(card) }}</p>
            <p class="qsl-text-xs qsl-text-gray-500">{{ electronicAttemptStatus(card) }}</p>
            <p class="qsl-text-xs qsl-break-all">{{ card.cardId }}</p>
          </div>
          <VButton
            :route="{
              name: 'QslEqslCardDetail',
              params: { cardId: card.cardId },
              query: { callsignId: instance.callsignId },
            }"
            >查看电子卡</VButton
          >
        </li>
      </ul>
    </template>
  </VCard>
</template>
