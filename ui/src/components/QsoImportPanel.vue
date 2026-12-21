<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { requestFailure } from '../api'
import ActivityPicker from './ActivityPicker.vue'
import ListDisclosure from './ListDisclosure.vue'
import ListFilterBar from './ListFilterBar.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
import {
  importApi,
  type ImportBatch,
  type ImportEntries,
  type ImportEntry,
  type ImportFormat,
  type ImportOriginalInfo,
  type ImportPreview,
} from '../import-api'
import { useScopedRequest } from '../use-scoped-request'
import { useListExpansion } from '../use-list-expansion'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { qsoDetailFields } from '../qso-details'
import { formatFieldValue } from '../power'

const props = defineProps<{ instance: CallsignInstance; batchId?: string; embedded?: boolean }>()
const emit = defineEmits<{
  'open-batch': [id: string]
  'access-denied': [failure: RequestFailure]
  'import-started': []
  'import-completed': []
}>()
const { timeZone } = useTimeDisplay()
const batchId = computed(() => props.batchId ?? '')
const canWrite = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const formats: { value: ImportFormat; label: string }[] = [
  { value: 'ADI', label: 'ASCII ADI' },
  { value: 'ADI_UTF8', label: '非标准 UTF-8 ADI（Unicode 码点长度）' },
  { value: 'ADX', label: 'UTF-8 ADX' },
  { value: 'CABRILLO_RST', label: 'Cabrillo（RST＋单项交换）' },
  { value: 'CABRILLO_GRID', label: 'Cabrillo（无 RST 网格交换）' },
]
const format = ref<ImportFormat>('ADI')
const isCabrillo = computed(() => format.value.startsWith('CABRILLO_'))
const maxOriginalFileSize = 16 * 1024 * 1024
const file = ref<File>()
const fileError = ref('')
const sourceLabel = ref('')
const sourceLibrary = ref('')
const sourceIdField = ref('')
const selectedActivity = ref('')
const selectedActivityName = ref('')
const acknowledgeMissingIdentity = ref(false)
const listRequest = useScopedRequest<Awaited<ReturnType<typeof importApi.list>>>()
interface BatchDetail {
  batch: ImportBatch
  preview?: ImportPreview
  entries?: ImportEntries
  original?: ImportOriginalInfo
}
const detailRequest = useScopedRequest<BatchDetail>()
const list = computed(() => listRequest.data.value)
const detail = computed(() => detailRequest.data.value)
const batch = computed(() => detail.value?.batch)
const preview = computed(() => detail.value?.preview)
const entries = computed(() => detail.value?.entries)
const original = computed(() => detail.value?.original)
const originalBatchId = ref('')
const page = ref(1)
const { expandedId, toggle } = useListExpansion(() =>
  [props.instance.callsignId, batchId.value, page.value, format.value].join(':'),
)
const formatBatchId = ref('')
const busy = ref(false)
const progressFailure = ref<RequestFailure>()
let progressTimer: ReturnType<typeof setTimeout> | undefined
let progressRevision = 0
defineExpose({ busy })
const loading = computed(() =>
  batchId.value ? detailRequest.loading.value : listRequest.loading.value,
)
const failure = computed(() =>
  batchId.value
    ? (detailRequest.failure.value ?? progressFailure.value)
    : listRequest.failure.value,
)
const error = ref('')
const isStructured = computed(() => batch.value?.format === 'STRUCTURED')
const isDraft = computed(() => batch.value?.state === 'DRAFT' && !isStructured.value)
const processing = computed(
  () => batch.value?.state === 'PREPARING' || batch.value?.state === 'RUNNING',
)
const hasGlobalIssues = computed(() => (preview.value?.issues.length ?? 0) > 0)
const needsMissingAcknowledgement = computed(() => (preview.value?.missingIdentity ?? 0) > 0)
const canConfirm = computed(
  () =>
    canWrite.value &&
    !!batch.value &&
    isDraft.value &&
    !!preview.value &&
    preview.value.total > 0 &&
    !hasGlobalIssues.value &&
    ((!sourceLibrary.value.trim() && !sourceIdField.value) ||
      (!!sourceLibrary.value.trim() && !!sourceIdField.value)) &&
    (!needsMissingAcknowledgement.value || acknowledgeMissingIdentity.value),
)

async function loadList() {
  const callsignId = props.instance.callsignId
  error.value = ''
  await listRequest.run(() => importApi.list(callsignId, page.value, 20))
}

