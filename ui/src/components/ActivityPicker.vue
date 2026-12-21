<script setup lang="ts">
import HeaderSearchField from './HeaderSearchField.vue'
import ListFilterToggle from './ListFilterToggle.vue'
import { VButton, VCard, VEmpty, VModal } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { activityApi } from '../activity-api'
import type { RequestFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'

const props = withDefaults(
  defineProps<{
    callsignId: string
    selectedId?: string
    selectedName?: string
    buttonLabel?: string
    title?: string
    headerTrigger?: boolean
    embedded?: boolean
    includeHistory?: boolean
    disabled: boolean
  }>(),
  {
    buttonLabel: '选择其他活动',
    title: '选择本次活动',
  },
)
const emit = defineEmits<{
  select: [id: string]
  'select-name': [name: string]
  'access-denied': [failure: RequestFailure]
}>()
const records = useScopedRequest<Awaited<ReturnType<typeof activityApi.list>>>()
const open = ref(Boolean(props.embedded))
const searchSlot = computed(() => (props.headerTrigger ? 'center' : 'actions'))
defineExpose({
  open: () => {
    if (!props.disabled) open.value = true
  },
})
const query = ref('')
const appliedQuery = ref('')
const deleted = ref(false)
const page = ref(1)
const load = () =>
  records.run(() =>
    activityApi.list(props.callsignId, {
      query: appliedQuery.value,
      deleted: deleted.value,
      page: page.value,
      size: 10,
    }),
  )
watch(
  open,
  (value) => {
    if (value && !records.data.value) void load()
  },
  { immediate: true },
)
watch(
  () => props.callsignId,
  () => {
    records.clear()
    page.value = 1
    query.value = ''
    appliedQuery.value = ''
    deleted.value = false
    if (props.embedded) void load()
    else open.value = false
  },
)
watch([appliedQuery, deleted, page], () => {
  if (open.value) void load()
})
watch(records.failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})
function search() {
  page.value = 1
  appliedQuery.value = query.value
  void load()
}
function select(id: string, name: string) {
  if (props.disabled) return
  if (!props.embedded) open.value = false
  emit('select', id)
  emit('select-name', name)
}
</script>

<template>
  <div class="qsl-space-y-3">
    <VButton v-if="!headerTrigger && !embedded" :disabled="disabled" @click="open = !open">{{
      open ? '收起活动选择' : selectedName ? `${selectedName} · 更改` : buttonLabel
    }}</VButton>
    <p v-if="selectedId && !headerTrigger && !embedded" class="qsl-text-xs qsl-text-gray-500">
      当前活动：{{ selectedName || selectedId }}
    </p>
    <component
      :is="headerTrigger ? VModal : VCard"
      v-if="open"
      :title="title"
      v-bind="headerTrigger ? { width: 640, mountToBody: true } : {}"
      @close="open = false"
    >
      <template #[searchSlot]>
        <div
          class="qsl-activity-search qsl-flex qsl-flex-wrap qsl-items-end qsl-justify-end qsl-gap-2"
        >
          <ListFilterToggle
            v-if="includeHistory"
            v-model:active="deleted"
            :disabled="disabled"
            @update:active="page = 1"
            >已删除活动</ListFilterToggle
          >
          <HeaderSearchField
            v-model="query"
            label="活动名称搜索"
            placeholder="搜索活动名称"
            :disabled="disabled"
            @keydown.enter.prevent="search"
          />
          <VButton :disabled="disabled" @click="search">查询</VButton>
        </div>
      </template>
      <div class="qsl-space-y-3">
        <RequestState
          :loading="records.loading.value"
          :failure="records.failure.value"
          @retry="load"
        />
        <template v-if="records.data.value">
          <VEmpty
            v-if="!records.data.value.items.length"
            title="没有符合条件的活动"
            :message="
              includeHistory
                ? '可调整搜索条件或已删除活动选项。'
                : '可调整搜索条件；删除的活动不可供新日志选择。'
            "
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="item in records.data.value.items"
              :key="item.id"
              class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-3"
            >
              <p class="qsl-break-words qsl-text-sm">
                {{ item.name }}{{ item.defaultActivity ? ' · 默认活动' : ''
                }}{{ item.deleted ? ' · 已删除' : ''
                }}{{
                  item.auditPending
                    ? includeHistory
                      ? ' · 审计待补记'
                      : ' · 审计待补记，暂不可选择'
                    : ''
                }}
              </p>
              <VButton
                size="sm"
                :disabled="
                  disabled || (!includeHistory && item.auditPending) || item.id === selectedId
                "
                @click="select(item.id, item.name)"
                >{{ item.id === selectedId ? '当前活动' : '选择' }}</VButton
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
    </component>
  </div>
</template>

<style>
@media (max-width: 639px) {
  :is(.modal-header, .card-header):has(.qsl-activity-search) {
    flex-wrap: wrap;
    row-gap: 0.5rem;
  }

  :is(.modal-header-center, .card-header-actions):has(.qsl-activity-search) {
    order: 1;
    flex-basis: 100%;
  }

  .qsl-activity-search .qsl-header-search {
    flex: 1 1 9rem;
  }
}
</style>
