<script setup lang="ts">
import {
  Dialog,
  IconClose,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VModal,
} from '@halo-dev/components'
import { computed, onMounted, onScopeDispose, ref, shallowRef } from 'vue'
import type { CallsignInstance, RequestFailure } from '../api'
import { printBindingApi, type PrintBindingCatalog } from '../print-binding-api'
import { referenceCounts, templateUsage } from '../print-bindings'
import {
  printFileApi,
  type PrintFileList,
  type PrintFileSummary,
  type PrintFileDetail,
} from '../print-file-api'
import {
  readPrintFile,
  printDownload,
  printPaperText,
  type PrintFileKind,
  type PrintUpload,
} from '../print-files'
import { requestFailure } from '../request-failure'
import { saveFile } from '../save-download'
import { createSubmission } from '../submission'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import ListCardHeader from './ListCardHeader.vue'
import PrintTemplateBindings from './PrintTemplateBindings.vue'
import RequestState from './RequestState.vue'

const props = defineProps<{ instance: CallsignInstance; kind: PrintFileKind }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const isTemplate = props.kind === 'templates'
const label = isTemplate ? '套打模板' : '打印机标定'
const api = printFileApi(props.instance.callsignId, props.kind)
const records = useScopedRequest<PrintFileList>()
const bindings = useScopedRequest<PrintBindingCatalog>()
const references = computed(() => bindings.data.value && referenceCounts(bindings.data.value.items))
const { timeZone } = useTimeDisplay()
const fileInput = ref<HTMLInputElement>()
const target = shallowRef<PrintFileSummary>()
const draft = shallowRef<PrintUpload>()
const detail = shallowRef<PrintFileDetail>()
const model = ref('')
const error = ref('')
const busy = ref(false)
const submission = createSubmission()
const loading = computed(() => records.loading.value || bindings.loading.value)
const locked = computed(() => busy.value || loading.value)
const canWrite = computed(() => !props.instance.blocked && !!records.data.value?.canWrite)
const canDelete = computed(() => !props.instance.blocked && !!records.data.value?.canDelete)
const canSubmit = computed(
  () =>
    canWrite.value &&
    (isTemplate || (model.value.trim().length > 0 && model.value.trim().length <= 200)),
)
const content = computed(() => draft.value?.content ?? detail.value?.content)
const expanded = ref(false)
const json = computed(() => JSON.stringify(content.value, null, 2))
let disposed = false
onScopeDispose(() => (disposed = true))
useUnsavedForm(
  computed(() => !!draft.value),
  busy,
)

async function load() {
  error.value = ''
  await Promise.all([
    records.run(api.list),
    isTemplate && bindings.run(printBindingApi(props.instance.callsignId).catalog),
  ])
  const failure = records.failure.value
  if (failure?.forbidden) emit('access-denied', failure)
}
onMounted(load)

function closeOnEscape(event: KeyboardEvent) {
  event.stopImmediatePropagation()
  close()
}

function referenceText(item: PrintFileSummary) {
  if (!references.value) return '暂无法核对卡款关联数'
  return `关联 ${references.value.get(item.id) ?? 0} 项卡款用途`
}

function close() {
  if (busy.value) return
  clearModal()
}
function clearModal() {
  target.value = undefined
  draft.value = undefined
  detail.value = undefined
  model.value = ''
  expanded.value = false
  error.value = ''
}

function failed(cause: unknown, writing = false) {
  if (disposed) return
  const failure = requestFailure(cause)
  if (failure.forbidden) {
    clearModal()
    emit('access-denied', failure)
    return
  }
  error.value = failure.message
  if (failure.status === 409) error.value += ' 请刷新列表并核对已有记录。'
  if (writing && (failure.status === undefined || failure.status >= 500))
    error.value += ' 请先刷新列表核对记录和审计状态，勿重复提交。'
}

function chooseFile(item?: PrintFileSummary) {
  if (!canWrite.value || locked.value) return
  target.value = item
  fileInput.value?.click()
}

async function readFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || disposed || !canWrite.value || locked.value) return
  busy.value = true
  error.value = ''
  try {
    const upload = await readPrintFile(props.kind, file)
    if (disposed) return
    draft.value = upload
    model.value = upload.printerModel ?? ''
  } catch (cause) {
    failed(cause)
  } finally {
    busy.value = false
  }
}

function download(value: PrintFileDetail) {
  const { blob, filename } = printDownload(props.kind, value.summary.name, value.content)
  saveFile(blob, filename)
}

