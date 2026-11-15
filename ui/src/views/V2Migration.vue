<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  migrationApi,
  type MigrationCard,
  type MigrationConfirmation,
  type MigrationDesign,
  type MigrationDetail,
  type MigrationJob,
  type MigrationLinkChoice,
  type MigrationOverview,
} from '../migration-api'
import { captureMigrationTimeContext } from '../migration-time'
import { chooseFirstMigrationCards, unresolvedMigrationLinks } from '../migration-selection'
import { cardUsageOptions } from '../card-design-usages'
import type { CardUsages } from '../card-api'
import { stockQuantity } from '../stock-form'
import { requestFailure } from '../request-failure'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import ListFilterBar from '../components/ListFilterBar.vue'
import MigrationSourceArchive from '../components/MigrationSourceArchive.vue'

interface DesignReview {
  sourceId: string
  usages: CardUsages
  order: string
  countedBlankCards: string
}

const overview = ref<MigrationOverview>()
const detail = ref<MigrationDetail>()
const loading = ref(false)
const busy = ref(false)
const reading = ref(false)
const forbidden = ref(false)
const listError = ref('')
const actionError = ref('')
const uncertain = ref(false)
const serverTimeZone = ref('')
const browserTimeZone = ref('')
const callsign = ref('')
const fillQsoCallsign = ref(false)
const qsoCallsign = ref('')
const designs = ref<DesignReview[]>([])
const choices = ref<Record<string, MigrationLinkChoice>>({})
const checkedIds = ref<string[]>([])
const confirmSnapshots = ref(false)
const confirmIgnored = ref(false)
const shortcutMessage = ref('')
const original = ref('')
const { timeZone } = useTimeDisplay()
const preview = computed(() => detail.value?.preview)
const ready = computed(() => detail.value?.job.state === 'READY')
const disabled = computed(() => busy.value || reading.value || forbidden.value || uncertain.value)
const formSnapshot = computed(() =>
  JSON.stringify({
    callsign: callsign.value,
    fillQsoCallsign: fillQsoCallsign.value,
    qsoCallsign: qsoCallsign.value,
    designs: designs.value,
    choices: choices.value,
    confirmSnapshots: confirmSnapshots.value,
    confirmIgnored: confirmIgnored.value,
  }),
)
const dirty = computed(() => ready.value && formSnapshot.value !== original.value)
useUnsavedForm(dirty, busy)
const manualLinks = computed(
  () => preview.value?.receivedLinks.filter((row) => row.candidates.length > 1) ?? [],
)
const unresolved = computed(() =>
  unresolvedMigrationLinks(preview.value?.receivedLinks ?? [], choices.value),
)
const fixedLinkCount = computed(
  () => preview.value?.receivedLinks.filter((row) => row.initialChoice?.cardId).length ?? 0,
)
const allChecked = computed(
  () =>
    manualLinks.value.length > 0 &&
    manualLinks.value.every((row) => checkedIds.value.includes(row.sourceReceivedId)),
)
const activeJob = computed(() =>
  overview.value?.jobs.some((job) => ['PREVIEWING', 'RUNNING', 'PAUSED'].includes(job.state)),
)
const designOrder = computed(() =>
  Object.fromEntries(designs.value.map((row) => [row.sourceId, parseOrder(row.order)])),
)
const requirements = computed(() => {
  const messages: string[] = []
  if (!preview.value || !ready.value) return messages
  if (preview.value.issues.length)
    messages.push(`旧数据有 ${preview.value.issues.length} 项预检问题，须先处理后重新预览。`)
  if (!preview.value.counts.classificationComplete)
    messages.push('卡片分类未完成，不能按未知数量迁移。')
  if (!callsign.value.trim()) messages.push('请核对并填写目标实例主呼号。')
  if (fillQsoCallsign.value && !qsoCallsign.value.trim())
    messages.push('勾选补齐 QSO 后须填写明确的我方完整呼号。')
  if (designs.value.some((row) => parseOrder(row.order) === null))
    messages.push('请为每款卡填写有效整数顺序。')
  if (
    designs.value.some(
      (row) => row.countedBlankCards.trim() && stockQuantity(row.countedBlankCards) === null,
    )
  )
    messages.push('盘点空白卡数须为空或有效非负整数。')
  if (unresolved.value.length)
    messages.push(`还有 ${unresolved.value.length} 件来物关联待选；可明确选择不关联。`)
  if (!confirmSnapshots.value) messages.push('请确认现存 QSO 与当前卡款图片将固化为独立卡片快照。')
  if (!confirmIgnored.value) messages.push('请确认未制空白活动卡的排除结果。')
  return messages
})
const canConfirm = computed(
  () => ready.value && !!preview.value && !disabled.value && requirements.value.length === 0,
)
let timer: ReturnType<typeof setInterval> | undefined
let polling = false
let disposed = false
let detailRequest = 0
let listRequest = 0

