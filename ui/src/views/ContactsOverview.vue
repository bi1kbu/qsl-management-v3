<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { onMounted, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type CallsignInstance, type QsoPage, type RequestFailure } from '../api'
import RequestState from '../components/RequestState.vue'
import QsoTable from '../components/QsoTable.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const { data, loading, failure, run } = useScopedRequest<QsoPage>()
const load = () => run(() => api.qsos(props.instance.callsignId))
onMounted(load)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
</script>

<template>
  <div class="qsl-space-y-4">
    <p class="qsl-text-xs qsl-text-gray-500">
      {{ instance.callsign }} · 默认活动：{{ instance.defaultActivity.name }}
    </p>
    <VCard title="活动与分类候选">
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
        维护本实例的活动、呼号后缀和分类候选。新日志可选择活动并逐项采用候选，已有通联及卡片保留原快照。
      </p>
      <VButton :route="{ name: 'QslActivities', query: { callsignId: instance.callsignId } }"
        >活动管理</VButton
      >
    </VCard>
    <VCard title="近期通联" :body-class="['!qsl-p-0']">
      <template #actions>
        <VButton
          v-if="instance.permissions.p02Operate"
          type="secondary"
          size="sm"
          :route="{ name: 'QslQsoCreate', query: { callsignId: instance.callsignId } }"
          >录入日志</VButton
        >
      </template>
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <VEmpty
          v-if="data.items.length === 0"
          title="尚无通联记录"
          message="录入一条真实通联后，可在这里查看保存的记录。"
        />
        <QsoTable v-else :items="data.items.slice(0, 5)" />
      </template>
      <template v-if="data" #footer>
        <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
          <span class="qsl-text-xs qsl-text-gray-500">共 {{ data.total }} 条通联</span>
          <RouterLink
            :to="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
            class="qsl-text-sm qsl-font-medium qsl-text-gray-700 hover:qsl-text-gray-900 hover:qsl-underline"
            >查看通联记录 →</RouterLink
          >
        </div>
      </template>
    </VCard>
  </div>
</template>
