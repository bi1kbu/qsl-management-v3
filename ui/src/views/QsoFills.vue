<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import ActivityPicker from '../components/ActivityPicker.vue'
import ClockTimePicker from '../components/ClockTimePicker.vue'
import ListPagination from '../components/ListPagination.vue'
import QsoPowerField from '../components/QsoPowerField.vue'
import RequestState from '../components/RequestState.vue'
import { fillApi, type FillFields, type FillItem, type FillScope, type FillTask } from '../fill-api'
import { qsoDetailFields } from '../qso-details'
import { formatFieldValue } from '../power'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const taskId = computed(() => (typeof route.params.taskId === 'string' ? route.params.taskId : ''))
const canWrite = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const listRequest = useScopedRequest<Awaited<ReturnType<typeof fillApi.list>>>()
const detailRequest = useScopedRequest<{
  task: FillTask
  items: Awaited<ReturnType<typeof fillApi.items>>
}>()
const page = ref(1)
const busy = ref(false)
const error = ref('')
const task = computed(() => detailRequest.data.value?.task)
const items = computed(() => detailRequest.data.value?.items)
const list = computed(() => listRequest.data.value)
const listLoading = computed(() => listRequest.loading.value)
const listFailure = computed(() => listRequest.failure.value)
const detailLoading = computed(() => detailRequest.loading.value)
const detailFailure = computed(() => detailRequest.failure.value)
const taskValues = computed(() => {
  if (!task.value) return []
  const entries = Object.entries(task.value.fields).filter(
    ([key, value]) => key !== 'details' && value != null,
  )
  const details = task.value.fields.details
  if (details && typeof details === 'object') {
    entries.push(...Object.entries(details).filter(([, value]) => value != null))
  }
  return entries.map(([key, value]) => ({
    key,
    label: fieldLabel(key),
    value: formatFieldValue(key, String(value)),
  }))
})
const scopeKind = ref<FillScope['kind']>('SELECTED')
const batchId = ref('')
const activityId = ref('')
const activityName = ref('')
const selectedIds = ref('')
const evidence = ref('')
const confirmFrequencyConflict = ref(false)
const mainFields = [
  { key: 'qsoDate', label: '通联日期（UTC）', type: 'date' },
  { key: 'timeOn', label: '开始时间（UTC）', type: 'time' },
  { key: 'stationCallsign', label: '我方完整呼号', type: 'text' },
  { key: 'call', label: '对方完整呼号', type: 'text' },
  { key: 'callSubject', label: '对方呼号主体', type: 'text' },
  { key: 'mode', label: '模式', type: 'text' },
  { key: 'band', label: '波段', type: 'text' },
  { key: 'freq', label: '频率（MHz）', type: 'text' },
  { key: 'myCity', label: '我方通联地点', type: 'text' },
  { key: 'myGridsquare', label: '我方网格', type: 'text' },
  { key: 'qth', label: '对方通联地点', type: 'text' },
  { key: 'address', label: '对方邮寄地址', type: 'text' },
  { key: 'gridsquare', label: '对方网格', type: 'text' },
  { key: 'myRig', label: '我方设备', type: 'text' },
  { key: 'myAntenna', label: '我方天线', type: 'text' },
  { key: 'myFeedline', label: '我方馈线', type: 'text' },
  { key: 'txPwr', label: '我方功率', type: 'power' },
  { key: 'rig', label: '对方设备', type: 'text' },
  { key: 'antenna', label: '对方天线', type: 'text' },
  { key: 'feedline', label: '对方馈线', type: 'text' },
  { key: 'rxPwr', label: '对方功率', type: 'power' },
] as const
const fieldLabels = Object.fromEntries([
  ...mainFields.map((field) => [field.key, field.label]),
  ...qsoDetailFields.map((field) => [field.key, field.label]),
]) as Record<string, string>
const values = ref<Record<string, string>>({})
const detailValues = ref<Record<string, string>>({})
const frequencyFields = ['freq', 'band', 'freqRx', 'bandRx']
const hasFrequency = computed(() =>
  frequencyFields.some((key) => (values.value[key] ?? detailValues.value[key] ?? '').trim()),
)
const requestId = ref(crypto.randomUUID())
let poll: ReturnType<typeof setInterval> | undefined

