<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { onMounted, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { CallsignInstance, RequestFailure } from '../api'
import { cardApi, type CardListItem, type Page } from '../card-api'
import CardTable from '../components/CardTable.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { data, loading, failure, run } = useScopedRequest<Page<CardListItem>>()
const load = () => run(() => cardApi.cards(props.instance.callsignId))
onMounted(load)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
      <VButton :route="{ name: 'QslStock', query: { callsignId: instance.callsignId } }"
        >库存管理</VButton
      >
      <VButton
        v-if="instance.permissions.p03Operate"
        type="secondary"
        :route="{ name: 'QslCardCreate', query: { callsignId: instance.callsignId } }"
        >创建 QSL 卡片</VButton
      >
      <VButton
        v-if="instance.permissions.canContinueCards"
        :route="{ name: 'QslParcelCreate', query: { callsignId: instance.callsignId } }"
        >卡片打包</VButton
      >
      <VButton :route="{ name: 'QslParcels', query: { callsignId: instance.callsignId } }"
        >包裹投递</VButton
      >
    </div>
    <VButton :route="{ name: 'QslEyeballExchanges', query: { callsignId: instance.callsignId } }"
      >眼球换卡</VButton
    >
    <VButton :route="{ name: 'QslReceivedItems', query: { callsignId: instance.callsignId } }"
      >已收卡片</VButton
    >
    <VCard title="近期卡片" :body-class="['!qsl-p-0']">
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data"
        ><VEmpty
          v-if="data.items.length === 0"
          title="尚无卡片记录"
          message="在库存管理录入卡款及总数，然后选择真实通联创建卡片。" /><CardTable
          v-else
          :items="data.items.slice(0, 5)"
      /></template>
      <template v-if="data" #footer
        ><div class="qsl-flex qsl-flex-wrap qsl-justify-between qsl-gap-3">
          <span class="qsl-text-xs qsl-text-gray-500">共 {{ data.total }} 张卡片</span
          ><RouterLink
            :to="{ name: 'QslCardRecords', query: { callsignId: instance.callsignId } }"
            class="qsl-text-sm qsl-underline"
            >查看卡片记录 →</RouterLink
          >
        </div></template
      >
    </VCard>
  </div>
</template>