const states: Record<MigrationJob['state'], string> = {
  PREVIEWING: '正在读取旧数据',
  READY: '等待核对',
  RUNNING: '迁移中',
  PAUSED: '已暂停，等待手动继续',
  COMPLETED: '迁移完成',
  FAILED: '失败',
}

function parseOrder(value: string): number | null {
  const text = value.trim()
  if (!/^-?\d+$/.test(text)) return null
  const number = Number(text)
  return Number.isInteger(number) && number >= -2147483648 && number <= 2147483647 ? number : null
}

function count(value: number | null | undefined) {
  return value == null ? '未知' : String(value)
}
function formatTime(value: string) {
  return displayTimeText(displayInstant(value, timeZone.value))
}
function stockBasis(row: MigrationDesign) {
  const basis = row.stock?.basis
  if (basis === 'SOURCE_TOTAL') return '沿用旧总量'
  if (basis === 'RAISED_TO_OCCUPIED') return '补至实体占量（非盘点）'
  if (basis === 'COUNTED_BLANK_CARDS') return '实际空白卡盘点'
  return '待核对'
}

function errorText(error: unknown) {
  const failure = requestFailure(error)
  if (failure.forbidden) {
    forbidden.value = true
    overview.value = undefined
    detail.value = undefined
    designs.value = []
    choices.value = {}
    callsign.value = ''
    qsoCallsign.value = ''
    detailRequest++
    listRequest++
    reading.value = false
    return failure.status === 401
      ? '登录已失效，请重新登录。'
      : '当前账号无权访问 2.x 数据迁移，请使用超级管理员账号。'
  }
  return failure.message
}

function acceptDetail(value: MigrationDetail) {
  const initialize = detail.value?.job.id !== value.job.id || !detail.value.preview
  detail.value = value
  uncertain.value = false
  if (!initialize || !value.preview) return
  const sourceCalls = value.preview.stationProfiles
    .map((item) => item.sourceCallsign)
    .filter((item): item is string => !!item)
  callsign.value = sourceCalls.length === 1 ? sourceCalls[0] : ''
  qsoCallsign.value = callsign.value
  fillQsoCallsign.value = false
  designs.value = value.preview.designRows.map((row) => ({
    sourceId: row.sourceId,
    usages: { ...row.usages },
    order: row.sortOrder == null ? '' : String(row.sortOrder),
    countedBlankCards: '',
  }))
  choices.value = {}
  checkedIds.value = []
  confirmSnapshots.value = false
  confirmIgnored.value = false
  shortcutMessage.value = ''
  original.value = formSnapshot.value
}

async function load(quiet = false) {
  const request = ++listRequest
  if (!quiet) loading.value = true
  try {
    const result = await migrationApi.list()
    if (disposed || request !== listRequest) return
    overview.value = result
    forbidden.value = false
    listError.value = ''
  } catch (error) {
    if (!disposed && request === listRequest) listError.value = errorText(error)
  } finally {
    if (!disposed) loading.value = false
  }
}

async function readDetail(id: string) {
  const request = ++detailRequest
  reading.value = true
  try {
    const result = await migrationApi.get(id)
    if (disposed || request !== detailRequest) return
    acceptDetail(result)
  } catch (error) {
    if (!disposed && request === detailRequest) actionError.value = errorText(error)
  } finally {
    if (!disposed && request === detailRequest) reading.value = false
  }
}

async function openJob(id: string) {
  if (busy.value || reading.value) return
  if (dirty.value && detail.value?.job.id !== id) {
    Dialog.warning({
      title: '放弃当前尚未提交的核对选择？',
      description: '打开另一任务将清除本页选择；后台任务仍会保留。',
      confirmText: '放弃并打开',
      cancelText: '继续核对',
      showCancel: true,
      onConfirm: () => showJob(id),
    })
    return
  }
  await showJob(id)
}

