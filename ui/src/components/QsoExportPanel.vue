<script setup lang="ts">
import { saveFile } from '../save-download'
import ActivityPicker from './ActivityPicker.vue'
import TableSortHeader from './TableSortHeader.vue'
import { sortRowsBy, type OrderDirection } from '../table-order'
import { Toast, VAlert, VButton } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  exportApi,
  exportFailure,
  type ExportCorrection,
  type ExportFormat,
  type ExportPreview,
  type ExportRequest,
  type ExportScope,
} from '../export-api'
import { qsoFiltersFromQuery, type QsoFilters } from '../qso-query'

const props = defineProps<{
  instance: CallsignInstance
  filters: QsoFilters
  selectedIds: string[]
  total: number
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const scope = ref<ExportScope | 'ACTIVITY' | 'TAG'>(
  props.selectedIds.length ? 'SELECTED' : 'FILTERED',
)
const activityId = ref('')
const activityName = ref('')
const tag = ref(props.filters.tag?.trim() ?? '')
const exportTag = computed(() => tag.value.trim())
const format = ref<ExportFormat>('ADI')
const isCabrillo = computed(() => format.value.startsWith('CABRILLO_'))
const preview = ref<ExportPreview | null>(null)
const corrections = ref<ExportCorrection[]>([])
const draftValues = ref<Record<string, string>>({})
const dirty = ref(false)
const acknowledgeOmissions = ref(false)
const busy = ref(false)
const error = ref('')
const fieldOrder = ref<OrderDirection>()
const rowPage = ref(1)
const issuePage = ref(1)
let active = true
onUnmounted(() => {
  active = false
})

const count = computed(() => (scope.value === 'SELECTED' ? props.selectedIds.length : props.total))
const scopeError = computed(() => {
  if (scope.value === 'ACTIVITY') return activityId.value ? '' : '请先选择要导出的活动。'
  if (scope.value === 'TAG') return exportTag.value ? '' : '请填写要导出的完整标签名。'
  if (scope.value === 'SELECTED' && !props.selectedIds.length) return '请先勾选记录。'
  if (!count.value) return '当前范围没有通联。'
  if (count.value > 5000) return '最多导出 5000 条；请收窄筛选范围，不会截取前 5000 条。'
  return ''
})
const omittedIssues = computed(() => preview.value?.issues.filter((issue) => issue.omitted) ?? [])
const blockingIssues = computed(() => preview.value?.issues.filter((issue) => issue.blocking) ?? [])
const visibleRows = computed(
  () => preview.value?.rows.slice((rowPage.value - 1) * 10, rowPage.value * 10) ?? [],
)
const visibleIssues = computed(
  () => preview.value?.issues.slice((issuePage.value - 1) * 25, issuePage.value * 25) ?? [],
)
const canDownload = computed(
  () =>
    !!preview.value &&
    preview.value.canDownload &&
    !dirty.value &&
    !busy.value &&
    !scopeError.value &&
    (!omittedIssues.value.length || acknowledgeOmissions.value),
)

watch([scope, format, activityId, exportTag], () => {
  preview.value = null
  corrections.value = []
  draftValues.value = {}
  dirty.value = false
  acknowledgeOmissions.value = false
  error.value = ''
  rowPage.value = 1
  issuePage.value = 1
})

function fieldKey(qsoId: string, fieldName: string) {
  return JSON.stringify([qsoId, fieldName])
}

function editField(qsoId: string, fieldName: string, value: unknown) {
  const next = String(value ?? '')
  draftValues.value[fieldKey(qsoId, fieldName)] = next
  corrections.value = [
    ...corrections.value.filter((item) => item.qsoId !== qsoId || item.fieldName !== fieldName),
    { qsoId, fieldName, value: next },
  ]
  dirty.value = true
  acknowledgeOmissions.value = false
}

function exportFilters(): QsoFilters {
  if (scope.value === 'ACTIVITY' || scope.value === 'TAG') {
    const filters = { ...qsoFiltersFromQuery({}), deleted: props.filters.deleted }
    if (scope.value === 'ACTIVITY') filters.activityId = activityId.value
    else filters.tag = exportTag.value
    return filters
  }
  return { ...props.filters }
}

function request(versions: ExportRequest['versions'] = []): ExportRequest {
  return {
    scope: scope.value === 'SELECTED' ? 'SELECTED' : 'FILTERED',
    qsoIds: scope.value === 'SELECTED' ? [...props.selectedIds] : [],
    filters: exportFilters(),
    format: format.value,
    corrections: [...corrections.value],
    versions,
    acknowledgeOmissions: false,
  }
}

async function loadPreview() {
  if (busy.value || scopeError.value) return
  busy.value = true
  error.value = ''
  preview.value = null
  acknowledgeOmissions.value = false
  try {
    const result = await exportApi.preview(props.instance.callsignId, request())
    if (!active) return
    preview.value = result
    draftValues.value = Object.fromEntries(
      result.rows.flatMap((row) =>
        row.fields.map((field) => [fieldKey(row.qsoId, field.name), field.value ?? '']),
      ),
    )
    dirty.value = false
    rowPage.value = 1
    issuePage.value = 1
  } catch (cause) {
    if (!active) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (active) busy.value = false
  }
}

async function download() {
  if (!canDownload.value || !preview.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await exportApi.download(props.instance.callsignId, {
      ...request(preview.value.versions),
      acknowledgeOmissions: acknowledgeOmissions.value,
    })
    if (!active) return
    saveFile(result.blob, result.filename)
    Toast.success('浏览器已发起保存，请核对下载列表。')
  } catch (cause) {
    if (!active) return
    const failure = await exportFailure(cause)
    error.value = failure.message
    if (failure.status === 409) preview.value = null
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (active) busy.value = false
  }
}

function downloadReport() {
  if (!preview.value) return
  const { filters, qsoIds } = request()
  const report = {
    callsignId: props.instance.callsignId,
    scope: scope.value,
    selectedQsoIds: qsoIds,
    filters,
    format: preview.value.format,
    rowCount: preview.value.rows.length,
    issues: preview.value.issues,
  }
  saveFile(
    new Blob([JSON.stringify(report, null, 2)], { type: 'application/json;charset=utf-8' }),
    'qso-export-report.json',
  )
}
defineExpose({ busy, canDownload, download })
</script>

<template>
  <div class="qsl-space-y-4 qsl-text-sm">
    <VAlert
      :closable="false"
      type="info"
      description="预览和本次修正只保存在当前页面；刷新或离开后会失效，不修改原通联。"
    />
    <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2">
      <FormKit
        v-model="scope"
        type="select"
        label="导出范围"
        :options="[
          { label: `勾选记录（${selectedIds.length} 条）`, value: 'SELECTED' },
          { label: `当前全部筛选结果（${total} 条，不限当前页）`, value: 'FILTERED' },
          { label: '按活动', value: 'ACTIVITY' },
          { label: '按标签', value: 'TAG' },
        ]"
        :disabled="busy"
      />
      <FormKit
        v-model="format"
        type="select"
        label="文件格式"
        :options="[
          { label: '标准 ADI（中文转拼音）', value: 'ADI' },
          { label: 'ADX（UTF-8 国际字段）', value: 'ADX' },
          { label: 'Cabrillo（RST＋单项交换）', value: 'CABRILLO_RST' },
          { label: 'Cabrillo（无 RST 网格交换）', value: 'CABRILLO_GRID' },
        ]"
        :disabled="busy"
      />
    </div>
    <VAlert
      v-if="isCabrillo"
      :closable="false"
      type="info"
      description="Cabrillo 仅支持 RST＋单项交换、无 RST 网格交换两类布局。每个文件须使用同一比赛标识和我方完整呼号；缺少比赛或交换内容时，可在预览中作本次修正，FREQ 修正使用 MHz。请核对未输出报告后下载。"
    />
    <ActivityPicker
      v-if="scope === 'ACTIVITY'"
      :callsign-id="instance.callsignId"
      :selected-id="activityId || undefined"
      :selected-name="activityName || undefined"
      :disabled="busy"
      button-label="选择导出活动"
      title="选择导出活动"
      include-history
      @select="activityId = $event"
      @select-name="activityName = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <p v-if="scope === 'ACTIVITY'" class="qsl-text-gray-600">
      导出该活动的全部{{
        filters.deleted ? '已删除' : '正常'
      }}通联，不受日志列表的其他筛选和勾选影响。
    </p>
    <FormKit
      v-if="scope === 'TAG'"
      v-model="tag"
      type="text"
      label="导出标签（精确）"
      placeholder="输入完整标签名"
      :help="`导出当前实例中带此标签的全部${filters.deleted ? '已删除' : '正常'}通联。`"
      maxlength="253"
      :disabled="busy"
      :delay="0"
    />
    <VAlert v-if="scopeError" :closable="false" type="error" :description="scopeError" />
    <VAlert v-if="error" :closable="false" type="error" :description="error" role="alert" />
    <VButton :disabled="busy || !!scopeError" :loading="busy" @click="loadPreview">
      {{ preview ? '重新预览' : '生成预览' }}
    </VButton>

    <template v-if="preview">
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
        <span>预览 {{ preview.rows.length }} 条 · 问题 {{ preview.issues.length }} 项</span>
        <span v-if="blockingIssues.length" class="qsl-text-red-600">
          阻断 {{ blockingIssues.length }} 项，须修正后重新预览
        </span>
        <span v-if="omittedIssues.length" class="qsl-text-amber-700">
          未输出 {{ omittedIssues.length }} 项，下载前须核对报告
        </span>
        <VButton type="secondary" size="sm" :disabled="dirty" @click="downloadReport"
          >下载本次问题报告 JSON</VButton
        >
      </div>
      <VAlert
        v-if="dirty"
        :closable="false"
        type="warning"
        description="本次修正尚未重新预览，下载已暂停。"
      />
      <section v-if="preview.issues.length" class="qsl-space-y-2">
        <h3 class="qsl-font-medium">问题与未输出字段</h3>
        <div class="qsl-max-h-48 qsl-overflow-y-auto qsl-rounded qsl-border qsl-border-gray-200">
          <div
            v-for="(issue, index) in visibleIssues"
            :key="`${issue.qsoId}-${issue.fieldName}-${issue.code}-${index}`"
            class="qsl-border-b qsl-border-gray-100 qsl-p-2"
          >
            <strong>{{ issue.blocking ? '阻断' : issue.omitted ? '未输出' : '提示' }}</strong>
            <span> · {{ issue.qsoId || '文件' }} · {{ issue.fieldName || issue.code }}</span>
            <p class="qsl-break-words qsl-text-gray-600">{{ issue.message }}</p>
          </div>
        </div>
        <div class="qsl-flex qsl-items-center qsl-gap-2">
          <VButton size="sm" :disabled="issuePage <= 1" @click="issuePage--">上一页</VButton>
          <span>问题第 {{ issuePage }} / {{ Math.ceil(preview.issues.length / 25) }} 页</span>
          <VButton
            size="sm"
            :disabled="issuePage * 25 >= preview.issues.length"
            @click="issuePage++"
            >下一页</VButton
          >
        </div>
      </section>
      <section class="qsl-space-y-2">
        <h3 class="qsl-font-medium">转换前／输出值（每页 10 条）</h3>
        <div v-for="row in visibleRows" :key="row.qsoId" class="qsl-rounded qsl-border qsl-p-3">
          <p class="qsl-mb-2 qsl-font-medium">
            {{ row.call || '呼号未知' }} · {{ row.qsoDate || '日期未知' }} · {{ row.qsoId }}
          </p>
          <div class="qsl-table-scroll">
            <table class="qsl-data-table qsl-data-table-compact qsl-min-w-[640px]">
              <thead>
                <tr>
                  <TableSortHeader
                    label="字段"
                    :direction="fieldOrder"
                    @sort="fieldOrder = $event"
                  />
                  <th>转换前</th>
                  <th>本次输出</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="field in sortRowsBy(row.fields, (item) => item.name, fieldOrder)"
                  :key="field.name"
                >
                  <td>{{ field.name }}</td>
                  <td class="qsl-max-w-xs qsl-break-words">
                    {{ field.original ?? '—' }}
                  </td>
                  <td class="qsl-min-w-60 qsl-break-words">
                    <FormKit
                      v-if="field.editable"
                      type="text"
                      :aria-label="`${row.call || row.qsoId} ${field.name} 本次输出值`"
                      :model-value="draftValues[fieldKey(row.qsoId, field.name)]"
                      :delay="0"
                      :disabled="busy"
                      @update:model-value="editField(row.qsoId, field.name, $event)"
                    />
                    <span v-else>{{ field.value ?? '—' }}</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <div class="qsl-flex qsl-items-center qsl-gap-2">
          <VButton size="sm" :disabled="rowPage <= 1" @click="rowPage--">上一页</VButton>
          <span
            >记录第 {{ rowPage }} / {{ Math.max(1, Math.ceil(preview.rows.length / 10)) }} 页</span
          >
          <VButton size="sm" :disabled="rowPage * 10 >= preview.rows.length" @click="rowPage++"
            >下一页</VButton
          >
        </div>
      </section>
      <FormKit
        v-if="omittedIssues.length"
        v-model="acknowledgeOmissions"
        type="checkbox"
        label="我已核对未输出字段及问题报告，确认本次导出仍可使用"
      />
    </template>
  </div>
</template>
