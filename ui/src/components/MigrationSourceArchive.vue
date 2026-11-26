<script setup lang="ts">
import TableSortHeader from './TableSortHeader.vue'
import type { OrderDirection } from '../table-order'
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  migrationApi,
  type MigrationArchivePage,
  type MigrationArchivedSource,
} from '../migration-api'
import { requestFailure } from '../request-failure'
import ListFilterBar from './ListFilterBar.vue'
import ListPagination from './ListPagination.vue'

const order = ref<OrderDirection>('ASC')
function sortRows(next: OrderDirection) {
  order.value = next
  void loadArchive()
}
const props = defineProps<{ jobId: string }>()
const emit = defineEmits<{ forbidden: [error: unknown] }>()
const archive = ref<MigrationArchivePage>()
const kinds = ref<string[]>([])
const kind = ref('')
const appliedKind = ref('')
const requestedPage = ref(1)
const source = ref<MigrationArchivedSource>()
const sourceOrdinal = ref<number>()
const loading = ref(false)
const sourceLoading = ref(false)
const denied = ref(false)
const error = ref('')
const sourceError = ref('')
const busy = computed(() => loading.value || sourceLoading.value || denied.value)
let listRequest = 0
let sourceRequest = 0
let disposed = false

function closeSource() {
  sourceRequest++
  source.value = undefined
  sourceOrdinal.value = undefined
  sourceLoading.value = false
  sourceError.value = ''
}

function clearArchive() {
  listRequest++
  closeSource()
  archive.value = undefined
  kinds.value = []
  kind.value = ''
  appliedKind.value = ''
  requestedPage.value = 1
  loading.value = false
  error.value = ''
}

function failureMessage(cause: unknown) {
  const failure = requestFailure(cause)
  if (failure.forbidden) {
    denied.value = true
    clearArchive()
    emit('forbidden', cause)
    return '当前账号无权查阅迁移原资料，请使用超级管理员账号。'
  }
  return failure.message
}

async function loadArchive(page = 1, selectedKind = appliedKind.value) {
  if (denied.value || disposed) return
  closeSource()
  const request = ++listRequest
  const jobId = props.jobId
  requestedPage.value = page
  appliedKind.value = selectedKind
  loading.value = true
  error.value = ''
  archive.value = undefined
  try {
    const result = await migrationApi.archive(jobId, page, selectedKind, order.value)
    if (disposed || request !== listRequest || props.jobId !== jobId) return
    archive.value = result
    kinds.value = result.kinds
  } catch (cause) {
    if (!disposed && request === listRequest && props.jobId === jobId)
      error.value = failureMessage(cause)
  } finally {
    if (!disposed && request === listRequest) loading.value = false
  }
}

async function openSource(ordinal: number) {
  if (denied.value || disposed) return
  closeSource()
  const request = ++sourceRequest
  const jobId = props.jobId
  sourceOrdinal.value = ordinal
  sourceLoading.value = true
  try {
    const result = await migrationApi.archivedSource(jobId, ordinal)
    if (disposed || request !== sourceRequest || props.jobId !== jobId) return
    source.value = result
  } catch (cause) {
    if (!disposed && request === sourceRequest && props.jobId === jobId)
      sourceError.value = failureMessage(cause)
  } finally {
    if (!disposed && request === sourceRequest) sourceLoading.value = false
  }
}

function retrySource() {
  if (sourceOrdinal.value !== undefined) void openSource(sourceOrdinal.value)
}

function resetArchive() {
  kind.value = ''
  return loadArchive(1, '')
}

watch(
  () => props.jobId,
  () => {
    clearArchive()
    denied.value = false
    void loadArchive()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  disposed = true
  clearArchive()
})
</script>

<template>
  <VCard title="原资料核对" :body-class="['!qsl-p-0']">
    <div class="qsl-p-4">
      <VAlert
        type="warning"
        :closable="false"
        title="原资料仅供超级管理员对账"
        description="请勿转发含私人联系方式或密钥的原资料。可逐条打开核对，每次查看都会记入审计日志。"
      />
    </div>
    <ListFilterBar v-if="!denied">
      <FormKit
        v-model="kind"
        type="select"
        label="来源类型"
        :options="[
          { label: '全部类型', value: '' },
          ...kinds.map((value) => ({ label: value, value })),
        ]"
        :disabled="busy"
        :delay="0"
      />
      <template #actions>
        <VButton :disabled="busy" @click="loadArchive(1, kind)">查询</VButton>
        <VButton :disabled="busy" @click="resetArchive">清除筛选</VButton>
      </template>
    </ListFilterBar>
    <VAlert
      v-if="error"
      class="qsl-m-4"
      type="error"
      :closable="false"
      title="读取原资料目录失败"
      :description="error"
    >
      <template v-if="!denied" #actions
        ><VButton :disabled="busy" @click="loadArchive(requestedPage)">重试</VButton></template
      >
    </VAlert>
    <p v-if="loading" class="qsl-p-4" role="status">正在读取原资料目录…</p>
    <VEmpty
      v-else-if="archive && !archive.items.length"
      title="没有符合条件的原资料"
      message="可清除类型筛选后重新读取。"
    />
    <div v-else-if="archive" class="qsl-overflow-x-auto">
      <table class="qsl-data-table">
        <thead>
          <tr>
            <TableSortHeader label="序号" :direction="order" :disabled="busy" @sort="sortRows" />
            <th>来源类型</th>
            <th>原记录编号</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in archive.items" :key="item.ordinal">
            <td>{{ item.ordinal }}</td>
            <td>{{ item.kind }}</td>
            <td class="qsl-break-all">{{ item.name }}</td>
            <td>
              <VButton size="sm" :disabled="busy" @click="openSource(item.ordinal)"
                >查看原文</VButton
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="archive" class="qsl-p-4">
      <ListPagination
        :page="archive.page"
        :size="20"
        :total="archive.total"
        :disabled="busy"
        @change="loadArchive($event)"
      />
    </div>
    <div
      v-if="sourceLoading || source || sourceError"
      class="qsl-space-y-3 qsl-border-t qsl-border-gray-100 qsl-p-4"
    >
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-3">
        <p class="qsl-break-all qsl-font-medium">
          原资料 {{ sourceOrdinal
          }}<span v-if="source"> · {{ source.kind }} · {{ source.name }}</span>
        </p>
        <VButton size="sm" @click="closeSource">关闭原文</VButton>
      </div>
      <p v-if="sourceLoading" role="status">正在读取原文并记录审计…</p>
      <VAlert
        v-else-if="sourceError"
        type="error"
        :closable="false"
        title="读取原文失败"
        :description="sourceError"
      >
        <template v-if="!denied" #actions><VButton @click="retrySource">重试</VButton></template>
      </VAlert>
      <pre
        v-else-if="source"
        class="qsl-max-h-[32rem] qsl-overflow-auto qsl-whitespace-pre-wrap qsl-break-all qsl-rounded qsl-bg-gray-50 qsl-p-3 qsl-text-xs"
        >{{ source.originalJson }}</pre
      >
    </div>
  </VCard>
</template>