async function read(item: PrintFileSummary, action: 'view' | 'download') {
  if (locked.value || item.deleted || item.auditPending) return
  busy.value = true
  error.value = ''
  try {
    const value = await api.detail(item.id)
    if (disposed) return
    const summary = value?.summary
    if (
      summary?.id !== item.id ||
      summary.callsignId !== props.instance.callsignId ||
      summary.version !== item.version ||
      summary.auditPending !== false ||
      summary.deleted !== false ||
      value.content?.version !== summary.formatVersion
    )
      throw new Error('文件版本或状态已变化，请刷新列表并重新确认。')
    if (action === 'download') download(value)
    else detail.value = value
  } catch (cause) {
    failed(cause)
  } finally {
    busy.value = false
  }
}

async function write(action: () => Promise<PrintFileSummary>, success: string) {
  if (disposed || locked.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await action()
    if (disposed) return
    if (
      result?.callsignId !== props.instance.callsignId ||
      !result.id ||
      !Number.isSafeInteger(result.version) ||
      typeof result.deleted !== 'boolean' ||
      typeof result.auditPending !== 'boolean'
    )
      throw new Error('未能确认操作结果。')
    submission.reset()
    clearModal()
    if (result.auditPending) Toast.warning('操作记录尚待补记审计，请先核对列表。')
    else Toast.success(success)
    await load()
  } catch (cause) {
    failed(cause, true)
  } finally {
    busy.value = false
  }
}

function upload() {
  const item = target.value
  if (!draft.value || !canSubmit.value) return
  const input = {
    content: draft.value.content,
    ...(!isTemplate && { printerModel: model.value.trim() }),
  }
  return item
    ? write(() => api.update(item, input), `${label}已更新。`)
    : write(() => api.create(input, submission.forBody(input)), `${label}已上传。`)
}

function remove(item: PrintFileSummary) {
  Dialog.warning({
    title: `删除${label}“${item.name}”？`,
    description: `记录编号为 ${item.id}。${isTemplate ? referenceText(item) + '，删除后相关关联将失效。' : ''}删除后，${props.instance.callsign} 的所有成员都无法再下载这份文件。已下载的本地文件保留。`,
    confirmText: '删除',
    confirmType: 'danger',
    showCancel: true,
    onConfirm: () => canDelete.value && write(() => api.remove(item), `${label}已删除。`),
  })
}

function canRetry(item: PrintFileSummary) {
  return item.auditPending && (item.deleted ? canDelete.value : canWrite.value)
}

function retry(item: PrintFileSummary) {
  if (canRetry(item)) return write(() => api.retryAudit(item), '已补记审计。')
}
</script>

