<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardRecordsApi } from '../card-records-api'
import CardTable from '../components/CardTable.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { data, loading, failure, run } =
  useScopedRequest<Awaited<ReturnType<typeof cardRecordsApi.list>>>()
const query = computed(() => ({ callsignId: props.instance.callsignId }))
const canUseTemplates = computed(() => {
  const { p03Operate, p03Manage, canContinueCards, canManageExistingCards } =
    props.instance.permissions
  return p03Operate || p03Manage || canContinueCards || canManageExistingCards
})
const load = () =>
  run(() => cardRecordsApi.list(query.value.callsignId, 1, {}, { deliveryForm: 'ELECTRONIC' }))
watch(query, load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton :route="{ name: 'QslEqslRecords', query }">电子卡记录</VButton>
      <template v-if="canUseTemplates">
        <VButton :route="{ name: 'QslEqslBuild', query }">制卡与任务</VButton>
        <VButton :route="{ name: 'QslEqslSend', query }">发卡与任务</VButton>
        <VButton :route="{ name: 'QslEqslTemplates', query }">电子卡模板</VButton>
        <VButton :route="{ name: 'QslEqslMailTemplates', query }">邮件文字模板</VButton>
      </template>
    </div>
    <VCard title="近期电子卡" :body-class="['!qsl-p-0']">
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <VEmpty
          v-if="!data.items.length"
          title="尚无电子卡记录"
          message="此呼号制成电子卡后，可在这里查看卡片和发送状态。"
        />
        <CardTable v-else :items="data.items.slice(0, 5)" />
      </template>
    </VCard>
  </div>
</template>
