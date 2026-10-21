<script setup lang="ts">
import { VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance, type QsoPage, type RequestFailure } from '../api'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const { data, loading, failure, run } = useScopedRequest<QsoPage>()
const load = () => run(() => api.qsos(props.instance.callsignId, page.value))
watch(page, load, { immediate: true })
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
const turnPage = (value: number) =>
  router.push({ query: { callsignId: props.instance.callsignId, page: value } })
</script>

<template>
  <VCard :title="`${instance.callsign} · 通联记录`" :body-class="['!qsl-p-0']">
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
        :title="page === 1 ? '尚无通联记录' : '此页没有记录'"
        :message="
          page === 1 ? '从录入日志开始保存本实例的真实通联。' : '可返回上一页查看已有记录。'
        "
      />
      <QsoTable v-else :items="data.items" :page="page" />
    </template>
    <template v-if="data" #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
        <span class="qsl-text-xs qsl-text-gray-500"
          >共 {{ data.total }} 条 · 第 {{ page }} 页 · 每页 {{ data.size }} 条</span
        >
        <div class="qsl-flex qsl-items-center qsl-gap-2">
          <VButton size="sm" :disabled="page <= 1" @click="turnPage(page - 1)">上一页</VButton>
          <VButton size="sm" :disabled="page * data.size >= data.total" @click="turnPage(page + 1)"
            >下一页</VButton
          >
        </div>
      </div>
    </template>
  </VCard>
</template>