<template>
  <PrintTemplateBindings
    v-if="isTemplate"
    :instance="instance"
    :catalog="bindings.data.value"
    :templates="records.data.value?.items"
    :loading="loading"
    :locked="locked"
    :failure="bindings.failure.value || records.failure.value"
    @refresh="load"
    @access-denied="$emit('access-denied', $event)"
  />
  <VCard :body-class="['!qsl-p-0']">
    <template #header>
      <ListCardHeader :title="label">
        <VButton :disabled="locked" @click="load">刷新</VButton>
        <VButton v-if="canWrite" type="secondary" :disabled="locked" @click="chooseFile()"
          >上传{{ label }}</VButton
        >
      </ListCardHeader>
    </template>
    <input ref="fileInput" type="file" accept=".json,application/json" hidden @change="readFile" />
    <p v-if="!isTemplate" class="qsl-px-4 qsl-py-2 qsl-text-xs qsl-text-gray-500">
      只共享完整实测的 v1、v2 标定。v3
      派生标定仅限本机使用。下载后请在套打程序中选择本机队列并核对纸张与驱动。
    </p>
    <RequestState
      :loading="records.loading.value || (busy && !content)"
      :failure="records.failure.value"
      @retry="load"
    />
    <VAlert v-if="error && !content" type="error" :closable="false" :title="error" role="alert" />
    <template v-if="records.data.value">
      <VEmpty v-if="!records.data.value.items.length" :title="`此呼号尚无共享${label}`" />
      <ul v-else class="qsl-divide-y qsl-divide-gray-100">
        <li v-for="item in records.data.value.items" :key="item.id" class="qsl-list-row">
          <div class="qsl-min-w-0 qsl-flex-1">
            <strong class="qsl-break-words qsl-text-sm">{{
              item.printerModel || item.name
            }}</strong>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
              {{ printPaperText(item) }} · 格式 v{{ item.formatVersion }}
            </p>
            <p v-if="isTemplate" class="qsl-mt-1 qsl-text-xs qsl-text-gray-600">
              {{ templateUsage(item) }} · {{ referenceText(item) }}
            </p>
            <p class="qsl-mt-1 qsl-break-all qsl-text-xs qsl-text-gray-500">
              记录编号：{{ item.id }}
            </p>
            <p class="qsl-mt-1 qsl-text-xs qsl-text-gray-500">
              {{ item.updatedBy }} · {{ displayTimeText(displayInstant(item.updatedAt, timeZone)) }}
            </p>
            <p v-if="item.auditPending" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
              {{ item.deleted ? '已删除' : '已保存' }}，审计待补记
            </p>
          </div>
          <template v-if="item.auditPending">
            <VButton v-if="canRetry(item)" :disabled="locked" size="sm" @click="retry(item)"
              >补记审计</VButton
            >
          </template>
          <template v-else-if="!item.deleted">
            <VButton size="sm" :disabled="locked" @click="read(item, 'view')">查看详情</VButton>
            <VButton size="sm" :disabled="locked" @click="read(item, 'download')">下载</VButton>
            <VButton v-if="canWrite" size="sm" :disabled="locked" @click="chooseFile(item)"
              >更新</VButton
            >
            <VButton
              v-if="canDelete"
              type="danger"
              size="sm"
              :disabled="locked"
              @click="remove(item)"
              >删除</VButton
            >
          </template>
        </li>
      </ul>
    </template>
  </VCard>
  <VModal
    v-if="content"
    :width="700"
    :mount-to-body="true"
    :layer-closable="false"
    :title="detail ? detail.summary.name : `核对${label}`"
    @close="close"
    @keyup.esc.capture.stop="closeOnEscape"
  >
    <template #header>
      <div class="qsl-truncate qsl-text-base qsl-font-medium">
        {{ detail ? detail.summary.name : `核对${label}` }}
      </div>
      <VButton size="sm" circle :disabled="busy" aria-label="关闭窗口" @click="close">
        <template #icon><IconClose /></template>
      </VButton>
    </template>
    <div class="qsl-space-y-4 qsl-text-sm">
      <VAlert v-if="error" type="error" :closable="false" :title="error" role="alert" />
      <template v-if="draft">
        <p v-if="isTemplate">模板名称：{{ content.name }}</p>
        <FormKit
          v-else
          v-model="model"
          label="打印机名称（型号） *"
          type="text"
          maxlength="200"
          required
          :delay="0"
          :disabled="busy"
          help="最多 200 个字符。请核对型号，勿填本机队列名、端口或设备标签。"
        />
        <p>进纸尺寸：{{ printPaperText(isTemplate ? content.page : content.media) }}</p>
        <p>
          {{
            isTemplate
              ? '不共享本机标定引用。请检查文字和内嵌图片中是否有不宜共享的内容。'
              : '不上传原配置名称、队列、端口或进纸备注。相同型号、纸张尺寸、方向、纸源与进纸方式只保留一份标定。'
          }}
        </p>
        <p v-if="target && !isTemplate">上述条件有变化时，请另行上传新标定。</p>
        <p v-if="target" class="qsl-break-all">记录编号：{{ target.id }}</p>
        <p v-if="isTemplate && target" class="qsl-text-amber-700">
          {{
            referenceText(target)
          }}。更改版式或内容后，相关关联会暂停自动使用，须由管理员重新确认。
        </p>
        <VAlert
          :type="target ? 'warning' : 'info'"
          :closable="false"
          :title="
            target
              ? `将替换 ${instance.callsign} 的“${target.name}”`
              : `将共享到 ${instance.callsign}`
          "
          :description="
            target
              ? '更新会影响此呼号下所有使用这份共享文件的成员。'
              : '此呼号下有打印权限的成员可以下载和更新。'
          "
        />
      </template>
      <template v-else-if="detail">
        <p class="qsl-break-all">记录编号：{{ detail.summary.id }}</p>
        <p>{{ printPaperText(detail.summary) }} · 格式 v{{ detail.summary.formatVersion }}</p>
        <p v-if="isTemplate">
          {{ templateUsage(detail.summary) }} · {{ referenceText(detail.summary) }}
        </p>
        <p>
          {{ detail.summary.updatedBy }} ·
          {{ displayTimeText(displayInstant(detail.summary.updatedAt, timeZone)) }}
        </p>
        <p v-if="!isTemplate">下载后请在套打程序中选择本机打印队列并核对标定。</p>
      </template>
      <VButton size="sm" :aria-expanded="expanded" @click="expanded = !expanded"
        >{{ expanded ? '收起' : '查看' }}共享文件内容（JSON）</VButton
      >
      <pre
        v-if="expanded"
        class="qsl-max-h-80 qsl-overflow-auto qsl-rounded qsl-bg-gray-50 qsl-p-3 qsl-text-xs"
        >{{ json }}</pre
      >
    </div>
    <template #footer>
      <VButton
        v-if="draft"
        :disabled="!canSubmit || busy"
        :loading="busy"
        type="secondary"
        @click="upload"
        >{{ target ? '确认更新' : '确认上传' }}</VButton
      >
      <VButton v-else-if="detail" @click="download(detail)">下载</VButton>
      <VButton :disabled="busy" @click="close">{{ draft ? '取消' : '关闭' }}</VButton>
    </template>
  </VModal>
</template>
