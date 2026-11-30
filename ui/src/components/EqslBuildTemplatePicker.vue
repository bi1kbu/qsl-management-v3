<script setup lang="ts">
import { VButton, VEmpty } from '@halo-dev/components'
import { ref, watch } from 'vue'
import type { RequestFailure } from '../api'
import { eqslTemplateApi, type EqslTemplatePage } from '../eqsl-template-api'
import { useScopedRequest } from '../use-scoped-request'
import HeaderSearchField from './HeaderSearchField.vue'
import ImagePreview from './ImagePreview.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ callsignId: string; selectedId?: string; disabled?: boolean }>()
const emit = defineEmits<{
  select: [template: { id: string; name: string }]
  'access-denied': [failure: RequestFailure]
}>()
const records = useScopedRequest<EqslTemplatePage>()
const page = ref(1)
const keyword = ref('')
const applied = ref('')
const load = () =>
  records.run(() =>
    eqslTemplateApi.list(props.callsignId, {
      page: page.value,
      size: 9,
      keyword: applied.value,
      availableOnly: true,
    }),
  )

watch([page, () => props.callsignId], load, { immediate: true })
watch(records.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})

function search() {
  applied.value = keyword.value
  if (page.value === 1) void load()
  else page.value = 1
}
</script>

<template>
  <section class="qsl-space-y-3" aria-label="卡图模板">
    <form class="qsl-list-toolbar" @submit.prevent="search">
      <HeaderSearchField v-model="keyword" label="搜索卡图模板" placeholder="搜索模板名称" />
      <VButton @click="search">查询模板</VButton>
    </form>
    <RequestState :loading="records.loading.value" :failure="records.failure.value" @retry="load" />
    <template v-if="records.data.value">
      <VEmpty
        v-if="!records.data.value.items.length"
        title="此页没有可用卡图模板"
        message="可调整搜索条件或页码，也可请卡片业务管理员检查模板及其底图。"
      />
      <ul v-else class="qsl-grid qsl-gap-3 sm:qsl-grid-cols-2 xl:qsl-grid-cols-3">
        <li v-for="template in records.data.value.items" :key="template.id" class="qsl-min-w-0">
          <button
            type="button"
            class="qsl-flex qsl-h-full qsl-w-full qsl-flex-col qsl-gap-2 qsl-rounded qsl-border-2 qsl-p-3 qsl-text-left focus-visible:qsl-outline focus-visible:qsl-outline-2 focus-visible:qsl-outline-offset-2 disabled:qsl-cursor-not-allowed"
            :class="selectedId === template.id ? 'qsl-border-blue-600' : 'qsl-border-gray-200'"
            :aria-pressed="selectedId === template.id"
            :aria-label="template.name"
            :disabled="disabled"
            @click="emit('select', { id: template.id, name: template.name })"
          >
            <strong class="qsl-break-words qsl-text-sm">{{ template.name }}</strong>
            <ImagePreview
              class="template-background qsl-w-full qsl-rounded qsl-bg-gray-50 qsl-p-2"
              :image="template.image"
              :alt="`${template.name}底图`"
              preview-only
            />
          </button>
        </li>
      </ul>
      <ListPagination
        v-if="records.data.value.total > records.data.value.size || page > 1"
        :page="page"
        :size="records.data.value.size"
        :total="records.data.value.total"
        @change="(value) => (page = value)"
      />
    </template>
  </section>
</template>

<style scoped>
.template-background :deep(img) {
  width: 100%;
  height: 9rem;
}
</style>