async function loadDetail() {
  cancelProgressRefresh()
  progressFailure.value = undefined
  const callsignId = props.instance.callsignId
  const id = batchId.value
  if (!id) return
  const previous = batch.value
  const currentPage = page.value
  error.value = ''
  const result = await detailRequest.run(async () => {
    const loadedBatch = await importApi.get(callsignId, id)
    const cachedOriginal = originalBatchId.value === loadedBatch.id ? original.value : undefined
    const [originalInfo, previewResult, entriesResult] = await Promise.all([
      loadedBatch.attachmentName
        ? (cachedOriginal ?? importApi.original(callsignId, id))
        : undefined,
      loadedBatch.state === 'DRAFT' && loadedBatch.format !== 'STRUCTURED'
        ? importApi.preview(
            callsignId,
            id,
            formatBatchId.value === id ? format.value : (loadedBatch.format ?? 'ADI'),
            currentPage,
            20,
          )
        : Promise.resolve(undefined),
      loadedBatch.state === 'DRAFT' || loadedBatch.state === 'UPLOADING'
        ? Promise.resolve(undefined)
        : importApi.entries(callsignId, id, currentPage, 20),
    ])
    return {
      batch: loadedBatch,
      preview: previewResult,
      entries: entriesResult,
      original: originalInfo,
    }
  })
  if (!result) return
  if (formatBatchId.value !== result.batch.id) {
    if (result.batch.format !== 'STRUCTURED') format.value = result.batch.format ?? 'ADI'
    selectedActivity.value = result.batch.activityId ?? props.instance.defaultActivity.activityId
    selectedActivityName.value = result.batch.activityId ? '' : props.instance.defaultActivity.name
    sourceLabel.value = result.batch.sourceLabel ?? ''
    sourceLibrary.value = result.batch.sourceLibrary ?? ''
    sourceIdField.value = result.batch.sourceIdField ?? ''
    formatBatchId.value = result.batch.id
  }
  originalBatchId.value = result.batch.id
  reportCompletion(previous, result.batch)
  scheduleProgressRefresh()
}

function reportCompletion(previous: ImportBatch | undefined, next: ImportBatch) {
  if (next.state === 'COMPLETED' && (previous?.id !== next.id || previous.state !== 'COMPLETED')) {
    emit('import-completed')
  }
}

function cancelProgressRefresh() {
  progressRevision++
  clearTimeout(progressTimer)
  progressTimer = undefined
}

function scheduleProgressRefresh() {
  if (!processing.value) return
  const revision = progressRevision
  progressTimer = setTimeout(() => void refreshProgress(revision), 3000)
}

async function refreshProgress(revision: number) {
  const previous = detail.value
  if (!previous || revision !== progressRevision) return
  const callsignId = props.instance.callsignId
  const id = batchId.value
  const currentPage = page.value
  try {
    const next = await importApi.get(callsignId, id)
    if (revision !== progressRevision) return
    // The results endpoint audits source reads; only reload rows when progress has changed.
    const changed =
      next.state !== previous.batch.state ||
      Object.entries(next.counts).some(([state, count]) => count !== previous.batch.counts[state])
    const nextEntries = changed
      ? await importApi.entries(callsignId, id, currentPage, 20)
      : previous.entries
    if (revision !== progressRevision) return
    detailRequest.data.value = { ...previous, batch: next, entries: nextEntries }
    reportCompletion(previous.batch, next)
    scheduleProgressRefresh()
  } catch (cause) {
    if (revision !== progressRevision) return
    progressFailure.value = requestFailure(cause)
    if (progressFailure.value.forbidden) detailRequest.clear()
  }
}

onScopeDispose(cancelProgressRefresh)

async function refresh() {
  if (batchId.value) {
    originalBatchId.value = ''
    await loadDetail()
  } else await loadList()
}

watch(
  () => [props.instance.callsignId, batchId.value, page.value] as const,
  ([callsignId, currentBatchId], previous) => {
    const previousCallsignId = previous?.[0]
    const previousBatchId = previous?.[1]
    if (callsignId !== previousCallsignId || currentBatchId !== previousBatchId) {
      cancelProgressRefresh()
      progressFailure.value = undefined
      acknowledgeMissingIdentity.value = false
      listRequest.clear()
      detailRequest.clear()
      originalBatchId.value = ''
      formatBatchId.value = ''
      if (page.value !== 1) {
        page.value = 1
        return
      }
    }
    if (batchId.value) void loadDetail()
    else void loadList()
  },
  { immediate: true },
)
watch(failure, (value) => {
  if (value?.forbidden) emit('access-denied', value)
})

