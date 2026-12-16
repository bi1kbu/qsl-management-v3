<script setup lang="ts">
import PageSelectionHeader from '../components/PageSelectionHeader.vue'
import TableSortHeader from '../components/TableSortHeader.vue'
import { useTableSort } from '../table-order'
import { Dialog, VAlert, VButton, VCard, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import {
  migrationApi,
  type MigrationCard,
  type MigrationConfirmation,
  type MigrationDesign,
  type MigrationDetail,
  type MigrationJob,
  type MigrationLinkChoice,
  type MigrationOverview,
  type MigrationReviewStep,
  type MigrationDraftValues,
} from '../migration-api'
import { captureMigrationTimeContext } from '../migration-time'
import {
  estimateMigrationWrite,
  migrationPhase,
  sampleMigrationWrite,
  type MigrationWriteSamples,
} from '../migration-progress'
import {
  selectedMigrationCards,
  chooseFirstMigrationCards,
  unresolvedMigrationLinks,
} from '../migration-selection'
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
const writeSamples = ref<MigrationWriteSamples>()
const progressNow = ref(performance.now())
const phase = computed(() => (detail.value ? migrationPhase(detail.value.job) : ''))
const showWriteCount = computed(
  () => detail.value && ['WRITE', 'VERIFY', 'AUDIT', 'COMPLETE'].includes(detail.value.job.stage),
)
const writeEstimate = computed(() => {
  const job = detail.value?.job
  if (!job || job.state !== 'RUNNING' || job.stage !== 'WRITE' || job.completed >= job.total)
    return ''
  const estimate = estimateMigrationWrite(writeSamples.value, progressNow.value)
  if (estimate.state === 'estimated')
    return `写入预计还需约 ${Math.max(1, Math.ceil(estimate.remainingMs / 60_000))} 分钟`
  if (estimate.state === 'stalled') return '暂未观察到新的写入进展，尚无法估计剩余时间。'
  return '正在估算写入剩余时间…'
})
const loading = ref(false)
const busy = ref(false)
const reading = ref(false)
const forbidden = ref(false)
const listError = ref('')
const actionError = ref('')
const uncertain = ref(false)
const conflictLocked = ref(false)
const serverTimeZone = ref('')
const serverTimeZoneOptions = computed(() => {
  const ids = overview.value?.timeZoneIds ?? []
  const preferred = ['Asia/Shanghai', 'UTC']
  return [
    ...preferred.filter((id) => ids.includes(id)),
    ...ids.filter((id) => !preferred.includes(id)),
  ].map((id) => ({
    value: id,
    label:
      id === 'Asia/Shanghai' ? '北京时间 · Asia/Shanghai' : id === 'UTC' ? '协调世界时 · UTC' : id,
  }))
})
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
const reviewSteps: MigrationReviewStep[] = ['SCOPE', 'TARGET', 'DESIGNS', 'LINKS', 'FINAL']
const steps = [
  '迁移说明',
  '准备与时区',
  '数据范围及缺项',
  '目标呼号',
  '卡款与库存',
  '来物关联',
  '最终核对',
  '进度与结果',
]
const stepIndex = ref(0)
const stepHeading = ref<HTMLElement>()
const savedSections = ref<Record<string, string>>({})
const savedMessage = ref('')
const completedSteps = computed(() => detail.value?.draft?.confirmedSteps ?? [])
const reviewStep = computed(() => reviewSteps[stepIndex.value - 2])
const currentInstructions = computed(
  () =>
    [
      [
        '请保留升级前的 Halo 整站备份和当时使用的 2.x 插件安装包。仅有旧插件 CSV 导出不能还原账号、附件及完整原数据。',
        '本入口支持在同一 Halo 站点从 2.3.35 或 2.3.36 迁移。请先停用旧插件，保持仅 v3 启用。请使用超级管理员账号，并确认 3.0 尚未建立业务记录。',
      ],
      [
        '选择旧生产服务器实际使用的时区。当前浏览器时区自动读取，用于旧浏览器录入及无法识别来源的眼球时间。',
        '这一步只预览待迁资料。更改时区后，请重新生成预览并核对。',
      ],
      [
        '先核对迁入数量、排除记录和历史缺项。明确未制作的空白线下活动卡不迁入；已制作的仍保留实物及耗用。',
        '除已核对的迁移补齐项外，缺少的历史资料保持为空。旧操作日志不迁移，预检错误须处理后重新预览。',
      ],
      [
        '核对目标主呼号。新实例归本任务执行账号所有，不自动授予其他账号共享权限。',
        '迁入的通联使用旧台站主呼号。旧台站未提供有效主呼号时，可人工核对后填写。',
      ],
      [
        '逐款核对用途、先后顺序和库存。三个用途可分别选择，也可全部关闭。',
        '可选盘点只填剩余空白卡数（含已预占部分），不是总量。保存后请核对库存。若调整了卡款排序，请再核对来物关联。',
      ],
      [
        '唯一原关联直接保留。多卡候选逐件勾选要保留的卡片，或明确不关联。快捷操作只处理已勾选且尚未决定的项。',
        '更改卡款顺序不会自动改绑已有选择；请核对现有关系后确认。这里只选择原数据中的候选，不按相同呼号猜测对应关系。',
      ],
      [
        '逐项核对本次最终汇总；如需更正，可点击前面的步骤返回。只有点击“确认并开始迁移”并再次确认，才会开始迁移。',
        '开始后使用固定计划，无法返回修改。页面关闭不停止执行；出错或 Halo 重启后需手动继续，已完成项目不会重复创建。',
      ],
      [
        '页面会自动更新迁移进度。若任务暂停，请查看原因，再打开原任务继续。',
        '显示“迁移完成”后即可办理日常业务。旧数据保留供核对。需要开放申请时，请在迁移后启用公开申请入口。',
      ],
    ][stepIndex.value] ?? [],
)
const { timeZone } = useTimeDisplay()
const preview = computed(() => detail.value?.preview)
const sourceQsoCallsign = computed(() => preview.value?.sourceQsoCallsign ?? null)
const confirmedQsoCallsign = computed(
  () => sourceQsoCallsign.value ?? (fillQsoCallsign.value ? qsoCallsign.value.trim() : null),
)
const missingManualQsoCallsign = computed(() => confirmedQsoCallsign.value === '')
const ready = computed(() => detail.value?.job.state === 'READY')
const disabled = computed(() => busy.value || reading.value || forbidden.value || uncertain.value)
function sectionValue(step: MigrationReviewStep) {
  if (step === 'SCOPE') return { confirmIgnored: confirmIgnored.value }
  if (step === 'TARGET')
    return { callsign: callsign.value, qsoCallsign: confirmedQsoCallsign.value }
  if (step === 'DESIGNS') return designs.value
  if (step === 'LINKS') return choices.value
  return { confirmSnapshots: confirmSnapshots.value }
}
function sectionDirty(step: MigrationReviewStep) {
  return JSON.stringify(sectionValue(step)) !== savedSections.value[step]
}
function rememberSection(step: MigrationReviewStep) {
  savedSections.value[step] = JSON.stringify(sectionValue(step))
}
const dirty = computed(() => ready.value && reviewSteps.some(sectionDirty))
useUnsavedForm(dirty, busy)
const manualLinks = computed(
  () => preview.value?.receivedLinks.filter((row) => row.candidates.length > 1) ?? [],
)
const unresolved = computed(() =>
  unresolvedMigrationLinks(preview.value?.receivedLinks ?? [], choices.value),
)
const fixedLinkCount = computed(
  () =>
    preview.value?.receivedLinks.filter((row) => selectedMigrationCards(row.initialChoice).length)
      .length ?? 0,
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
  if (missingManualQsoCallsign.value) messages.push('勾选补齐 QSO 后须填写明确的我方完整呼号。')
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
  if (!confirmSnapshots.value) messages.push('请确认迁入卡片使用当前通联和卡款图片。')
  if (!confirmIgnored.value) messages.push('请确认未制空白活动卡的排除结果。')
  if (reviewSteps.slice(0, 4).some((step) => !completedSteps.value.includes(step)))
    messages.push('请先完成前面步骤的保存与确认。')
  if (reviewSteps.slice(0, 4).some(sectionDirty))
    messages.push('前面步骤还有未保存修改，请返回该步骤确认。')
  return messages
})
const canConfirm = computed(
  () =>
    stepIndex.value === 6 &&
    ready.value &&
    !!preview.value &&
    !disabled.value &&
    requirements.value.length === 0,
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
function stockResult(row: MigrationDesign) {
  return detail.value?.reviewedStock?.[row.sourceId] ?? row.stock
}
function stockBasis(row: MigrationDesign) {
  const basis = stockResult(row)?.basis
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
    writeSamples.value = undefined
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

function acceptDetail(value: MigrationDetail, restore = false) {
  progressNow.value = performance.now()
  writeSamples.value = sampleMigrationWrite(writeSamples.value, value.job, progressNow.value)
  const initialize =
    restore ||
    detail.value?.job.id !== value.job.id ||
    !detail.value.preview ||
    (!dirty.value && detail.value.job.version !== value.job.version)
  const changedWithEdits =
    !initialize && dirty.value && detail.value?.job.version !== value.job.version
  detail.value = value
  if (restore || initialize || value.job.state !== 'READY') conflictLocked.value = false
  uncertain.value = conflictLocked.value
  if (['RUNNING', 'PAUSED', 'COMPLETED'].includes(value.job.state)) stepIndex.value = 7
  else if (value.job.state === 'PREVIEWING' || value.job.state === 'FAILED') stepIndex.value = 1
  if (changedWithEdits && value.job.state === 'READY') {
    conflictLocked.value = true
    uncertain.value = true
  }
  if (conflictLocked.value && value.job.state === 'READY') {
    actionError.value =
      '任务已在其他页面更新。当前输入暂时保留，请载入已保存草稿后重新核对，避免覆盖其他页面的修改。'
  }
  if (!initialize || !value.preview) return
  callsign.value = value.preview.sourceQsoCallsign ?? ''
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
  for (const step of reviewSteps) restoreSection(step, value.draft?.values ?? {})
  for (const step of reviewSteps) rememberSection(step)
  if (value.job.state === 'READY')
    stepIndex.value = 2 + Math.max(0, reviewSteps.indexOf(value.draft?.nextStep ?? 'SCOPE'))
  savedMessage.value = value.draft ? '已恢复上次保存的核对内容。' : ''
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
    if (!disposed && request === detailRequest) {
      writeSamples.value = undefined
      actionError.value = errorText(error)
    }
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
  writeSamples.value = undefined
  actionError.value = ''
  savedMessage.value = ''
  if (detail.value?.job.id !== id) detail.value = undefined
  await readDetail(id)
  if (detail.value?.job.id === id && ready.value && !uncertain.value) {
    await goToStep(2 + reviewSteps.indexOf(detail.value.draft?.nextStep ?? 'SCOPE'))
  }
}

async function perform(operation: () => Promise<MigrationJob>) {
  if (busy.value || forbidden.value) return
  busy.value = true
  writeSamples.value = undefined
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
    actionError.value = '请选择旧服务器实际使用的时区。'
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
  if (detail.value?.job.state === 'READY') {
    Dialog.warning({
      title: '重新生成预览并重新核对全部步骤？',
      description:
        '将创建新的预览；已保存草稿保留在原任务中，不自动带入新预览。本页尚未保存的输入会被放弃。',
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

function chooseLink(id: string, value: unknown) {
  if (!Array.isArray(value) || !value.every((item): item is string => typeof item === 'string'))
    return
  choices.value = { ...choices.value, [id]: { cardIds: value } }
}

function resetLinkChoice(id: string) {
  const next = { ...choices.value }
  delete next[id]
  choices.value = next
}

function selectionValue(id: string) {
  return selectedMigrationCards(choices.value[id])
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

function restoreSection(step: MigrationReviewStep, values: MigrationDraftValues) {
  if (step === 'SCOPE') confirmIgnored.value = values.confirmIgnored ?? false
  if (step === 'TARGET' && values.callsign != null) {
    callsign.value = values.callsign
    fillQsoCallsign.value = !sourceQsoCallsign.value && !!values.confirmedQsoStationCallsign
    qsoCallsign.value =
      sourceQsoCallsign.value ?? values.confirmedQsoStationCallsign ?? callsign.value
  }
  if (step === 'DESIGNS' && values.designs)
    designs.value = designs.value.map((row) => {
      const saved = values.designs?.[row.sourceId]
      return saved
        ? {
            sourceId: row.sourceId,
            usages: { ...saved.usages },
            order: String(saved.order),
            countedBlankCards:
              saved.countedBlankCards == null ? '' : String(saved.countedBlankCards),
          }
        : row
    })
  if (step === 'LINKS') choices.value = { ...values.receivedLinks }
  if (step === 'FINAL') confirmSnapshots.value = values.confirmSnapshots ?? false
}

function draftValues(step: MigrationReviewStep): MigrationDraftValues {
  if (step === 'SCOPE') return { confirmIgnored: confirmIgnored.value }
  if (step === 'TARGET')
    return {
      callsign: callsign.value.trim(),
      confirmedQsoStationCallsign: confirmedQsoCallsign.value,
    }
  if (step === 'LINKS') return { receivedLinks: { ...choices.value } }
  if (step === 'FINAL') return { confirmSnapshots: confirmSnapshots.value }
  return {
    designs: Object.fromEntries(
      designs.value.map((row) => {
        const order = parseOrder(row.order)
        if (order === null) throw new Error('请填写有效的卡款顺序')
        return [
          row.sourceId,
          {
            usages: { ...row.usages },
            order,
            countedBlankCards: row.countedBlankCards.trim()
              ? stockQuantity(row.countedBlankCards)
              : null,
          },
        ]
      }),
    ),
  }
}

const stepProblems = computed(() => {
  const step = reviewStep.value
  if (!ready.value || !preview.value || !step) return []
  if (step === 'SCOPE')
    return [
      ...(preview.value.issues.length ? ['请先处理预检问题并重新预览。'] : []),
      ...(!preview.value.counts.classificationComplete ? ['卡片分类尚未完成。'] : []),
      ...(!confirmIgnored.value ? ['请确认本页迁入与排除范围。'] : []),
    ]
  if (step === 'TARGET')
    return !callsign.value.trim() || missingManualQsoCallsign.value
      ? ['请填写需要确认的呼号。']
      : []
  if (step === 'DESIGNS')
    return designs.value.some(
      (row) =>
        parseOrder(row.order) === null ||
        (row.countedBlankCards.trim() && stockQuantity(row.countedBlankCards) === null),
    )
      ? ['请检查卡款顺序与剩余空白卡数，须填写有效整数。']
      : []
  if (step === 'LINKS')
    return unresolved.value.length ? [`还有 ${unresolved.value.length} 件来物待选择。`] : []
  return requirements.value
})

async function goToStep(index: number) {
  if (index === 1 && ready.value && preview.value)
    serverTimeZone.value = preview.value.serverTimeZone
  stepIndex.value = index
  actionError.value = ''
  await nextTick()
  stepHeading.value?.focus()
  stepHeading.value?.scrollIntoView({ block: 'start', behavior: 'smooth' })
}
function canOpenStep(index: number) {
  if (disabled.value) return false
  if (detail.value && ['RUNNING', 'PAUSED', 'COMPLETED'].includes(detail.value.job.state))
    return index === 7
  if (detail.value?.job.state === 'PREVIEWING') return index === 1
  if (index < 2) return true
  if (!ready.value || index > 6) return false
  const step = reviewSteps[index - 2]
  return completedSteps.value.includes(step) || step === (detail.value?.draft?.nextStep ?? 'SCOPE')
}

async function saveStep(step: MigrationReviewStep) {
  if (!detail.value || disabled.value || !ready.value) return false
  busy.value = true
  actionError.value = ''
  try {
    const result = await migrationApi.saveDraft(detail.value.job.id, {
      version: detail.value.job.version,
      step,
      values: draftValues(step),
    })
    if (disposed) return false
    detail.value = result
    restoreSection(step, result.draft?.values ?? {})
    rememberSection(step)
    if (step !== 'FINAL' && !result.draft?.confirmedSteps.includes('FINAL')) {
      confirmSnapshots.value = false
      rememberSection('FINAL')
    }
    savedMessage.value = '本步已保存。关闭页面后，可从任务记录继续核对。'
    return true
  } catch (error) {
    if (disposed) return false
    const failure = requestFailure(error)
    uncertain.value =
      failure.status === undefined || failure.status === 409 || failure.status >= 500
    const message = errorText(error)
    actionError.value = forbidden.value
      ? message
      : `${message} 本步未完成保存确认，输入已保留；请重新读取任务核对状态。`
    return false
  } finally {
    if (!disposed) busy.value = false
  }
}

async function nextStep() {
  if (disabled.value) return
  if (stepIndex.value === 0) {
    await goToStep(1)
    return
  }
  if (stepIndex.value === 1) {
    if (ready.value && serverTimeZone.value === preview.value?.serverTimeZone) await goToStep(2)
    else await startPreview()
    return
  }
  const step = reviewStep.value
  if (!step || step === 'FINAL' || stepProblems.value.length) return
  if (await saveStep(step)) {
    const next = detail.value?.draft?.nextStep ?? 'SCOPE'
    await goToStep(2 + reviewSteps.indexOf(next))
  }
}

function reloadSavedDraft() {
  if (!detail.value || (disabled.value && !uncertain.value)) return
  Dialog.warning({
    title: '载入已保存的核对草稿？',
    description: '本页尚未保存的输入将被替换，已成功保存的步骤与选择保持。',
    confirmText: '载入已保存草稿',
    cancelText: '保留当前输入',
    showCancel: true,
    onConfirm: async () => {
      if (!detail.value) return
      reading.value = true
      try {
        const result = await migrationApi.get(detail.value.job.id)
        if (!disposed) {
          acceptDetail(result, true)
          actionError.value = ''
        }
      } catch (error) {
        if (!disposed) actionError.value = errorText(error)
      } finally {
        if (!disposed) reading.value = false
      }
    },
  })
}

function confirmMigration() {
  if (!canConfirm.value || !detail.value) return
  const jobId = detail.value.job.id
  Dialog.warning({
    title: '确认将旧数据迁入 3.0？',
    description: `目标主呼号 ${callsign.value.trim()}，归本次操作账号所有。将按核对结果迁入资料并保留每张卡片的卡面。开始后无法修改计划，若暂停请打开原任务继续。`,
    confirmText: '确认并开始迁移',
    confirmType: 'primary',
    cancelText: '返回核对',
    showCancel: true,
    onConfirm: async () => {
      if (!canConfirm.value || !(await saveStep('FINAL')) || !detail.value?.draft) return
      const values = detail.value.draft.values
      const input: MigrationConfirmation = {
        version: detail.value.job.version,
        callsign: values.callsign ?? '',
        confirmedQsoStationCallsign: values.confirmedQsoStationCallsign ?? null,
        designs: values.designs ?? {},
        receivedLinks: values.receivedLinks ?? {},
        confirmSnapshots: values.confirmSnapshots === true,
      }
      await perform(() => migrationApi.confirm(jobId, input))
    },
  })
}

async function continueMigration() {
  const job = detail.value?.job
  if (!job || job.state !== 'PAUSED' || disabled.value) return
  await perform(() => migrationApi.continue(job.id, job.version))
}

async function refresh() {
  writeSamples.value = undefined
  actionError.value = ''
  await load()
  if (detail.value && !forbidden.value) await readDetail(detail.value.job.id)
  else if (!forbidden.value && !conflictLocked.value) uncertain.value = false
}

onMounted(() => {
  try {
    browserTimeZone.value = captureMigrationTimeContext().browserTimeZone
  } catch (error) {
    actionError.value = errorText(error)
  }
  void load()
  timer = setInterval(async () => {
    progressNow.value = performance.now()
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
const issuesOrder = useTableSort(() => preview.value?.issues ?? [], {
  kind: (issue) => issue.kind,
  source: (issue) => issue.sourceId ?? issue.sourcePosition,
  field: (issue) => issue.path,
})
const stockOrder = useTableSort(() => preview.value?.designRows ?? [], {
  design: (row) => row.cardVersion,
  total: (row) => stockResult(row)?.targetTotal,
  available: (row) => stockResult(row)?.availableCards,
})
const finalStockOrder = useTableSort(() => preview.value?.designRows ?? [], {
  design: (row) => row.cardVersion,
  total: (row) => stockResult(row)?.targetTotal,
  available: (row) => stockResult(row)?.availableCards,
})
const linkOrder = useTableSort(() => manualLinks.value, {
  source: (row) => row.sourceReceivedId,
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
          ><VButton :disabled="busy || reading" @click="refresh">重新读取任务</VButton
          ><VButton v-if="ready && uncertain" :disabled="busy || reading" @click="reloadSavedDraft"
            >载入已保存草稿</VButton
          ></template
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

      <template v-if="overview && !forbidden">
        <nav aria-label="迁移步骤">
          <ol class="qsl-grid qsl-grid-cols-2 qsl-gap-2 md:qsl-grid-cols-4 xl:qsl-grid-cols-8">
            <li v-for="(title, index) in steps" :key="title">
              <button
                type="button"
                class="qsl-flex qsl-w-full qsl-items-center qsl-gap-2 qsl-rounded qsl-border qsl-p-2 qsl-text-left qsl-text-sm disabled:qsl-cursor-default"
                :class="
                  index === stepIndex
                    ? 'qsl-border-green-500 qsl-bg-green-50 qsl-font-semibold qsl-text-green-800'
                    : 'qsl-border-gray-200 qsl-bg-white qsl-text-gray-600 disabled:qsl-text-gray-400'
                "
                :aria-current="index === stepIndex ? 'step' : undefined"
                :disabled="!canOpenStep(index)"
                @click="goToStep(index)"
              >
                <span aria-hidden="true" class="qsl-shrink-0">{{ index === 0 ? '·' : index }}</span
                >{{ title }}
              </button>
            </li>
          </ol>
        </nav>
        <h2
          ref="stepHeading"
          tabindex="-1"
          class="qsl-text-lg qsl-font-semibold focus:qsl-outline-none"
        >
          {{ stepIndex === 0 ? '开始迁移之前' : `第 ${stepIndex} 步 · ${steps[stepIndex]}` }}
        </h2>
        <VAlert
          v-if="stepIndex === 0"
          type="warning"
          :closable="false"
          title="3.0 移除收听卡支持"
          description="升级到 3.0 后，收听卡相关功能将无法使用。"
        />
        <VCard title="本步操作与注意事项">
          <ul class="qsl-list-disc qsl-space-y-2 qsl-pl-5 qsl-text-sm qsl-text-gray-600">
            <li v-for="instruction in currentInstructions" :key="instruction">{{ instruction }}</li>
          </ul>
        </VCard>
        <VCard v-if="stepIndex === 0" title="迁移执行前回退到 2.x">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>在任务记录中确认迁移尚未开始。若已提交最终确认且结果未知，先核对任务状态。</p>
            <p>
              停止站点写入后，在独立的 Halo 环境恢复升级前的整站备份。确认 2.x
              插件已启动、旧数据和附件可读，再切换站点访问入口。
            </p>
            <VButton size="sm" :route="{ name: 'QslManual', hash: '#128-迁移执行前回退到-2x' }"
              >查看回退步骤</VButton
            >
          </div>
        </VCard>
        <VCard v-if="stepIndex === 0" title="从 2.x 迁入 3.0">
          <div class="qsl-space-y-4 qsl-text-sm">
            <p>
              先完成备份和资料核对，再开始迁移。前面的核对步骤可以返回修改；点击下一步成功保存后，可关闭页面并在任务记录中继续。
            </p>
            <div class="qsl-overflow-x-auto">
              <table class="qsl-data-table">
                <thead>
                  <tr>
                    <th>主要变化</th>
                    <th>迁入后的处理</th>
                  </tr>
                </thead>
                <tbody>
                  <tr>
                    <td>呼号与业务归属</td>
                    <td>旧站业务进入一个新呼号实例，归本次迁移执行的超管账号所有。</td>
                  </tr>
                  <tr>
                    <td>卡片与库存</td>
                    <td>每种卡款拆成独立实物卡；只维护卡款总量，实际占用与申请预占分别核对。</td>
                  </tr>
                  <tr>
                    <td>历史卡面与寄送</td>
                    <td>
                      迁入卡片采用已核对的通联和卡款图片。只有确定的历史资料会迁入，缺项保留为空。
                    </td>
                  </tr>
                  <tr>
                    <td>已收卡片与申请</td>
                    <td>
                      来物编号转为 R-000001
                      格式并续号；拆卡后的多候选关联需要核对，旧申请仅在后台继续办理。
                    </td>
                  </tr>
                  <tr>
                    <td>旧数据与通知</td>
                    <td>
                      原数据冻结保留，日常使用新数据；旧日志不迁移，不补发旧通知。公开申请需手动启用。
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p class="qsl-text-gray-600">
              请先核实不确定的历史资料、卡片关联和实际库存，再确认迁移。
            </p>
          </div>
        </VCard>
        <p
          v-if="savedMessage && ready && stepIndex > 1"
          role="status"
          class="qsl-text-sm qsl-text-gray-600"
        >
          {{ savedMessage }}
        </p>
      </template>

      <VCard
        v-if="
          stepIndex === 1 &&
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
            type="select"
            label="旧服务器时区 *"
            placeholder="搜索或选择时区"
            :options="serverTimeZoneOptions"
            :searchable="true"
            :clearable="true"
            :auto-select="false"
            help="请选择旧站实际使用的时区；无时区的审核时间按此转换。不能由当前电脑的时区推定。"
            :disabled="disabled"
            :delay="0"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            当前浏览器时区：{{
              browserTimeZone || '无法读取'
            }}。眼球记录按来源规则使用此时区，开始预览时固定，不受页头显示时区影响。
          </p>
          <p v-if="ready && preview" class="qsl-text-sm qsl-text-gray-600">
            已有预览固定为：旧服务器 {{ preview.serverTimeZone }} · 浏览器
            {{ preview.browserTimeZone }}。保持该值可继续原任务；修改后下一步将生成新预览。
          </p>
          <VButton
            v-if="ready"
            :disabled="disabled || !serverTimeZone.trim() || !browserTimeZone"
            @click="startPreview"
            >重新读取旧数据</VButton
          >
        </div>
      </VCard>

      <VCard v-if="detail && (stepIndex === 7 || stepIndex === 1)" title="当前迁移任务">
        <div class="qsl-space-y-3 qsl-text-sm">
          <p class="qsl-break-all qsl-font-medium">
            {{ states[detail.job.state] }} · {{ detail.job.id }}
          </p>
          <p>执行账号：{{ detail.job.actor }} · 创建：{{ formatTime(detail.job.createdAt) }}</p>
          <p v-if="ready" class="qsl-text-gray-600">
            仅本任务执行账号可确认迁移；目标实例将归该账号所有。
          </p>
          <div role="status" class="qsl-space-y-2">
            <p>当前阶段：{{ phase }}</p>
            <p v-if="showWriteCount">
              已写入 {{ detail.job.completed }} / {{ detail.job.total }} 项
            </p>
            <p v-if="writeEstimate">{{ writeEstimate }}</p>
          </div>
          <p v-if="writeEstimate" class="qsl-text-gray-600">
            预计时间仅覆盖写入阶段，按本页最近进度动态更新；写入结束后仍须完成核验。
          </p>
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
        <VCard v-if="stepIndex === 2" title="迁入范围与缺项核对">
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
                    <TableSortHeader
                      label="来源类型"
                      :direction="issuesOrder.direction('kind')"
                      @sort="issuesOrder.sort('kind', $event)"
                    />
                    <TableSortHeader
                      label="原记录"
                      :direction="issuesOrder.direction('source')"
                      @sort="issuesOrder.sort('source', $event)"
                    />
                    <TableSortHeader
                      label="字段"
                      :direction="issuesOrder.direction('field')"
                      @sort="issuesOrder.sort('field', $event)"
                    />
                    <th>问题</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(issue, index) in issuesOrder.rows.value" :key="index">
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
            <p v-else>预览通过。开始迁移前会再次核对附件、库存和记录之间的关联。</p>
            <FormKit
              v-model="confirmIgnored"
              type="checkbox"
              :label="`我已核对，确认排除 ${count(preview.counts.ignoredCardRecords)} 条明确未制作的空白活动卡，保留已制作实体及耗用`"
              :disabled="disabled"
              :delay="0"
            />
          </div>
        </VCard>

        <VCard v-if="stepIndex === 3" title="目标实例与我方呼号">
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
            <p v-if="sourceQsoCallsign" class="qsl-text-sm qsl-text-gray-600">
              迁入通联的我方呼号将使用旧台站主呼号 <strong>{{ sourceQsoCallsign }}</strong
              >。
            </p>
            <FormKit
              v-else
              v-model="fillQsoCallsign"
              type="checkbox"
              label="人工补齐迁入通联的我方呼号"
              help="旧台站缺少可用主呼号。能核实我方呼号时再勾选。"
              :disabled="disabled"
              :delay="0"
            />
            <FormKit
              v-if="!sourceQsoCallsign && fillQsoCallsign"
              v-model="qsoCallsign"
              type="text"
              label="用于补齐的我方完整呼号 *"
              :disabled="disabled"
              :delay="0"
            />
          </div>
        </VCard>

        <VCard v-if="stepIndex === 4" title="卡款用途、顺序与库存">
          <div class="qsl-space-y-3 qsl-text-sm">
            <p>
              请逐项核对卡款用途。已为申请预留的卡片需要保留相应用途。序号越小越靠前，可在下一步按此顺序快速选择要关联的卡片。
            </p>
            <p>
              盘点时，请填写剩余空白卡数量，含已为申请预留的部分。点击下一步保存后，可在最终核对页查看重新计算的库存。
            </p>
            <div class="qsl-overflow-x-auto">
              <table class="qsl-data-table">
                <thead>
                  <tr>
                    <TableSortHeader
                      label="卡款"
                      :direction="stockOrder.direction('design')"
                      @sort="stockOrder.sort('design', $event)"
                    />
                    <th>旧基数</th>
                    <th>实体占量</th>
                    <th>申请预占</th>
                    <TableSortHeader
                      label="迁入总量"
                      :direction="stockOrder.direction('total')"
                      @sort="stockOrder.sort('total', $event)"
                    />
                    <TableSortHeader
                      label="可用"
                      :direction="stockOrder.direction('available')"
                      @sort="stockOrder.sort('available', $event)"
                    />
                    <th>依据</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in stockOrder.rows.value" :key="row.sourceId">
                    <td>{{ row.cardVersion }}</td>
                    <td>{{ count(row.sourceBase) }}</td>
                    <td>{{ count(row.occupiedCards) }}</td>
                    <td>{{ count(row.reservedCards) }}</td>
                    <td>{{ count(stockResult(row)?.targetTotal) }}</td>
                    <td>{{ count(stockResult(row)?.availableCards) }}</td>
                    <td>
                      {{ stockBasis(row) }}
                      <p v-if="stockResult(row)?.problem" class="qsl-text-red-600">
                        {{ stockResult(row)?.problem }}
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
                  help="留空沿用预览数量。若已经没有空白卡，请填写 0。"
                  :disabled="disabled"
                  :delay="0"
                />
              </div>
            </div>
          </div>
        </VCard>

        <VCard v-if="stepIndex === 5" title="来物与我方卡片关联核对" :body-class="['!qsl-p-0']">
          <div class="qsl-space-y-3 qsl-p-4 qsl-text-sm">
            <p>
              已保持 {{ fixedLinkCount }} 件唯一原关联；{{
                manualLinks.length
              }}
              件有多个实体候选，可勾选多张卡或明确不关联。当前待选 {{ unresolved.length }} 件。
            </p>
            <p>
              候选只来自原件实际关联；旧卡日期时间按原文展示，不受页头时区切换影响。快捷操作只处理当前勾选且尚未决定的项，不覆盖手选；最靠前仍有多个候选时保留待选。
            </p>
          </div>
          <ListFilterBar v-if="manualLinks.length">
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
                  <PageSelectionHeader
                    :ids="manualLinks.map((row) => row.sourceReceivedId)"
                    :selected="checkedIds"
                    :disabled="disabled"
                    @change="toggleAll"
                  />
                  <TableSortHeader
                    label="原件编号／对方呼号"
                    :direction="linkOrder.direction('source')"
                    @sort="linkOrder.sort('source', $event)"
                  />
                  <th>关联我方卡片</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in linkOrder.rows.value" :key="row.sourceReceivedId">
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
                      type="checkbox"
                      :label="`来物 ${detail?.receivedInfo[row.sourceReceivedId]?.number || row.sourceReceivedId} 的关联卡片`"
                      :model-value="selectionValue(row.sourceReceivedId)"
                      :options="
                        sortedCandidates(row.candidates).map((card) => ({
                          label: candidateLabel(card),
                          value: card.previewKey,
                        }))
                      "
                      :disabled="disabled"
                      :delay="0"
                      @update:model-value="chooseLink(row.sourceReceivedId, $event)"
                    />
                    <p class="qsl-text-xs qsl-text-gray-500">
                      {{
                        choices[row.sourceReceivedId] === undefined
                          ? '待选择'
                          : selectionValue(row.sourceReceivedId).length
                            ? `已选 ${selectionValue(row.sourceReceivedId).length} 张`
                            : '已明确不关联'
                      }}
                    </p>
                    <div class="qsl-mt-2 qsl-flex qsl-gap-2">
                      <VButton :disabled="disabled" @click="chooseLink(row.sourceReceivedId, [])"
                        >明确不关联</VButton
                      >
                      <VButton :disabled="disabled" @click="resetLinkChoice(row.sourceReceivedId)"
                        >恢复待选</VButton
                      >
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </VCard>

        <VCard v-if="stepIndex === 6" title="最终迁移汇总">
          <div class="qsl-space-y-3 qsl-text-sm">
            <dl class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2">
              <div>
                <dt class="qsl-text-gray-500">目标呼号／所有者</dt>
                <dd class="qsl-font-medium">{{ callsign }} · {{ detail?.job.actor }}</dd>
              </div>
              <div>
                <dt class="qsl-text-gray-500">迁入通联的我方呼号</dt>
                <dd>{{ confirmedQsoCallsign || '未能核实，保留为空' }}</dd>
              </div>
              <div>
                <dt class="qsl-text-gray-500">固定转换时区</dt>
                <dd>旧服务器 {{ preview.serverTimeZone }}；浏览器 {{ preview.browserTimeZone }}</dd>
              </div>
              <div>
                <dt class="qsl-text-gray-500">迁入范围</dt>
                <dd>
                  {{ preview.counts.sourceQsoRecords }} 条 QSO ·
                  {{ count(preview.counts.physicalCards) }} 张实物卡 · 排除
                  {{ count(preview.counts.ignoredCardRecords) }} 条未制空白卡
                </dd>
              </div>
              <div>
                <dt class="qsl-text-gray-500">来物关联</dt>
                <dd>
                  保留 {{ fixedLinkCount }} 件唯一关联；{{ manualLinks.length }} 件多候选已核对；{{
                    unresolved.length
                  }}
                  件待选
                </dd>
              </div>
            </dl>
            <div class="qsl-overflow-x-auto">
              <table class="qsl-data-table">
                <thead>
                  <tr>
                    <TableSortHeader
                      label="卡款"
                      :direction="finalStockOrder.direction('design')"
                      @sort="finalStockOrder.sort('design', $event)"
                    />
                    <th>可用类型</th>
                    <th>顺序</th>
                    <TableSortHeader
                      label="总量"
                      :direction="finalStockOrder.direction('total')"
                      @sort="finalStockOrder.sort('total', $event)"
                    />
                    <th>占用／预占</th>
                    <TableSortHeader
                      label="可用"
                      :direction="finalStockOrder.direction('available')"
                      @sort="finalStockOrder.sort('available', $event)"
                    />
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in finalStockOrder.rows.value" :key="row.sourceId">
                    <td>{{ row.cardVersion }}</td>
                    <td>
                      {{
                        cardUsageOptions
                          .filter(
                            (usage) =>
                              detail?.draft?.values.designs?.[row.sourceId]?.usages[usage.key],
                          )
                          .map((usage) => usage.label)
                          .join('、') || '全部关闭'
                      }}
                    </td>
                    <td>{{ detail?.draft?.values.designs?.[row.sourceId]?.order }}</td>
                    <td>{{ count(stockResult(row)?.targetTotal) }}</td>
                    <td>{{ count(row.occupiedCards) }} / {{ count(row.reservedCards) }}</td>
                    <td>{{ count(stockResult(row)?.availableCards) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <VAlert
              type="error"
              :closable="false"
              title="开始后按固定计划执行"
              description="迁入卡片采用当前的通联和卡款图片，迁入后保持原卡面。若中断，可从原任务继续，已完成的项目会保留。"
            />
            <FormKit
              v-model="confirmSnapshots"
              type="checkbox"
              label="我已核对，确认迁入卡片使用当前通联和卡款图片"
              :disabled="disabled"
              :delay="0"
            />
            <ul
              v-if="requirements.length"
              class="qsl-list-disc qsl-space-y-1 qsl-pl-5 qsl-text-gray-600"
            >
              <li v-for="message in requirements" :key="message">{{ message }}</li>
            </ul>
          </div>
        </VCard>
      </template>

      <VCard v-if="overview && !forbidden && stepIndex < 7">
        <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-4">
          <VButton
            v-if="stepIndex > 0"
            :disabled="disabled || detail?.job.state === 'PREVIEWING'"
            @click="goToStep(stepIndex - 1)"
            >上一步</VButton
          >
          <span v-else class="qsl-text-sm qsl-text-gray-600">请先阅读说明，再核对来源资料。</span>
          <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
            <p
              v-if="stepProblems.length && stepIndex > 1 && stepIndex < 6"
              role="status"
              class="qsl-text-sm qsl-text-gray-600"
            >
              {{ stepProblems[0] }}
            </p>
            <VButton
              v-if="stepIndex === 6"
              type="primary"
              :disabled="!canConfirm"
              :loading="busy"
              @click="confirmMigration"
              >确认并开始迁移</VButton
            >
            <VButton
              v-else-if="stepIndex < 2 || ready"
              type="primary"
              :loading="busy"
              :disabled="
                disabled ||
                (stepIndex === 0 &&
                  (activeJob || overview.jobs.some((job) => job.state === 'COMPLETED'))) ||
                (stepIndex === 1 && (!serverTimeZone.trim() || !browserTimeZone || activeJob)) ||
                stepProblems.length > 0
              "
              @click="nextStep"
              >{{ stepIndex === 0 ? '已了解，开始核对' : '确认并下一步' }}</VButton
            >
          </div>
        </div>
        <p v-if="ready && dirty" class="qsl-mt-3 qsl-text-sm qsl-text-gray-500">
          有尚未保存的修改，确认下一步后保存。返回查看不会清除当前输入。
        </p>
      </VCard>

      <MigrationSourceArchive
        v-if="stepIndex === 7 && detail?.job.state === 'COMPLETED' && !forbidden"
        :key="detail.job.id"
        :job-id="detail.job.id"
        @forbidden="actionError = errorText($event)"
      />

      <VCard
        v-if="overview && !forbidden && (stepIndex === 0 || stepIndex === 7)"
        title="任务记录"
        :body-class="['!qsl-p-0']"
      >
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
          message="选择旧服务器时区并读取旧数据后，在此恢复查看任务。"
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
              job.state === 'READY' ? '继续核对' : '查看任务'
            }}</VButton>
          </div>
        </div>
      </VCard>
    </div>
  </section>
</template>