async function showJob(id: string) {
  actionError.value = ''
  if (detail.value?.job.id !== id) detail.value = undefined
  await readDetail(id)
}

async function perform(operation: () => Promise<MigrationJob>) {
  if (busy.value || forbidden.value) return
  busy.value = true
  actionError.value = ''
  try {
    const job = await operation()
    if (disposed) return
    if (detail.value?.job.id === job.id) detail.value = { ...detail.value, job }
    else detail.value = { job, preview: null, receivedInfo: {}, cardInfo: {} }
    await readDetail(job.id)
    await load(true)
  } catch (error) {
    if (disposed) return
    const failure = requestFailure(error)
    uncertain.value =
      failure.status === undefined || failure.status === 409 || failure.status >= 500
    const message = errorText(error)
    actionError.value = forbidden.value
      ? message
      : `${message} 请重新读取任务，核对实际状态；当前输入保留。`
    if (!forbidden.value) await load(true)
  } finally {
    if (!disposed) busy.value = false
  }
}

async function startPreview() {
  // The old-source freeze already maintains QSL; the server decides other maintenance conflicts.
  if (!overview.value || disabled.value || activeJob.value) return
  actionError.value = ''
  if (!serverTimeZone.value.trim()) {
    actionError.value = '请明确填写旧服务器的 IANA 时区。'
    return
  }
  try {
    browserTimeZone.value = captureMigrationTimeContext().browserTimeZone
  } catch (error) {
    actionError.value = errorText(error)
    return
  }
  const input = {
    browserTimeZone: browserTimeZone.value,
    serverTimeZone: serverTimeZone.value.trim(),
  }
  if (dirty.value) {
    Dialog.warning({
      title: '重新读取旧数据并放弃本页核对选择？',
      description: '将创建新的预览，当前尚未提交的核对选择不会自动带入。原任务记录仍保留。',
      confirmText: '重新读取旧数据',
      cancelText: '继续当前核对',
      showCancel: true,
      onConfirm: () => perform(() => migrationApi.preview(input)),
    })
    return
  }
  await perform(() => migrationApi.preview(input))
}

function toggleAll(checked: boolean) {
  checkedIds.value = checked ? manualLinks.value.map((row) => row.sourceReceivedId) : []
}

function chooseFirst() {
  const before = unresolved.value.length
  choices.value = chooseFirstMigrationCards(
    manualLinks.value,
    choices.value,
    new Set(checkedIds.value),
    designOrder.value,
  )
  const changed = before - unresolved.value.length
  shortcutMessage.value = `本次已为 ${changed} 件勾选且未决定的来物选择卡片。已有选择保持；并列或缺少顺序的项仍待手选。`
}

function chooseLink(id: string, value: string) {
  if (value === '') {
    const next = { ...choices.value }
    delete next[id]
    choices.value = next
  } else choices.value = { ...choices.value, [id]: { cardId: value === '__none__' ? null : value } }
}

function selectionValue(id: string) {
  const choice = choices.value[id]
  return choice === undefined ? '' : (choice.cardId ?? '__none__')
}

function candidateLabel(card: MigrationCard) {
  const info = detail.value?.cardInfo[card.sourceCardId]
  return `旧卡 ${card.sourceCardId} · 卡款 ${card.cardVersion} · ${info?.call || '呼号未记录'} · ${[info?.date, info?.time].filter(Boolean).join(' ') || '日期时间未记录'}（旧原文）`
}

function sortedCandidates(cards: MigrationCard[]) {
  return [...cards].sort((left, right) => {
    const a = designOrder.value[left.sourceDesignId]
    const b = designOrder.value[right.sourceDesignId]
    if (a == null) return b == null ? 0 : 1
    if (b == null) return -1
    return a - b
  })
}

function confirmMigration() {
  if (!canConfirm.value || !detail.value) return
  const input: MigrationConfirmation = {
    version: detail.value.job.version,
    callsign: callsign.value.trim(),
    confirmedQsoStationCallsign: fillQsoCallsign.value ? qsoCallsign.value.trim() : null,
    designs: {},
    receivedLinks: { ...choices.value },
    confirmSnapshots: true,
  }
  for (const row of designs.value) {
    const order = parseOrder(row.order)
    if (order === null) return
    input.designs[row.sourceId] = {
      usages: { ...row.usages },
      order,
      countedBlankCards: row.countedBlankCards.trim() ? stockQuantity(row.countedBlankCards) : null,
    }
  }
  const jobId = detail.value.job.id
  Dialog.warning({
    title: '确认将旧数据迁入 3.0？',
    description: `目标主呼号 ${input.callsign}，归任务执行账号所有。将按本页核对选择写入数据并固化卡片快照；开始后不能清理半成品，暂停时须按原计划手动继续。库存及关系由服务端再次核验。`,
    confirmText: '确认并开始迁移',
    confirmType: 'primary',
    cancelText: '返回核对',
    showCancel: true,
    onConfirm: () => perform(() => migrationApi.confirm(jobId, input)),
  })
}

