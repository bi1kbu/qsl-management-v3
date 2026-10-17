<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance, type QsoPage } from '../api'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => {
  const value = Number(route.query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
})
const { data, loading, failure, run } = useScopedRequest<QsoPage>()
const load = () => run(() => api.qsos(props.instance.callsignId, page.value))
watch(page, load, { immediate: true })
const turnPage = (value: number) =>
  router.push({ query: { callsignId: props.instance.callsignId, page: value } })
</script>

<template>
  <div class="qsl-stack">
    <header class="qsl-heading">
      <h1>通联记录</h1>
      <RouterLink
        v-if="instance.canWrite"
        :to="{ name: 'QslQsoCreate', query: { callsignId: instance.callsignId } }"
        class="qsl-link"
        >录入日志 →</RouterLink
      >
    </header>
    <VCard>
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <div v-if="data.items.length === 0" class="qsl-state">
          <h2>{{ page === 1 ? '尚无通联记录' : '此页没有记录' }}</h2>
          <p>
            {{ page === 1 ? '从录入日志开始保存本实例的真实通联。' : '可返回上一页查看已有记录。' }}
          </p>
        </div>
        <QsoTable v-else :items="data.items" />
        <div class="qsl-footer">
          <span class="qsl-muted"
            >共 {{ data.total }} 条 · 第 {{ page }} 页 · 每页 {{ data.size }} 条</span
          >
          <div class="qsl-actions">
            <VButton :disabled="page <= 1" @click="turnPage(page - 1)">上一页</VButton
            ><VButton :disabled="page * data.size >= data.total" @click="turnPage(page + 1)"
              >下一页</VButton
            >
          </div>
        </div>
      </template>
    </VCard>
  </div>
</template>
