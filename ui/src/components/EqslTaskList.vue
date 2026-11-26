<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { RequestFailure } from '../api'
import { eqslDeliveryApi, eqslTaskLabels, type EqslPage, type EqslTask } from '../eqsl-delivery-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import ListCardHeader from './ListCardHeader.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; kind: 'BUILD' | 'SEND' }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { timeZone } = useTimeDisplay()
const tasks = useScopedRequest<EqslPage<EqslTask>>()
const page = ref(1)
const title = computed(() => (props.kind === 'BUILD' ? '制卡任务' : '发卡任务'))
const load = () => tasks.run(() => eqslDeliveryApi.tasks(props.callsignId, page.value, props.kind))
watch(page, load, { immediate: true })
watch(tasks.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
</script>

<template>
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader :title="title">
        <div class="qsl-list-toolbar"><VButton @click="load">刷新任务</VButton></div>
      </ListCardHeader>
    </template>
    <RequestState :loading="tasks.loading.value" :failure="tasks.failure.value" @retry="load" />
    <template v-if="tasks.data.value">
      <VEmpty v-if="!tasks.data.value.items.length" :title="`暂无${title}`" />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="task in tasks.data.value.items" :key="task.taskId" class="qsl-list-row">
          <div class="qsl-min-w-0 qsl-flex-1 qsl-text-sm">
            <strong>{{ eqslTaskLabels[task.state] }} · {{ task.counts.total }} 项</strong>
            <p class="qsl-text-xs qsl-text-gray-500">
              {{ task.createdBy }} · {{ displayTimeText(displayInstant(task.createdAt, timeZone)) }}
            </p>
            <p v-if="task.reason" class="qsl-break-words">{{ task.reason }}</p>
          </div>
          <VButton
            :route="{
              name: kind === 'BUILD' ? 'QslEqslBuildTask' : 'QslEqslTask',
              params: { taskId: task.taskId },
              query: { callsignId },
            }"
            >查看任务</VButton
          >
        </li>
      </ul>
    </template>
    <template v-if="tasks.data.value" #footer>
      <ListPagination
        :page="page"
        :size="tasks.data.value.size"
        :total="tasks.data.value.total"
        @change="page = $event"
      />
    </template>
  </VCard>
</template>