async function continueMigration() {
  const job = detail.value?.job
  if (!job || job.state !== 'PAUSED' || disabled.value) return
  await perform(() => migrationApi.continue(job.id, job.version))
}

async function refresh() {
  actionError.value = ''
  await load()
  if (detail.value && !forbidden.value) await readDetail(detail.value.job.id)
  else if (!forbidden.value) uncertain.value = false
}

onMounted(() => {
  try {
    browserTimeZone.value = captureMigrationTimeContext().browserTimeZone
  } catch (error) {
    actionError.value = errorText(error)
  }
  void load()
  timer = setInterval(async () => {
    if (
      polling ||
      busy.value ||
      reading.value ||
      forbidden.value ||
      !overview.value?.jobs.some((job) => ['PREVIEWING', 'RUNNING'].includes(job.state))
    )
      return
    polling = true
    try {
      await load(true)
      if (detail.value && ['PREVIEWING', 'RUNNING'].includes(detail.value.job.state))
        await readDetail(detail.value.job.id)
    } finally {
      polling = false
    }
  }, 3000)
})
onUnmounted(() => {
  disposed = true
  if (timer) clearInterval(timer)
})
</script>

<template>
  <section>
    <VPageHeader title="2.x 数据迁移">
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-mx-auto qsl-max-w-7xl qsl-space-y-4 qsl-p-4">
      <VAlert
        v-if="listError"
        type="error"
        :closable="false"
        title="无法读取迁移任务"
        :description="listError"
      >
        <template #actions
          ><VButton :disabled="loading || busy" @click="refresh">重新读取</VButton></template
        >
      </VAlert>
      <VAlert
        v-if="actionError"
        type="error"
        :closable="false"
        title="操作尚未完成确认"
        :description="actionError"
      >
        <template #actions
          ><VButton :disabled="busy || reading" @click="refresh">重新读取任务</VButton></template
        >
      </VAlert>
      <VAlert
        v-if="overview?.maintaining"
        type="warning"
        :closable="false"
        title="QSL 正在维护"
        description="普通业务写入和后台任务暂停。关闭本页不会停止迁移；任务完成并通过校验后解除维护。"
      />
      <p v-if="loading && !overview" role="status">正在读取迁移任务…</p>

      <VCard
        v-if="
          overview &&
          !forbidden &&
          !activeJob &&
          !overview.jobs.some((job) => job.state === 'COMPLETED')
        "
        title="读取旧数据"
      >
        <div class="qsl-space-y-4">
          <FormKit
            v-model="serverTimeZone"
            type="text"
            label="旧服务器 IANA 时区 *"
            placeholder="例如 Asia/Shanghai"
            help="填写这次旧站实际使用的服务器时区；无时区的审核时间按此转换。不能由当前浏览器时区推定。"
            :disabled="disabled"
            :delay="0"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            当前浏览器时区：{{
              browserTimeZone || '无法读取'
            }}。眼球记录按来源规则使用此时区，开始预览时固定，不受页头显示时区影响。
          </p>
          <VButton
            type="primary"
            :disabled="disabled || !serverTimeZone.trim() || !browserTimeZone"
            @click="startPreview"
            >读取旧数据并生成预览</VButton
          >
        </div>
      </VCard>

      <VCard v-if="detail" title="当前迁移任务">
        <div class="qsl-space-y-3 qsl-text-sm">
          <p class="qsl-break-all qsl-font-medium">
            {{ states[detail.job.state] }} · {{ detail.job.id }}
          </p>
          <p>执行账号：{{ detail.job.actor }} · 创建：{{ formatTime(detail.job.createdAt) }}</p>
          <p v-if="ready" class="qsl-text-gray-600">
            仅本任务执行账号可确认迁移；目标实例将归该账号所有。
          </p>
          <p role="status">已完成 {{ detail.job.completed }} / {{ detail.job.total }} 项</p>
          <p v-if="['PREVIEWING', 'RUNNING'].includes(detail.job.state)" class="qsl-text-gray-600">
            正在后台处理，页面会自动更新。关闭页面后可从任务记录重新打开。
          </p>
          <p v-if="detail.job.reason" class="qsl-break-all qsl-text-red-600">
            {{ detail.job.reason }}
          </p>
          <p v-if="preview">
            本计划固定时区：旧服务器 {{ preview.serverTimeZone }} · 执行者浏览器
            {{ preview.browserTimeZone }}
          </p>
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton :disabled="busy || reading" @click="refresh">重新读取任务</VButton>
            <VButton
              v-if="detail.job.state === 'PAUSED'"
              type="primary"
              :disabled="disabled"
              @click="continueMigration"
              >按原计划继续</VButton
            >
            <RouterLink
              v-if="detail.job.state === 'COMPLETED' && detail.job.callsignId"
              :to="{ name: 'QslInstanceManagement' }"
              class="qsl-text-primary"
              >前往实例管理</RouterLink
            >
          </div>
        </div>
      </VCard>

      <template v-if="ready && preview && !forbidden">
        <VCard title="迁入范围与缺项核对">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>
              原 QSO {{ preview.counts.sourceQsoRecords }} 条 · 原卡记录
              {{ preview.counts.sourceCardRecords }} 条 · 保留实体卡
              {{ count(preview.counts.physicalCards) }} 张
            </p>
            <p>
              排除明确未制作的空白线下活动卡
              {{ count(preview.counts.ignoredCardRecords) }} 条；非实物声明
              {{ count(preview.counts.nonPhysicalCardRecords) }} 条不生成实体卡。
            </p>
            <p>
              已制作的空白活动卡仍保留实体和耗用，面交结果保持未知。历史缺项继续留空；未查明的办理时刻不补为当前时间。
            </p>
            <VAlert
              v-if="preview.issues.length"
              type="error"
              :closable="false"
              title="旧数据仍有预检问题"
              description="以下问题阻止开始迁移。处理来源后须重新生成预览，不能忽略或以默认值补齐。"
            />
            <div v-if="preview.issues.length" class="qsl-overflow-x-auto">
              <table class="qsl-data-table">
                <thead>
                  <tr>
                    <th>来源类型</th>
                    <th>原记录</th>
                    <th>字段</th>
                    <th>问题</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(issue, index) in preview.issues" :key="index">
                    <td>{{ issue.kind }}</td>
                    <td class="qsl-break-all">
                      {{
                        issue.sourceId ||
                        (issue.sourcePosition == null ? '未记录' : `第 ${issue.sourcePosition} 项`)
                      }}
                    </td>
                    <td>{{ issue.path }}</td>
                    <td>{{ issue.code }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p v-else>本次预览未报告阻断问题；附件、库存及最终关系在提交时由服务端再次核验。</p>
          </div>
        </VCard>

        <VCard title="目标实例与我方呼号">
          <div class="qsl-space-y-3">
            <p class="qsl-text-sm qsl-text-gray-600">
              旧台站主呼号：{{
                preview.stationProfiles.map((item) => item.sourceCallsign || '未记录').join('、') ||
                '未记录'
              }}。新实例归本任务执行账号所有。
            </p>
            <FormKit
              v-model="callsign"
              type="text"
              label="目标实例主呼号 *"
              :disabled="disabled"
              :delay="0"
            />
            <FormKit
              v-model="fillQsoCallsign"
              type="checkbox"
              label="明确用以下我方完整呼号补齐旧 QSO 的我方呼号缺项"
              help="默认不补齐；不勾选时缺项保持未知，不改已有呼号。"
              :disabled="disabled"
              :delay="0"
            />
            <FormKit
              v-if="fillQsoCallsign"
              v-model="qsoCallsign"
              type="text"
              label="用于补齐的我方完整呼号 *"
              :disabled="disabled"
              :delay="0"
            />
          </div>
        </VCard>

        <VCard title="卡款用途、顺序与库存">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>
              三个可用类型独立核对，可全部关闭；申请预占与用途是否兼容由服务端校验。顺序越小越靠前，将用于下方人工触发的关联快捷选择。
            </p>
            <p>
              表中库存为当前服务端预览。填写盘点覆盖后，最终库存由服务端重新计算；这里的盘点数只填写剩余空白卡（含已预占空白卡），不是卡款总数，不再加上已用量。
            </p>
            <div class="qsl-overflow-x-auto">
              <table class="qsl-data-table">
                <thead>
                  <tr>
                    <th>卡款</th>
                    <th>旧基数</th>
                    <th>实体占量</th>
                    <th>申请预占</th>
                    <th>迁入总量</th>
                    <th>可用</th>
                    <th>依据</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in preview.designRows" :key="row.sourceId">
                    <td>{{ row.cardVersion }}</td>
                    <td>{{ count(row.sourceBase) }}</td>
                    <td>{{ count(row.occupiedCards) }}</td>
                    <td>{{ count(row.reservedCards) }}</td>
                    <td>{{ count(row.stock?.targetTotal) }}</td>
                    <td>{{ count(row.stock?.availableCards) }}</td>
                    <td>
                      {{ stockBasis(row) }}
                      <p v-if="row.stock?.problem" class="qsl-text-red-600">
                        {{ row.stock.problem }}
                      </p>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div class="qsl-divide-y qsl-divide-gray-100">
              <div
                v-for="row in designs"
                :key="row.sourceId"
                class="qsl-grid qsl-gap-4 qsl-py-4 md:qsl-grid-cols-3"
              >
                <fieldset class="qsl-space-y-2">
                  <legend class="qsl-mb-2 qsl-font-medium">
                    卡款
                    {{
                      preview.designRows.find((design) => design.sourceId === row.sourceId)
                        ?.cardVersion
                    }}
                  </legend>
                  <FormKit
                    v-for="usage in cardUsageOptions"
                    :key="usage.key"
                    v-model="row.usages[usage.key]"
                    type="checkbox"
                    :label="usage.label"
                    :disabled="disabled"
                    :delay="0"
                  />
                </fieldset>
                <FormKit
                  v-model="row.order"
                  type="text"
                  inputmode="numeric"
                  label="核对后的卡款顺序 *"
                  help="沿用旧排序，可按实际先后调整。并列时不会猜选关联卡片。"
                  :disabled="disabled"
                  :delay="0"
                />
                <FormKit
                  v-model="row.countedBlankCards"
                  type="text"
                  inputmode="numeric"
                  label="实际盘点剩余空白卡（可选）"
                  help="空白表示沿用预览对账；填 0 表示盘点后没有空白卡。填写后须核对服务端结果。"
                  :disabled="disabled"
                  :delay="0"
                />
              </div>
            </div>
          </div>
        </VCard>

        <VCard title="来物与我方卡片关联核对" :body-class="['!qsl-p-0']">
          <div class="qsl-space-y-3 qsl-p-4 qsl-text-sm">
            <p>
              已保持 {{ fixedLinkCount }} 件唯一原关联；{{
                manualLinks.length
              }}
              件有多个实体候选，须明确选择一张卡或不关联。当前待选 {{ unresolved.length }} 件。
            </p>
            <p>
              候选只来自原件实际关联；旧卡日期时间按原文展示，不受页头时区切换影响。快捷操作只处理当前勾选且尚未决定的项，不覆盖手选；最靠前仍有多个候选时保留待选。
            </p>
          </div>
          <ListFilterBar v-if="manualLinks.length">
            <FormKit
              type="checkbox"
              label="勾选本表全部待核对来物"
              :model-value="allChecked"
              :disabled="disabled"
              :delay="0"
              @update:model-value="toggleAll(Boolean($event))"
            />
            <template #actions
              ><VButton :disabled="disabled || !checkedIds.length" @click="chooseFirst"
                >均绑定卡款靠前的卡片编号</VButton
              ></template
            >
          </ListFilterBar>
          <p v-if="shortcutMessage" class="qsl-p-4 qsl-text-sm" role="status">
            {{ shortcutMessage }}
          </p>
          <VEmpty
            v-if="!manualLinks.length"
            title="没有多候选关联"
            message="唯一已确定关联将保留，无须重复确认。"
          />
          <div v-else class="qsl-overflow-x-auto">
            <table class="qsl-data-table">
              <thead>
                <tr>
                  <th>勾选</th>
                  <th>原件编号／对方呼号</th>
                  <th>关联我方卡片</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in manualLinks" :key="row.sourceReceivedId">
                  <td>
                    <input
                      v-model="checkedIds"
                      type="checkbox"
                      :value="row.sourceReceivedId"
                      :aria-label="`勾选来物 ${detail?.receivedInfo[row.sourceReceivedId]?.number || row.sourceReceivedId}`"
                      :disabled="disabled"
                    />
                  </td>
                  <td>
                    <p class="qsl-break-all">旧编号：{{ row.sourceReceivedId }}</p>
                    <p>
                      迁入编号：{{ detail?.receivedInfo[row.sourceReceivedId]?.number || '未确定' }}
                    </p>
                    <p>
                      {{ detail?.receivedInfo[row.sourceReceivedId]?.call || '呼号未记录' }} ·
                      {{
                        detail?.receivedInfo[row.sourceReceivedId]?.receivedDate || '收到日期未记录'
                      }}
                    </p>
                  </td>
                  <td>
                    <FormKit
                      type="select"
                      :label="`来物 ${detail?.receivedInfo[row.sourceReceivedId]?.number || row.sourceReceivedId} 的关联卡片`"
                      :model-value="selectionValue(row.sourceReceivedId)"
                      :options="[
                        { label: '待选择', value: '' },
                        { label: '明确不关联', value: '__none__' },
                        ...sortedCandidates(row.candidates).map((card) => ({
                          label: candidateLabel(card),
                          value: card.previewKey,
                        })),
                      ]"
                      :disabled="disabled"
                      :delay="0"
                      @update:model-value="chooseLink(row.sourceReceivedId, String($event))"
                    />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </VCard>

        <VCard title="确认迁移">
          <div class="qsl-space-y-3 qsl-text-sm">
            <VAlert
              type="error"
              :closable="false"
              title="开始后按固定计划执行"
              description="现存 QSO 和当前卡款图片将生成独立快照；后续改动不会回写已迁入卡面。开始后如中断，保留已完成项目并手动继续原计划。"
            />
            <FormKit
              v-model="confirmSnapshots"
              type="checkbox"
              label="我已核对，理解现存 QSO 与当前卡款图片将固化为独立卡片快照"
              :disabled="disabled"
              :delay="0"
            />
            <FormKit
              v-model="confirmIgnored"
              type="checkbox"
              :label="`我已核对，确认排除 ${count(preview.counts.ignoredCardRecords)} 条明确未制作的空白活动卡，保留已制作实体及耗用`"
              :disabled="disabled"
              :delay="0"
            />
            <ul
              v-if="requirements.length"
              class="qsl-list-disc qsl-space-y-1 qsl-pl-5 qsl-text-gray-600"
            >
              <li v-for="message in requirements" :key="message">{{ message }}</li>
            </ul>
            <VButton type="primary" :disabled="!canConfirm" @click="confirmMigration"
              >确认并开始迁移</VButton
            >
          </div>
        </VCard>
      </template>

      <MigrationSourceArchive
        v-if="detail?.job.state === 'COMPLETED' && !forbidden"
        :key="detail.job.id"
        :job-id="detail.job.id"
        @forbidden="actionError = errorText($event)"
      />

      <VCard v-if="overview && !forbidden" title="任务记录" :body-class="['!qsl-p-0']">
        <ListFilterBar
          ><template #actions
            ><VButton :disabled="loading || busy || reading" @click="refresh"
              >刷新</VButton
            ></template
          ></ListFilterBar
        >
        <VEmpty
          v-if="!overview.jobs.length"
          title="暂无迁移任务"
          message="填写旧服务器时区并读取旧数据后，在此恢复查看任务。"
        />
        <div v-else class="qsl-divide-y qsl-divide-gray-100">
          <div v-for="job in overview.jobs" :key="job.id" class="qsl-list-item qsl-space-y-2">
            <p class="qsl-break-all qsl-font-medium">{{ states[job.state] }} · {{ job.id }}</p>
            <p class="qsl-text-gray-600">
              {{ job.actor }} · {{ formatTime(job.createdAt) }} · {{ job.completed }} /
              {{ job.total }}
            </p>
            <p v-if="job.reason" class="qsl-break-all qsl-text-red-600">{{ job.reason }}</p>
            <VButton size="sm" :disabled="busy || reading" @click="openJob(job.id)">{{
              job.state === 'READY' ? '打开核对' : '查看任务'
            }}</VButton>
          </div>
        </div>
      </VCard>
    </div>
  </section>
</template>
