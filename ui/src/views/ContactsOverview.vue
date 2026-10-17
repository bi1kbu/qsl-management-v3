<script setup lang="ts">
import { VCard } from '@halo-dev/components'
import { onMounted } from 'vue'
import { RouterLink } from 'vue-router'
import { api, type CallsignInstance, type QsoPage } from '../api'
import RequestState from '../components/RequestState.vue'
import QsoTable from '../components/QsoTable.vue'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const { data, loading, failure, run } = useScopedRequest<QsoPage>()
const load = () => run(() => api.qsos(props.instance.callsignId))
onMounted(load)
</script>

<template>
  <div class="qsl-stack">
    <header class="qsl-heading">
      <div>
        <h1>通联业务</h1>
        <p class="qsl-muted">
          {{ instance.callsign }} · 默认活动：{{ instance.defaultActivity.name }}
        </p>
      </div>
      <RouterLink
        v-if="instance.canWrite"
        :to="{ name: 'QslQsoCreate', query: { callsignId: instance.callsignId } }"
        class="qsl-link"
        >录入日志 →</RouterLink
      >
    </header>
    <VCard title="近期通联">
      <RequestState :loading="loading" :failure="failure" @retry="load" />
      <template v-if="data">
        <div v-if="data.items.length === 0" class="qsl-state">
          <h2>尚无通联记录</h2>
          <p>录入一条真实通联后，可在这里查看保存的记录。</p>
        </div>
        <QsoTable v-else :items="data.items.slice(0, 5)" />
        <div class="qsl-footer">
          <span class="qsl-muted">共 {{ data.total }} 条通联</span
          ><RouterLink
            :to="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
            class="qsl-link"
            >查看通联记录 →</RouterLink
          >
        </div>
      </template>
    </VCard>
  </div>
</template>