function chooseFile(event: Event) {
  const selectedFile = (event.target as HTMLInputElement).files?.[0]
  if (selectedFile && selectedFile.size > maxOriginalFileSize) {
    file.value = undefined
    fileError.value = '原始文件不能超过 16 MiB（16,777,216 字节），请拆分后再上传。'
    return
  }
  file.value = selectedFile
  fileError.value = ''
}

async function upload() {
  if (!file.value || file.value.size > maxOriginalFileSize || !canWrite.value || busy.value) return
  const callsignId = props.instance.callsignId
  const startingBatchId = batchId.value
  try {
    busy.value = true
    error.value = ''
    const created = await importApi.upload(callsignId, file.value, format.value)
    Toast.success(created.state === 'DRAFT' ? '请核对导入预览。' : '已打开现有导入批次。')
    if (props.instance.callsignId === callsignId && batchId.value === startingBatchId) {
      file.value = undefined
      emit('open-batch', created.id)
    }
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}

async function confirmImport() {
  if (!canConfirm.value || !batch.value || busy.value) return
  const callsignId = props.instance.callsignId
  const id = batch.value.id
  const version = batch.value.version
  const input = {
    version,
    format: format.value,
    activityId: selectedActivity.value || null,
    sourceLabel: sourceLabel.value,
    acknowledgeMissingIdentity: acknowledgeMissingIdentity.value,
    sourceLibrary: sourceIdField.value ? sourceLibrary.value.trim() : null,
    sourceIdField: sourceIdField.value || null,
  }
  try {
    busy.value = true
    error.value = ''
    await importApi.confirm(callsignId, id, input)
    if (props.instance.callsignId === callsignId && batchId.value === id) {
      emit('import-started')
      Toast.success('导入任务已确认并开始处理。')
      await loadDetail()
    }
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}

async function continueImport() {
  if (!batch.value || !canWrite.value || busy.value) return
  if (
    batch.value.state !== 'PAUSED' &&
    !(batch.value.auditPending && ['DRAFT', 'COMPLETED'].includes(batch.value.state))
  )
    return
  const callsignId = props.instance.callsignId
  const id = batch.value.id
  const version = batch.value.version
  try {
    busy.value = true
    error.value = ''
    const resuming = batch.value.state === 'PAUSED'
    await importApi.continue(callsignId, id, version)
    if (props.instance.callsignId === callsignId && batchId.value === id) {
      if (resuming) emit('import-started')
      Toast.success(resuming ? '导入任务已继续。' : '审计已补记。')
      await loadDetail()
    }
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}

function stateLabel(value: string) {
  return (
    (
      {
        UPLOADING: '待重新上传',
        DRAFT: '待核对',
        PREPARING: '准备中',
        RUNNING: '处理中',
        PAUSED: '已暂停',
        COMPLETED: '已完成',
      } as Record<string, string>
    )[value] ?? value
  )
}

function entryStateLabel(value: string) {
  return (
    (
      {
        READY: '待导入',
        INVALID: '无效跳过',
        IMPORTED: '已导入',
        REVIEW: '待人工核对',
        MERGED: '已合并',
        DUPLICATE: '同源版本已存在',
        SKIPPED: '人工跳过',
        FAILED: '失败',
      } as Record<string, string>
    )[value] ?? value
  )
}

function canReviewEntry(entry: ImportEntry) {
  return (
    !progressFailure.value && (entry.decisionPending ? !processing.value : entry.state === 'REVIEW')
  )
}

function sourceRowLabel(entry: ImportEntry) {
  const fields = entry.mapping.sourceFields
  const row = fields.find((field) => field.name === '原始行号')?.value
  const sheet = fields.find((field) => field.name === '工作表')?.value
  return [sheet, row && `第 ${row} 行`].filter(Boolean).join(' · ')
}

function rowFacts(mapping: ImportPreview['items'][number]['mapping']) {
  if (!mapping.fields) return []
  const labels: Record<string, string> = {
    qsoDate: '日期（UTC）',
    timeOn: '开始时间（UTC）',
    stationCallsign: '我方呼号',
    call: '对方呼号',
    mode: '模式',
    band: '波段',
    freq: '频率 MHz',
    myCity: '我方地点',
    myGridsquare: '我方网格',
    qth: '对方地点',
    address: '邮寄地址',
    gridsquare: '对方网格',
    callSubject: '对方呼号主体',
    myRig: '我方设备',
    rig: '对方设备',
    myAntenna: '我方天线',
    antenna: '对方天线',
    myFeedline: '我方馈线',
    feedline: '对方馈线',
    txPwr: '我方功率',
    rxPwr: '对方功率',
    ...Object.fromEntries(qsoDetailFields.map(({ key, label }) => [`details.${key}`, label])),
  }
  const facts: Array<[string, unknown]> = []
  for (const [key, value] of Object.entries(mapping.fields)) {
    if (key === 'details' && value && typeof value === 'object') {
      for (const [detail, detailValue] of Object.entries(value)) {
        facts.push([`details.${detail}`, detailValue])
      }
      continue
    }
    facts.push([key, value])
  }
  return facts
    .filter(([, value]) => typeof value === 'string' || typeof value === 'number')
    .filter(([, value]) => value !== '')
    .map(([key, value]) => ({
      label: labels[key] ?? key,
      value: formatFieldValue(key, String(value)),
    }))
}

function attributesText(field: { attributes: Record<string, string> }) {
  return Object.entries(field.attributes)
    .map(([name, value]) => `${name}=${value}`)
    .join(', ')
}

function mappingValid(mapping: ImportPreview['items'][number]['mapping']) {
  return mapping.valid ?? (mapping.fields != null && mapping.issues.length === 0)
}

async function turnPage(value: number) {
  page.value = value
}

async function previewFormat(value: ImportFormat) {
  format.value = value
  sourceIdField.value = ''
  acknowledgeMissingIdentity.value = false
  if (!batch.value || batch.value.state !== 'DRAFT' || busy.value) return
  await loadDetail()
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="!canWrite"
      :closable="false"
      type="info"
      title="当前实例只读"
      description="需要本实例 P02 操作权限且实例未封锁，才能上传、确认或继续导入。"
    />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="导入请求未完成"
      :description="error"
      role="alert"
    />

    <VAlert
      v-if="isCabrillo && !isStructured"
      :closable="false"
      type="info"
      description="Cabrillo 仅支持 RST＋单项交换、无 RST 网格交换两类布局，其他布局不支持。PH／DG 保留来源模式，不推断具体模式；上传后请核对逐条预览。"
    />

    <template v-if="!batchId">
      <VCard title="导入日志文件">
        <form
          class="qsl-grid qsl-grid-cols-1 qsl-items-end qsl-gap-3 md:qsl-grid-cols-3"
          @submit.prevent="upload"
        >
          <label class="qsl-block qsl-text-sm">
            <span class="qsl-mb-2 qsl-block qsl-font-medium">日志文件</span>
            <input
              type="file"
              accept=".adi,.adif,.adx,.log,.cbr,.txt,application/xml,text/xml,text/plain"
              :disabled="!canWrite || busy"
              class="qsl-block qsl-h-9 qsl-w-full qsl-text-sm file:qsl-h-full"
              @change="chooseFile"
            />
          </label>
          <FormKit
            v-model="format"
            type="select"
            label="文件格式"
            outer-class="!qsl-py-0"
            :options="formats.map((item) => ({ label: item.label, value: item.value }))"
            :disabled="!canWrite || busy"
            :delay="0"
          />
          <VButton :disabled="!canWrite || !file || busy" :loading="busy" @click="upload"
            >上传并预览</VButton
          >
        </form>
        <VAlert
          v-if="fileError"
          :closable="false"
          type="error"
          title="文件无法上传"
          :description="fileError"
          role="alert"
        />
        <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          单个原始文件上限：16 MiB（16,777,216 字节）。
        </p>
        <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          请按文件格式和交换布局选择。系统会保存解析结果和逐条来源，原始文件请自行留存。
        </p>
      </VCard>
      <VCard title="导入批次" :body-class="['!qsl-p-0']">
        <ListFilterBar>
          <template #actions>
            <VButton type="secondary" :disabled="loading" @click="loadList">刷新批次</VButton>
          </template>
        </ListFilterBar>
        <RequestState :loading="loading" :failure="failure" @retry="loadList" />
        <VEmpty
          v-if="!loading && list?.items.length === 0"
          title="还没有导入批次"
          message="上传 ADI、UTF-8 ADI、ADX 或 Cabrillo 文件后，可在这里查看预览和处理结果。"
        />
        <ul v-else-if="list" class="qsl-divide-y qsl-divide-gray-100">
          <li v-for="item in list.items" :key="item.id" class="qsl-list-row">
            <div class="qsl-min-w-0">
              <strong class="qsl-break-words qsl-text-sm">{{ item.filename }}</strong>
              <p class="qsl-mt-1 qsl-break-words qsl-text-xs qsl-text-gray-500">
                {{ stateLabel(item.state) }} · {{ item.total }} 条{{
                  item.sourceLabel ? ` · ${item.sourceLabel}` : ''
                }}
                · {{ displayTimeText(displayInstant(item.createdAt, timeZone)) }}
              </p>
              <p v-if="item.reason" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
                {{ item.reason }}
              </p>
            </div>
            <VButton size="sm" :disabled="busy" @click="emit('open-batch', item.id)">
              查看批次
            </VButton>
          </li>
        </ul>
        <template v-if="list" #footer>
          <ListPagination :page="page" :size="list.size" :total="list.total" @change="turnPage" />
        </template>
      </VCard>
      <div v-if="!embedded" class="qsl-flex qsl-gap-2">
        <VButton
          type="secondary"
          :route="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
          >返回通联记录</VButton
        >
      </div>
    </template>

    <template v-else>
      <RequestState :loading="loading" :failure="failure" @retry="loadDetail" />
      <template v-if="batch">
        <VCard :title="batch.filename" :body-class="['!qsl-p-0']">
          <template #actions>
            <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton type="secondary" size="sm" :disabled="loading || busy" @click="refresh"
                >刷新状态</VButton
              >
              <VButton type="secondary" size="sm" :disabled="busy" @click="emit('open-batch', '')"
                >批次列表</VButton
              >
            </div>
          </template>
          <dl class="qsl-grid qsl-grid-cols-1 qsl-gap-3 qsl-p-4 sm:qsl-grid-cols-2">
            <div>
              <dt class="qsl-text-xs qsl-text-gray-500">状态</dt>
              <dd class="qsl-text-sm">{{ stateLabel(batch.state) }}</dd>
            </div>
            <div>
              <dt class="qsl-text-xs qsl-text-gray-500">原始文件 SHA-256</dt>
              <dd class="qsl-break-all qsl-font-mono qsl-text-xs">{{ batch.sha256 }}</dd>
            </div>
            <div>
              <dt class="qsl-text-xs qsl-text-gray-500">来源标识</dt>
              <dd class="qsl-text-sm">{{ batch.sourceLabel || '未填写' }}</dd>
            </div>
            <div v-if="!isStructured">
              <dt class="qsl-text-xs qsl-text-gray-500">稳定来源记录 ID</dt>
              <dd class="qsl-text-sm">
                {{
                  batch.sourceLibrary && batch.sourceIdField
                    ? `${batch.sourceLibrary} · ${batch.sourceIdField}`
                    : '未配置，需人工核对疑似重复'
                }}
              </dd>
            </div>
            <div>
              <dt class="qsl-text-xs qsl-text-gray-500">条目总数</dt>
              <dd class="qsl-text-sm">{{ batch.total || preview?.total || 0 }}</dd>
            </div>
            <div v-for="(field, index) in batch.sourceMetadata" :key="index">
              <dt class="qsl-text-xs qsl-text-gray-500">{{ field.name }}</dt>
              <dd class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">{{ field.value }}</dd>
            </div>
          </dl>
          <VAlert
            v-if="batch.reason"
            :closable="false"
            type="warning"
            title="任务需要检查"
            :description="batch.reason"
          />
          <VAlert
            v-if="batch.auditPending"
            :closable="false"
            type="warning"
            title="审计待补记"
            description="批次状态可能尚未完整保存，请刷新核对。"
          />
          <p
            v-if="processing && !progressFailure"
            class="qsl-px-4 qsl-pb-4 qsl-text-sm qsl-text-gray-600"
          >
            后台正在导入，处理结果会自动刷新。
          </p>
          <template #footer>
            <div v-if="original" class="qsl-space-y-2">
              <p class="qsl-text-xs qsl-text-gray-600">
                原件附件可能通过公开链接访问，请按公开原件处理，不要上传含有不应公开资料的文件。
              </p>
              <VAlert
                v-if="!original.attachmentExists || !original.fileExists"
                :closable="false"
                type="warning"
                title="原始文件当前不可用"
                description="批次记录仍保留，但原件附件或本地文件已不存在。"
              />
              <a
                v-if="original.permalink && original.fileExists"
                :href="original.permalink"
                target="_blank"
                rel="noopener noreferrer"
                class="qsl-text-sm qsl-text-blue-700 hover:qsl-underline"
                >打开原始文件</a
              >
              <p v-else class="qsl-text-xs qsl-text-gray-500">当前没有可用的附件链接。</p>
            </div>
            <p v-else-if="!batch.attachmentName" class="qsl-text-xs qsl-text-gray-500">
              此批次保存解析后的来源资料。原始文件请在本地查阅。
            </p>
          </template>
        </VCard>

        <template v-if="isDraft && preview">
          <VCard title="预览与导入设置">
            <div class="qsl-space-y-4">
              <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
                <span class="qsl-text-sm">共 {{ preview.total }} 条</span>
                <span class="qsl-text-sm">无效条目 {{ preview.invalid }} 条（确认后跳过）</span>
                <span class="qsl-text-sm">缺少查重信息 {{ preview.missingIdentity }} 条</span>
              </div>
              <VAlert
                v-if="hasGlobalIssues"
                :closable="false"
                type="error"
                title="文件级问题阻止确认"
              >
                <ul class="qsl-list-disc qsl-pl-5">
                  <li v-for="(issue, index) in preview.issues" :key="index">
                    {{ issue.message }}{{ issue.fieldName ? ` · ${issue.fieldName}` : '' }}
                  </li>
                </ul>
              </VAlert>
              <ListDisclosure
                v-if="preview.headerFields.length"
                :open="expandedId === 'header'"
                :label="`查看文件头字段（${preview.headerFields.length}）`"
                @toggle="toggle('header')"
              >
                <dl class="qsl-mt-2 qsl-grid qsl-grid-cols-1 qsl-gap-1 sm:qsl-grid-cols-2">
                  <div
                    v-for="(field, index) in preview.headerFields"
                    :key="`${field.name}-${index}`"
                    class="qsl-break-words"
                  >
                    <dt class="qsl-inline qsl-font-medium">
                      {{ field.name }}{{ field.type ? ` · ${field.type}` : '' }}:
                    </dt>
                    <dd class="qsl-inline">{{ field.value }}</dd>
                    <dd v-if="Object.keys(field.attributes).length" class="qsl-text-gray-500">
                      {{ attributesText(field) }}
                    </dd>
                  </div>
                </dl>
              </ListDisclosure>
              <VAlert
                v-if="preview.invalid"
                :closable="false"
                type="warning"
                title="无效条目将被跳过"
                description="其他有效条目仍可继续导入；每条结果会保存在批次记录中。"
              />
              <VAlert
                v-if="needsMissingAcknowledgement"
                :closable="false"
                type="warning"
                title="部分条目无法查重"
                description="这些条目缺少我方呼号、对方呼号、日期或开始分钟。明确确认后仍会导入，结果可能包含重复记录。"
              />
              <div class="qsl-grid qsl-grid-cols-1 qsl-gap-3 md:qsl-grid-cols-2">
                <FormKit
                  v-if="batch.attachmentName"
                  :model-value="format"
                  type="select"
                  label="按此格式解析原件"
                  :options="formats.map((item) => ({ label: item.label, value: item.value }))"
                  :disabled="busy"
                  :delay="0"
                  @update:model-value="previewFormat($event as ImportFormat)"
                />
                <div v-else class="qsl-self-center qsl-text-sm">
                  解析格式：{{ formats.find((item) => item.value === format)?.label }}
                </div>
                <FormKit
                  v-model="sourceLabel"
                  type="text"
                  label="来源标识（可选）"
                  maxlength="200"
                  :delay="0"
                />
              </div>
              <div class="qsl-grid qsl-grid-cols-1 qsl-gap-3 md:qsl-grid-cols-2">
                <FormKit
                  v-model="sourceLibrary"
                  type="text"
                  label="来源日志库（可选，须与记录 ID 字段同时填写）"
                  help="填写真实的日志库名称；不同库的同名记录 ID 不视为同源。"
                  maxlength="200"
                  :disabled="busy"
                  :delay="0"
                />
                <FormKit
                  v-model="sourceIdField"
                  type="select"
                  label="稳定记录 ID 字段（可选）"
                  help="只在确认此字段是该日志库的稳定记录 ID 时选择；不能由字段名猜测。"
                  :options="[
                    { label: '不使用稳定 ID，疑似项人工核对', value: '' },
                    ...preview.sourceFieldNames.map((name) => ({ label: name, value: name })),
                  ]"
                  :disabled="busy"
                  :delay="0"
                />
              </div>
              <VAlert
                v-if="Boolean(sourceLibrary.trim()) !== Boolean(sourceIdField)"
                :closable="false"
                type="warning"
                title="来源日志库与稳定 ID 字段须同时填写"
              />
              <div>
                <p class="qsl-mb-2 qsl-text-sm qsl-font-medium">归属活动</p>
                <ActivityPicker
                  :callsign-id="instance.callsignId"
                  :selected-id="selectedActivity || undefined"
                  :selected-name="selectedActivityName"
                  :disabled="!canWrite || busy"
                  @select="selectedActivity = $event"
                  @select-name="selectedActivityName = $event"
                  @access-denied="emit('access-denied', $event)"
                />
              </div>
              <label
                v-if="needsMissingAcknowledgement"
                class="qsl-flex qsl-items-start qsl-gap-2 qsl-text-sm"
              >
                <input
                  v-model="acknowledgeMissingIdentity"
                  type="checkbox"
                  :disabled="!canWrite || busy"
                  class="qsl-mt-1"
                />
                <span>我已了解上述条目无法查重，仍确认导入有效条目。</span>
              </label>
              <VButton :disabled="!canConfirm || busy" :loading="busy" @click="confirmImport"
                >确认并开始导入</VButton
              >
            </div>
          </VCard>
          <VCard title="条目预览" :body-class="['!qsl-p-0']">
            <VEmpty
              v-if="!preview.items.length"
              title="此页没有条目"
              message="可用分页查看其他条目。"
            />
            <ol v-else class="qsl-divide-y qsl-divide-gray-100">
              <li
                v-for="row in preview.items"
                :key="row.number"
                class="qsl-list-item qsl-space-y-3"
              >
                <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
                  <strong class="qsl-text-sm">第 {{ row.number }} 条</strong>
                  <span
                    class="qsl-text-xs"
                    :class="mappingValid(row.mapping) ? 'qsl-text-green-700' : 'qsl-text-red-700'"
                    >{{ mappingValid(row.mapping) ? '有效' : '有校验问题' }}</span
                  >
                  <span v-if="row.cannotCheckDuplicates" class="qsl-text-xs qsl-text-amber-700"
                    >无法查重</span
                  >
                </div>
                <dl
                  v-if="row.mapping.fields"
                  class="qsl-grid qsl-grid-cols-2 qsl-gap-x-4 qsl-gap-y-2 sm:qsl-grid-cols-4"
                >
                  <div v-for="fact in rowFacts(row.mapping)" :key="fact.label">
                    <dt class="qsl-text-xs qsl-text-gray-500">{{ fact.label }}</dt>
                    <dd class="qsl-break-words qsl-text-sm">{{ fact.value }}</dd>
                  </div>
                </dl>
                <ul
                  v-if="row.mapping.missing.length"
                  class="qsl-list-disc qsl-pl-5 qsl-text-xs qsl-text-amber-700"
                >
                  <li>缺少：{{ row.mapping.missing.join('、') }}</li>
                </ul>
                <ul
                  v-if="row.mapping.issues.length"
                  class="qsl-list-disc qsl-pl-5 qsl-text-xs qsl-text-red-700"
                >
                  <li v-for="(issue, index) in row.mapping.issues" :key="index">
                    {{ issue.message }}{{ issue.fieldName ? ` · ${issue.fieldName}` : '' }}
                  </li>
                </ul>
                <ListDisclosure
                  :open="expandedId === `preview-${row.number}`"
                  :label="`查看原始字段（${row.mapping.sourceFields.length}）`"
                  @toggle="toggle(`preview-${row.number}`)"
                >
                  <dl class="qsl-mt-2 qsl-grid qsl-grid-cols-1 qsl-gap-1 sm:qsl-grid-cols-2">
                    <div
                      v-for="(field, index) in row.mapping.sourceFields"
                      :key="`${field.name}-${index}`"
                      class="qsl-break-words"
                    >
                      <dt class="qsl-inline qsl-font-medium">
                        {{ field.name }}{{ field.type ? ` · ${field.type}` : '' }}:
                      </dt>
                      <dd class="qsl-inline">{{ field.value }}</dd>
                      <dd v-if="Object.keys(field.attributes).length" class="qsl-text-gray-500">
                        {{ attributesText(field) }}
                      </dd>
                    </div>
                  </dl>
                </ListDisclosure>
              </li>
            </ol>
            <template #footer
              ><ListPagination
                :page="page"
                :size="preview.size"
                :total="preview.total"
                @change="turnPage"
            /></template>
          </VCard>
        </template>

        <VCard v-else-if="entries" title="逐条处理结果" :body-class="['!qsl-p-0']">
          <div class="qsl-flex qsl-flex-wrap qsl-gap-3 qsl-p-4">
            <span v-for="(count, state) in batch.counts" :key="state" class="qsl-text-sm"
              >{{ entryStateLabel(state) }} {{ count }}</span
            >
          </div>
          <VEmpty
            v-if="!entries.items.length"
            title="还没有逐条结果"
            :message="processing ? '后台正在准备条目，稍后会自动显示。' : undefined"
          />
          <ol v-else class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="entry in entries.items"
              :key="entry.number"
              class="qsl-list-item qsl-space-y-2"
            >
              <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
                <strong class="qsl-text-sm"
                  >第 {{ entry.number }} 条 · {{ entryStateLabel(entry.state) }}</strong
                >
                <span v-if="isStructured" class="qsl-text-xs qsl-text-gray-600">
                  {{ sourceRowLabel(entry) }}
                </span>
                <VButton
                  v-if="canReviewEntry(entry)"
                  size="sm"
                  type="secondary"
                  :route="{
                    name: 'QslQsoImportEntryReview',
                    params: { batchId: batch.id, number: entry.number },
                    query: { callsignId: instance.callsignId },
                  }"
                  >{{ entry.decisionPending ? '继续原操作' : '人工核对' }}</VButton
                >
                <VButton
                  v-if="entry.qsoId"
                  size="sm"
                  type="secondary"
                  :route="{
                    name: 'QslQsoDetail',
                    params: { qsoId: entry.qsoId },
                    query: { callsignId: instance.callsignId },
                  }"
                  >查看通联</VButton
                >
              </div>
              <p v-if="entry.error" class="qsl-text-sm qsl-text-red-700">{{ entry.error }}</p>
              <template v-if="isStructured">
                <p
                  v-for="(hint, index) in entry.mapping.sourceFields.filter(
                    (f) => f.name === '提示',
                  )"
                  :key="index"
                  class="qsl-text-xs qsl-text-amber-700"
                >
                  {{ hint.value }}
                </p>
              </template>
              <ul
                v-if="entry.mapping.issues.length"
                class="qsl-list-disc qsl-pl-5 qsl-text-xs qsl-text-red-700"
              >
                <li v-for="(issue, index) in entry.mapping.issues" :key="index">
                  {{ issue.message }}
                </li>
              </ul>
              <ListDisclosure
                :open="expandedId === `entry-${entry.number}`"
                label="查看保留的原始字段"
                @toggle="toggle(`entry-${entry.number}`)"
              >
                <dl class="qsl-mt-2 qsl-grid qsl-grid-cols-1 qsl-gap-1 sm:qsl-grid-cols-2">
                  <div
                    v-for="(field, index) in entry.mapping.sourceFields"
                    :key="`${field.name}-${index}`"
                  >
                    <dt class="qsl-inline qsl-font-medium">
                      {{ field.name }}{{ field.type ? ` · ${field.type}` : '' }}:
                    </dt>
                    <dd class="qsl-inline">{{ field.value }}</dd>
                    <dd v-if="Object.keys(field.attributes).length" class="qsl-text-gray-500">
                      {{ attributesText(field) }}
                    </dd>
                  </div>
                </dl>
              </ListDisclosure>
            </li>
          </ol>
          <template #footer
            ><ListPagination
              :page="page"
              :size="entries.size"
              :total="entries.total"
              @change="turnPage"
          /></template>
        </VCard>

        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-if="
              batch.state === 'PAUSED' ||
              (batch.auditPending && ['DRAFT', 'COMPLETED'].includes(batch.state))
            "
            :disabled="!canWrite || busy"
            :loading="busy"
            @click="continueImport"
            >{{ batch.state === 'PAUSED' ? '继续导入' : '补记审计并刷新' }}</VButton
          >
          <VButton type="secondary" :disabled="busy || loading" @click="refresh">刷新状态</VButton>
          <VButton type="secondary" :disabled="busy" @click="emit('open-batch', '')"
            >返回批次列表</VButton
          >
          <VButton
            v-if="!embedded"
            type="secondary"
            :route="{ name: 'QslQsoRecords', query: { callsignId: instance.callsignId } }"
            >返回通联记录</VButton
          >
        </div>
      </template>
    </template>
  </div>
</template>
