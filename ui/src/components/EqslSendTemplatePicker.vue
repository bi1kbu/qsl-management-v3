<script setup lang="ts">
import { VButton, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { RequestFailure } from '../api'
import { eqslTemplateApi } from '../eqsl-template-api'
import { eqslMailTemplateApi } from '../eqsl-mail-template-api'
import { useScopedRequest } from '../use-scoped-request'
import HeaderSearchField from './HeaderSearchField.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; kind: 'image' | 'mail'; disabled?: boolean }>()
const emit = defineEmits<{
  select: [value: { id: string; name: string }]
  'access-denied': [failure: RequestFailure]
}>()
const records = useScopedRequest<{
  items: { id: string; name: string; enabled: boolean; auditPending: boolean }[]
  page: number
  size: number
  total: number
}>()
const keyword = ref('')
const applied = ref('')
const page = ref(1)
const load = () =>
  records.run(() =>
    (props.kind === 'image' ? eqslTemplateApi : eqslMailTemplateApi).list(props.callsignId, {
      page: page.value,
      size: 20,
      keyword: applied.value,
    }),
  )
watch([page, () => props.callsignId, () => props.kind], load, { immediate: true })
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function search() {
  applied.value = keyword.value
  if (page.value !== 1) page.value = 1
  else void load()
}
</script>
<template>
  <div class="qsl-space-y-3">
    <form class="qsl-list-toolbar" @submit.prevent="search">
      <HeaderSearchField v-model="keyword" label="搜索模板" placeholder="搜索模板名称" />
      <VButton @click="search">查询模板</VButton>
    </form>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="没有符合条件的模板"
        message="请调整搜索条件，或由卡片业务管理员建立模板。"
      />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li
          v-for="item in records.data.value.items"
          :key="item.id"
          class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-2"
        >
          <span class="qsl-break-words qsl-text-sm"
            >{{ item.name }}{{ !item.enabled ? ' · 已停用' : ''
            }}{{ item.auditPending ? ' · 审计待补记' : '' }}</span
          >
          <VButton
            size="sm"
            :disabled="disabled || !item.enabled || item.auditPending"
            @click="emit('select', { id: item.id, name: item.name })"
            >选用</VButton
          >
        </li>
      </ul>
      <ListPagination
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        @change="(value) => (page = value)"
      />
    </template>
  </div>
</template>