function routeText(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

function initialScope() {
  const queryKind = routeText(route.query.scope)
  scopeKind.value =
    queryKind === 'IMPORT_BATCH' || queryKind === 'ACTIVITY' || queryKind === 'SELECTED'
      ? queryKind
      : 'SELECTED'
  batchId.value = routeText(route.query.batchId)
  activityId.value = routeText(route.query.activityId)
  const ids = route.query.qsoIds
  selectedIds.value = Array.isArray(ids) ? ids.filter(Boolean).join('\n') : routeText(ids)
}

function fieldLabel(key: string) {
  return fieldLabels[key] ?? key
}

function scopeLabel(scope: FillScope) {
  if (scope.kind === 'IMPORT_BATCH') return `导入批次 ${scope.batchId}`
  if (scope.kind === 'ACTIVITY') return `活动 ${scope.activityId}`
  return `手选 ${scope.qsoIds.length} 条`
}

function stateLabel(state: FillTask['state']) {
  return {
    PREPARING: '准备预览',
    DRAFT: '待确认',
    RUNNING: '处理中',
    PAUSED: '已暂停',
    COMPLETED: '已完成',
  }[state]
}

function itemLabel(state: FillItem['state']) {
  return {
    READY: '待补入',
    NO_CHANGE: '无需更改',
    INVALID: '预览校验失败',
    APPLIED: '已补入',
    SKIPPED: '已跳过',
    FAILED: '处理失败',
  }[state]
}

function payloadFields(): FillFields {
  const fields: FillFields = {}
  for (const [key, value] of Object.entries(values.value)) {
    if (value.trim()) fields[key] = value.trim()
  }
  const details: Record<string, string> = {}
  for (const [key, value] of Object.entries(detailValues.value)) {
    if (value.trim()) details[key] = value.trim()
  }
  if (Object.keys(details).length) fields.details = details
  return fields
}

function payloadScope(): FillScope | undefined {
  if (scopeKind.value === 'IMPORT_BATCH' && batchId.value.trim()) {
    return { kind: 'IMPORT_BATCH', batchId: batchId.value.trim(), activityId: null, qsoIds: null }
  }
  if (scopeKind.value === 'ACTIVITY' && activityId.value.trim()) {
    return { kind: 'ACTIVITY', batchId: null, activityId: activityId.value.trim(), qsoIds: null }
  }
  if (scopeKind.value === 'SELECTED') {
    const qsoIds = [
      ...new Set(selectedIds.value.split(/[\s,;，；]+/).map((id) => id.trim())),
    ].filter(Boolean)
    if (qsoIds.length) return { kind: 'SELECTED', batchId: null, activityId: null, qsoIds }
  }
  return undefined
}

async function loadList() {
  error.value = ''
  await listRequest.run(() => fillApi.list(props.instance.callsignId, page.value))
}

async function loadDetail() {
  const callsignId = props.instance.callsignId
  const id = taskId.value
  if (!id) return
  await detailRequest.run(async () => {
    const loaded = await fillApi.get(callsignId, id)
    const loadedItems = await fillApi.items(callsignId, id, page.value)
    return { task: loaded, items: loadedItems }
  })
}

function stopPolling() {
  if (poll) clearInterval(poll)
  poll = undefined
}

watch(
  () => [props.instance.callsignId, taskId.value] as const,
  () => {
    stopPolling()
    listRequest.clear()
    detailRequest.clear()
    error.value = ''
    initialScope()
    if (page.value !== 1) {
      page.value = 1
      return
    }
    if (taskId.value) void loadDetail()
    else void loadList()
  },
  { immediate: true },
)
watch(page, () => {
  if (taskId.value) void loadDetail()
  else void loadList()
})
watch(
  () => task.value?.state,
  (state) => {
    stopPolling()
    if (state === 'RUNNING') poll = setInterval(() => void loadDetail(), 3000)
  },
)
watch(
  () => [listRequest.failure.value, detailRequest.failure.value],
  (failures) => {
    for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
  },
)
watch(
  [
    scopeKind,
    batchId,
    activityId,
    selectedIds,
    evidence,
    confirmFrequencyConflict,
    values,
    detailValues,
  ],
  () => (requestId.value = crypto.randomUUID()),
  { deep: true },
)
onUnmounted(stopPolling)

async function create() {
  if (!canWrite.value || busy.value) return
  const scope = payloadScope()
  const fields = payloadFields()
  if (!scope) {
    error.value = '请选择范围并填写对应的批次、活动或通联 ID。'
    return
  }
  if (!Object.keys(fields).length) {
    error.value = '请填写至少一个有真实依据的补空值。'
    return
  }
  if (!evidence.value.trim()) {
    error.value = '请填写资料依据。'
    return
  }
  const callsignId = props.instance.callsignId
  try {
    busy.value = true
    error.value = ''
    const created = await fillApi.create(callsignId, {
      requestId: requestId.value,
      scope,
      fields,
      evidence: evidence.value.trim(),
      confirmFrequencyConflict: confirmFrequencyConflict.value,
    })
    Toast.success('补空预览已保存，请逐条核对。')
    await router.push({
      name: 'QslQsoFillDetail',
      params: { taskId: created.id },
      query: { callsignId },
    })
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}

async function changeTask(action: 'confirm' | 'continue') {
  if (!task.value || !canWrite.value || busy.value) return
  const callsignId = props.instance.callsignId
  const id = task.value.id
  const version = task.value.version
  try {
    busy.value = true
    error.value = ''
    if (action === 'confirm') await fillApi.confirm(callsignId, id, version)
    else await fillApi.continue(callsignId, id, version)
    Toast.success(action === 'confirm' ? '任务已确认，后台开始补空。' : '任务已继续。')
    if (props.instance.callsignId === callsignId && taskId.value === id) await loadDetail()
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="error" :closable="false" type="error" :description="error" role="alert" />
    <template v-if="!taskId">
      <VCard v-if="canWrite" title="新建批量补空">
        <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
          按所选范围为每条通联补入同一个实际值。空着的字段保持未指定；不同值请分别建立任务。预览会保存，确认后关闭页面仍继续执行。
        </p>
        <fieldset :disabled="busy" class="qsl-space-y-4">
          <FormKit
            v-model="scopeKind"
            type="select"
            label="补空范围"
            :options="[
              { label: '手选通联', value: 'SELECTED' },
              { label: '导入批次', value: 'IMPORT_BATCH' },
              { label: '活动', value: 'ACTIVITY' },
            ]"
            :delay="0"
          />
          <FormKit
            v-if="scopeKind === 'IMPORT_BATCH'"
            v-model="batchId"
            type="text"
            label="导入批次 ID"
            help="可在日志导入批次详情的地址中查看。仅选择当前呼号实例内的记录。"
            :delay="0"
          />
          <div v-else-if="scopeKind === 'ACTIVITY'" class="qsl-space-y-2">
            <p class="qsl-text-sm qsl-font-medium">活动</p>
            <ActivityPicker
              :callsign-id="instance.callsignId"
              :selected-id="activityId || undefined"
              :selected-name="activityName"
              button-label="选择活动"
              title="选择补空范围内的活动"
              :disabled="busy"
              @select="activityId = $event"
              @select-name="activityName = $event"
              @access-denied="emit('access-denied', $event)"
            />
            <p v-if="activityId" class="qsl-text-xs qsl-text-gray-500">
              {{ activityName || activityId }}
            </p>
          </div>
          <FormKit
            v-else
            v-model="selectedIds"
            type="textarea"
            label="通联 ID"
            help="每行一个 ID，也可用逗号分隔。可从通联详情地址取得。"
            :delay="0"
          />
        </fieldset>
      </VCard>
      <VCard v-if="canWrite" title="统一补入的真实值">
        <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
          仅填写有资料依据的字段。日期与时间按 UTC，频率按 MHz，功率可填瓦数或选择档位。
        </p>
        <fieldset
          :disabled="busy"
          class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
        >
          <template v-for="field in mainFields" :key="field.key">
            <ClockTimePicker
              v-if="field.type === 'time'"
              minute-only
              v-model="values[field.key]"
              :label="field.label"
              :disabled="busy"
            />
            <QsoPowerField
              v-else-if="field.type === 'power'"
              :model-value="values[field.key] ?? ''"
              :label="field.label"
              :disabled="busy"
              @update:model-value="values[field.key] = $event"
            />
            <FormKit
              v-else
              v-model="values[field.key]"
              :type="field.type"
              :label="field.label"
              :delay="0"
              outer-class="!qsl-py-0"
            />
          </template>
        </fieldset>
        <details class="qsl-mt-4">
          <summary class="qsl-cursor-pointer qsl-font-medium">ADIF 补充与国际字段</summary>
          <fieldset
            :disabled="busy"
            class="qsl-mt-3 qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
          >
            <template v-for="field in qsoDetailFields" :key="field.key">
              <ClockTimePicker
                v-if="field.type === 'time'"
                minute-only
                v-model="detailValues[field.key]"
                :label="field.label"
                :disabled="busy"
              />
              <FormKit
                v-else
                v-model="detailValues[field.key]"
                :type="field.type"
                :label="field.label"
                :inputmode="'inputmode' in field ? field.inputmode : undefined"
                :delay="0"
                outer-class="!qsl-py-0"
              />
            </template>
          </fieldset>
        </details>
      </VCard>
      <VCard v-if="canWrite" title="依据与预览">
        <FormKit
          v-model="evidence"
          type="textarea"
          label="资料依据 *"
          help="填写可追溯的资料来源，例如纸质日志册页或核对记录。"
          maxlength="2000"
          :delay="0"
        />
        <label v-if="hasFrequency" class="qsl-mt-3 qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm">
          <input v-model="confirmFrequencyConflict" type="checkbox" :disabled="busy" />
          已核对并确认保留与波段不一致的频率（如有）
        </label>
        <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          预览会列出补入、已有值冲突及字段组合校验结果。执行时会重新检查，只补仍为空的字段。
        </p>
        <VButton class="qsl-mt-4" :loading="busy" :disabled="busy" @click="create"
          >生成预览</VButton
        >
      </VCard>
      <VCard title="补空任务" :body-class="['!qsl-p-0']">
        <RequestState :loading="listLoading" :failure="listFailure" @retry="loadList" />
        <VEmpty v-if="list?.items.length === 0" title="暂无补空任务" />
        <div v-else-if="list" class="qsl-divide-y">
          <div v-for="row in list.items" :key="row.id" class="qsl-list-item">
            <VButton
              type="secondary"
              size="sm"
              :route="{
                name: 'QslQsoFillDetail',
                params: { taskId: row.id },
                query: { callsignId: instance.callsignId },
              }"
              >{{ scopeLabel(row.scope) }}</VButton
            >
            <p class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
              {{ stateLabel(row.state) }} · {{ row.total }} 条 · {{ row.createdBy }} ·
              {{ displayTimeText(displayInstant(row.createdAt, timeZone)) }}
            </p>
            <p v-if="row.reason" class="qsl-mt-1 qsl-text-xs qsl-text-amber-700">
              {{ row.reason }}
            </p>
          </div>
        </div>
        <template v-if="list" #footer>
          <ListPagination
            :page="page"
            :size="list.size"
            :total="list.total"
            @change="page = $event"
          />
        </template>
      </VCard>
    </template>
    <template v-else>
      <VCard title="批量补空任务">
        <VButton
          type="secondary"
          size="sm"
          :route="{ name: 'QslQsoFills', query: { callsignId: instance.callsignId } }"
          >返回任务列表</VButton
        >
        <RequestState :loading="detailLoading" :failure="detailFailure" @retry="loadDetail" />
        <template v-if="task">
          <p class="qsl-mt-4 qsl-text-sm">
            {{ stateLabel(task.state) }} · {{ scopeLabel(task.scope) }} · 共 {{ task.total }} 条
          </p>
          <p class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
            创建人 {{ task.createdBy }} ·
            {{ displayTimeText(displayInstant(task.createdAt, timeZone)) }}
            <template v-if="task.runner"> · 执行人 {{ task.runner }}</template>
          </p>
          <p v-if="task.runner" class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
            继续处理仍由原执行人 {{ task.runner }} 执行；如其权限失效，恢复后才能继续。
          </p>
          <p class="qsl-mt-2 qsl-text-sm">资料依据：{{ task.evidence }}</p>
          <div class="qsl-mt-2 qsl-text-sm">
            <p>确认的统一值：</p>
            <ul class="qsl-ml-5 qsl-list-disc">
              <li v-for="field in taskValues" :key="field.key">
                {{ field.label }}：{{ field.value }}
              </li>
            </ul>
          </div>
          <p v-if="task.reason" class="qsl-mt-2 qsl-text-sm qsl-text-amber-700">
            {{ task.reason }}
          </p>
          <p class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
            待补 {{ task.counts.READY ?? 0 }} · 已补 {{ task.counts.APPLIED ?? 0 }} · 无变化
            {{ task.counts.NO_CHANGE ?? 0 }} · 校验失败 {{ task.counts.INVALID ?? 0 }} · 执行失败
            {{ task.counts.FAILED ?? 0 }} · 跳过 {{ task.counts.SKIPPED ?? 0 }}
          </p>
          <div class="qsl-mt-4 qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-if="canWrite && task.state === 'DRAFT'"
              :loading="busy"
              :disabled="busy"
              @click="changeTask('confirm')"
              >确认并开始后台补空</VButton
            >
            <VButton
              v-if="
                canWrite &&
                (task.state === 'PAUSED' ||
                  task.state === 'PREPARING' ||
                  (task.auditPending && ['DRAFT', 'COMPLETED'].includes(task.state)))
              "
              type="secondary"
              :loading="busy"
              :disabled="busy"
              @click="changeTask('continue')"
              >手动继续</VButton
            >
            <VButton type="secondary" :disabled="busy" @click="loadDetail">刷新结果</VButton>
          </div>
          <p v-if="task.state === 'RUNNING'" class="qsl-mt-2 qsl-text-xs qsl-text-gray-500">
            后台处理仍在进行；离开页面不会中断。页面打开时自动刷新进度。
          </p>
        </template>
      </VCard>
      <VCard title="逐条预览与结果" :body-class="['!qsl-p-0']">
        <VEmpty v-if="items?.items.length === 0" title="此页没有条目" />
        <div v-else-if="items" class="qsl-divide-y">
          <div v-for="item in items.items" :key="item.number" class="qsl-list-item qsl-space-y-2">
            <p class="qsl-text-sm qsl-font-medium">
              #{{ item.number }} · {{ itemLabel(item.state) }} ·
              <VButton
                type="secondary"
                size="sm"
                :route="{
                  name: 'QslQsoDetail',
                  params: { qsoId: item.qsoId },
                  query: { callsignId: instance.callsignId },
                }"
                >查看通联 {{ item.qsoId }}</VButton
              >
            </p>
            <p v-if="item.previewError" class="qsl-text-sm qsl-text-red-600" role="alert">
              预览校验：{{ item.previewError }}
            </p>
            <p v-if="item.error" class="qsl-text-sm qsl-text-red-600" role="alert">
              执行结果：{{ item.error }}
            </p>
            <div v-for="diff in item.preview" :key="diff.field">
              <span :class="diff.kind === 'CONFLICT' ? 'qsl-text-amber-700' : 'qsl-text-green-700'">
                {{ diff.kind === 'FILL' ? '补入' : '冲突 · 保留已有值' }}
              </span>
              · {{ fieldLabel(diff.field) }}：{{ formatFieldValue(diff.field, diff.before) }} →
              {{ formatFieldValue(diff.field, diff.incoming) }}
            </div>
            <p v-if="item.changedFields.length" class="qsl-text-xs qsl-text-gray-600">
              实际补入：{{ item.changedFields.map(fieldLabel).join('、') }}
            </p>
            <p v-if="item.attemptedAt" class="qsl-text-xs qsl-text-gray-500">
              {{ item.actor }} · {{ displayTimeText(displayInstant(item.attemptedAt, timeZone)) }}
            </p>
          </div>
        </div>
        <template v-if="items" #footer>
          <ListPagination
            :page="page"
            :size="items.size"
            :total="items.total"
            @change="page = $event"
          />
        </template>
      </VCard>
    </template>
  </div>
</template>
