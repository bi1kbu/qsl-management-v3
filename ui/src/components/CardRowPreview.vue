<script setup lang="ts">
import { onMounted, watch } from 'vue'
import type { RequestFailure } from '../api'
import { cardApi, type CardListItem, type CardNote } from '../card-api'
import { productionMethodText } from '../card-presentation'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import RequestState from './RequestState.vue'
import LoadingHint from './LoadingHint.vue'

const props = defineProps<{ card: CardListItem }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { timeZone } = useTimeDisplay()
const { data, loading, failure, run } = useScopedRequest<CardNote>()
const read = () => run(() => cardApi.note(props.card.callsignId, props.card.cardId))
onMounted(read)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <RequestState v-if="failure" :loading="false" :failure="failure" @retry="read" />
  <div v-else class="qsl-grid qsl-gap-x-8 qsl-gap-y-3 qsl-text-sm sm:qsl-grid-cols-2">
    <div class="qsl-min-w-0">
      <p class="qsl-font-medium">独立说明</p>
      <div class="qsl-mt-1 qsl-min-h-5" aria-live="polite">
        <p v-if="data" class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-gray-700">
          {{ data.text || '暂无独立说明。' }}
        </p>
        <LoadingHint v-else :loading="loading" label="正在读取说明…" />
      </div>
    </div>
    <dl v-if="!data || data.version === card.version" class="qsl-space-y-1">
      <div class="qsl-flex qsl-flex-wrap qsl-gap-x-2">
        <dt class="qsl-text-gray-500">创建人</dt>
        <dd>{{ card.createdBy }}</dd>
      </div>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-x-2">
        <dt class="qsl-text-gray-500">创建时间</dt>
        <dd>{{ displayTimeText(displayInstant(card.createdAt, timeZone)) }}</dd>
      </div>
      <div v-if="data && card.production" class="qsl-flex qsl-flex-wrap qsl-gap-x-2">
        <dt class="qsl-text-gray-500">制作方式</dt>
        <dd>{{ productionMethodText(card.production.method) }}</dd>
      </div>
    </dl>
    <p v-else class="qsl-text-gray-600">卡片已更新，可打开「查看详情」核对最新办理信息。</p>
  </div>
</template>
