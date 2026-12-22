<script setup lang="ts">
import PostalAddressFields from '../components/PostalAddressFields.vue'
import { postalAddressText } from '../postal-address'
import TableSortHeader from '../components/TableSortHeader.vue'
import { useTableSort } from '../table-order'
import { Dialog, Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  applicationApi,
  applicationDecisionActor,
  applicationKinds,
  applicationRoutes,
  applicationStates,
  buildConfirmation,
  buildPresentation,
  correctionDeadline,
  correctionPageUrl,
  notificationFailure,
  notificationStates,
  notificationStatuses,
  stationNotificationStates,
  stationNotificationFailure,
  subscriptionStates,
  type ApplicationBuild,
  type ApplicationDelivery,
  type ApplicationDetail,
  type ApplicationRoute,
} from '../application-api'
import { bureauApi, type BureauPage } from '../bureau-api'
import { cardUsageLabel } from '../card-design-usages'
import ImagePreview from '../components/ImagePreview.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { requestFailure } from '../request-failure'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const { timeZone } = useTimeDisplay()
const id = computed(() => String(route.params.applicationId || ''))
const detailRequest = useScopedRequest<ApplicationDetail>()
const buildRequest = useScopedRequest<ApplicationBuild>()
const detail = detailRequest.data
const build = buildRequest.data
const summary = computed(() => detail.value?.summary)
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    (props.instance.blocked && props.instance.permissions.readAudit),
)
const canWrite = computed(() => props.instance.permissions.p03Operate && !props.instance.blocked)
const busy = ref(false)
const error = ref('')
type FormMode = '' | 'reject' | 'correction' | 'staff' | 'end'
const mode = ref<FormMode>('')
const reason = ref('')
const instructions = ref('')
const deadline = ref('')
const explanation = ref('')
const itemNumber = ref<number>()
const requestId = ref('')
const deliveryRoute = ref<ApplicationRoute>('DIRECT')
const contact = ref({
  recipient: '',
  addressLine1: '',
  addressLine2: '',
  country: '',
  postalCode: '',
  phone: '',
})
const bureauId = ref('')
const proposed = ref({
  name: '',
  country: '',
  recipient: '',
  addressLine1: '',
  addressLine2: '',
  postalCode: '',
  phone: '',
  email: '',
  instructions: '',
})
const bureauQuery = ref('')
const bureauApplied = ref('')
const bureauPage = ref(1)
const bureaus = useScopedRequest<BureauPage>()
const initialForm = ref('')
const formSnapshot = () =>
  JSON.stringify({
    reason: reason.value,
    instructions: instructions.value,
    deadline: deadline.value,
    explanation: explanation.value,
    route: deliveryRoute.value,
    contact: contact.value,
    bureauId: bureauId.value,
    proposed: proposed.value,
  })
const dirty = computed(() => !!mode.value && formSnapshot() !== initialForm.value)
useUnsavedForm(dirty, busy)
const latestCorrection = computed(() => detail.value?.corrections.at(-1))
const pending = computed(() => summary.value?.preparationPending || summary.value?.auditPending)
const buildDisplay = computed(() => (build.value ? buildPresentation(build.value) : undefined))
const started = computed(() => buildDisplay.value?.started || false)
const reviewBeforeStart = computed(
  () => summary.value?.state !== 'APPROVED' || (build.value !== undefined && !started.value),
)
const mayReview = computed(
  () =>
    canWrite.value &&
    !pending.value &&
    !started.value &&
    reviewBeforeStart.value &&
    ['PENDING', 'APPROVED'].includes(summary.value?.state || ''),
)
const mayReject = computed(
  () =>
    canWrite.value &&
    !pending.value &&
    !started.value &&
    reviewBeforeStart.value &&
    ['PENDING', 'WAITING_CORRECTION', 'APPROVED'].includes(summary.value?.state || ''),
)
const formTitle = computed(
  () =>
    ({
      reject: '拒绝申请',
      correction: '要求申请人补正',
      staff: '代录本轮补正',
      end: `结束第 ${itemNumber.value} 项办理`,
      '': '',
    })[mode.value],
)
const deliveries = computed(() =>
  detail.value
    ? [
        { title: '当前有效寄送资料', value: detail.value.delivery },
        { title: '首次提交的寄送资料', value: detail.value.originalDelivery },
      ]
    : [],
)
let active = true
let revision = 0
let timer: ReturnType<typeof setTimeout> | undefined
const instant = (value: string | null) =>
  value ? displayTimeText(displayInstant(value, timeZone.value)) : '未记录'
const actorName = (value: string | null) =>
  value === 'system:qsl-applications' ? '系统自动处理' : value || '未记录'
function stopPolling() {
  if (timer) clearTimeout(timer)
  timer = undefined
}

async function loadBuild() {
  stopPolling()
  if (!canWrite.value || !id.value) {
    buildRequest.clear()
    return
  }
  const epoch = revision
  const scope = props.instance.callsignId
  const applicationId = id.value
  const value = await buildRequest.run(() => applicationApi.build(scope, applicationId))
  if (!active || epoch !== revision || !value) return
  if (value.application.state !== detail.value?.summary.state)
    await detailRequest.run(() => applicationApi.get(scope, applicationId))
  if (!active || epoch !== revision) return
  if (value.state === 'RUNNING' && !busy.value) timer = setTimeout(() => void loadBuild(), 3000)
}
async function load() {
  stopPolling()
  if (!canRead.value || !id.value) {
    detailRequest.clear()
    buildRequest.clear()
    return
  }
  const epoch = revision
  const scope = props.instance.callsignId
  const applicationId = id.value
  const value = await detailRequest.run(() => applicationApi.get(scope, applicationId))
  if (!active || epoch !== revision) return
  if (value && canWrite.value && ['APPROVED', 'COMPLETED'].includes(value.summary.state))
    await loadBuild()
  else buildRequest.clear()
}
watch(
  [() => props.instance.callsignId, id, canRead, canWrite],
  () => {
    revision++
    stopPolling()
    detailRequest.clear()
    buildRequest.clear()
    bureaus.clear()
    mode.value = ''
    error.value = ''
    busy.value = false
    void load()
  },
  { immediate: true },
)
watch([detailRequest.failure, buildRequest.failure, bureaus.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
onUnmounted(() => {
  active = false
  revision++
  stopPolling()
})

async function mutate(action: () => Promise<unknown>, success: string, expected = revision) {
  if (!active || expected !== revision || busy.value || !canWrite.value) return
  const epoch = revision
  busy.value = true
  error.value = ''
  stopPolling()
  try {
    await action()
    if (!active || epoch !== revision) return
    mode.value = ''
    Toast.success(success)
    await load()
  } catch (cause) {
    if (!active || epoch !== revision) return
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (active && epoch === revision) {
      busy.value = false
      if (build.value?.state === 'RUNNING') timer = setTimeout(() => void loadBuild(), 3000)
    }
  }
}

async function copyCorrectionLink() {
  const current = summary.value
  const round = latestCorrection.value
  if (
    !current ||
    !round ||
    !detail.value?.publicAccessAvailable ||
    current.state !== 'WAITING_CORRECTION' ||
    busy.value ||
    !canWrite.value
  )
    return
  const epoch = revision
  busy.value = true
  error.value = ''
  try {
    const link = await applicationApi.correctionLink(props.instance.callsignId, current.id)
    if (!active || epoch !== revision || latestCorrection.value?.id !== round.id) return
    try {
      await navigator.clipboard.writeText(correctionPageUrl(window.location.origin, link))
    } catch {
      if (active && epoch === revision)
        Toast.warning('浏览器未允许复制，请允许剪贴板访问后重新复制。')
      return
    }
    if (active && epoch === revision) Toast.success('本轮补正链接已复制。')
  } catch (cause) {
    if (!active || epoch !== revision) return
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    if (active && epoch === revision) busy.value = false
  }
}

function openForm(next: FormMode, number?: number) {
  if (!detail.value || busy.value || mode.value) return
  mode.value = next
  itemNumber.value = number
  reason.value = ''
  instructions.value = ''
  deadline.value = ''
  explanation.value = ''
  requestId.value = crypto.randomUUID()
  const delivery = detail.value.delivery
  deliveryRoute.value = delivery.route
  contact.value = {
    recipient: delivery.contact?.recipient || '',
    addressLine1: delivery.contact?.addressLine1 || '',
    addressLine2: delivery.contact?.addressLine2 || '',
    country: delivery.contact?.country || '',
    postalCode: delivery.contact?.postalCode || '',
    phone: delivery.contact?.phone || '',
  }
  bureauId.value = delivery.bureauId || ''
  const candidate = delivery.proposedBureau
  proposed.value = {
    name: candidate?.name || '',
    country: candidate?.country || '',
    recipient: candidate?.recipient || '',
    addressLine1: candidate?.addressLine1 || '',
    addressLine2: candidate?.addressLine2 || '',
    postalCode: candidate?.postalCode || '',
    phone: candidate?.phone || '',
    email: candidate?.email || '',
    instructions: candidate?.instructions || '',
  }
  bureaus.clear()
  initialForm.value = formSnapshot()
  error.value = ''
}
function cancelForm() {
  if (busy.value) return
  if (!dirty.value) {
    mode.value = ''
    return
  }
  const epoch = revision
  Dialog.warning({
    title: '放弃尚未保存的输入？',
    description: '本次输入尚未保存。',
    confirmText: '放弃输入',
    cancelText: '继续填写',
    showCancel: true,
    onConfirm: () => {
      if (active && epoch === revision) mode.value = ''
    },
  })
}
function deliveryInput(): ApplicationDelivery {
  const optional = (value: string) => value.trim() || null
  if (deliveryRoute.value === 'DIRECT')
    return {
      route: 'DIRECT',
      contact: {
        recipient: contact.value.recipient.trim(),
        addressLine1: optional(contact.value.addressLine1),
        addressLine2: contact.value.addressLine2.trim(),
        country: optional(contact.value.country),
        postalCode: optional(contact.value.postalCode),
        phone: optional(contact.value.phone),
      },
      bureauId: null,
      proposedBureau: null,
    }
  if (deliveryRoute.value === 'BUREAU')
    return { route: 'BUREAU', contact: null, bureauId: bureauId.value, proposedBureau: null }
  return {
    route: 'PROPOSED_BUREAU',
    contact: null,
    bureauId: null,
    proposedBureau: {
      name: proposed.value.name.trim(),
      country: proposed.value.country.trim(),
      recipient: proposed.value.recipient.trim(),
      addressLine1: optional(proposed.value.addressLine1),
      addressLine2: proposed.value.addressLine2.trim(),
      postalCode: optional(proposed.value.postalCode),
      phone: optional(proposed.value.phone),
      email: optional(proposed.value.email),
      instructions: optional(proposed.value.instructions),
    },
  }
}
function submitForm() {
  if (!summary.value || busy.value) return
  const current = summary.value
  const scope = props.instance.callsignId
  const epoch = revision
  if (mode.value === 'reject') {
    const input = { version: current.version, reason: reason.value.trim() }
    Dialog.warning({
      title: '拒绝这份申请？',
      description: `申请人将看到：${input.reason}`,
      confirmText: '确认拒绝',
      confirmType: 'danger',
      cancelText: '返回修改',
      showCancel: true,
      onConfirm: () =>
        mutate(() => applicationApi.reject(scope, current.id, input), '拒绝决定已保存。', epoch),
    })
  } else if (mode.value === 'correction') {
    try {
      const input = {
        requestId: requestId.value,
        version: current.version,
        instructions: instructions.value.trim(),
        deadline: correctionDeadline(deadline.value),
      }
      void mutate(
        () => applicationApi.requestCorrection(scope, current.id, input),
        '补正要求已保存，请核对本轮截止时间。',
      )
    } catch (cause) {
      error.value = cause instanceof Error ? cause.message : '截止时间无效。'
    }
  } else if (mode.value === 'staff' && latestCorrection.value) {
    const input = {
      correctionId: latestCorrection.value.id,
      version: current.version,
      content: {
        requestId: requestId.value,
        delivery: deliveryInput(),
        explanation: explanation.value.trim() || null,
      },
    }
    void mutate(
      () => applicationApi.submitCorrection(scope, current.id, input),
      '补正资料已保存，请核对申请当前状态。',
    )
  } else if (mode.value === 'end' && itemNumber.value !== undefined && build.value) {
    const input = {
      version: build.value.application.version,
      number: itemNumber.value,
      reason: reason.value.trim(),
    }
    Dialog.warning({
      title: `结束第 ${input.number} 项办理？`,
      description: `此项不再创建卡片。申请人将看到：${input.reason}`,
      confirmText: '确认结束此项',
      confirmType: 'danger',
      cancelText: '返回修改',
      showCancel: true,
      onConfirm: () =>
        mutate(
          () => applicationApi.endItem(scope, current.id, input),
          '该项办理结果已保存。',
          epoch,
        ),
    })
  }
}
function approve() {
  if (!summary.value || !mayReview.value) return
  const current = summary.value
  const scope = props.instance.callsignId
  const epoch = revision
  Dialog.warning({
    title: '批准这份申请？',
    description: `请确认 ${current.call} 的申请资料及寄送方式。批准后须再核对逐卡计划并确认建卡。`,
    confirmText: '确认批准',
    confirmType: 'primary',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      mutate(
        () => applicationApi.approve(scope, current.id, current.version),
        '审核决定已保存。',
        epoch,
      ),
  })
}
function confirmBuild() {
  if (
    !build.value ||
    !canWrite.value ||
    busy.value ||
    build.value.state === 'RUNNING' ||
    buildDisplay.value?.completed
  )
    return
  const current = build.value
  const scope = props.instance.callsignId
  const input = buildConfirmation(current)
  const epoch = revision
  Dialog.warning({
    title: started.value ? '确认继续逐卡办理？' : '确认开始逐卡建卡？',
    description: `请核对当前卡款与逐卡计划。${current.reservationPlan ? `当前预占 ${current.reservationPlan.reservedCards} 张，确认后待建 ${current.reservationPlan.plannedCards} 张并释放差额。` : ''}${current.runner ? `继续使用原执行账号 ${current.runner}。` : '本次确认账号将作为原执行人。'}已保存卡片保持原结果。`,
    confirmText: started.value ? '确认继续办理' : '确认开始建卡',
    confirmType: 'primary',
    cancelText: '返回核对',
    showCancel: true,
    onConfirm: () =>
      mutate(
        () => applicationApi.confirmBuild(scope, current.application.id, input),
        '已提交办理，请查看逐卡结果。',
        epoch,
      ),
  })
}
function loadBureaus() {
  return bureaus.run(() =>
    bureauApi.list({
      query: bureauApplied.value,
      enabled: true,
      deleted: false,
      page: bureauPage.value,
      size: 20,
    }),
  )
}
function searchBureaus() {
  bureauApplied.value = bureauQuery.value.trim()
  bureauPage.value = 1
  void loadBureaus()
}
function deliveryLines(value: ApplicationDelivery): string[] {
  if (value.route === 'BUREAU') return [`正式卡片局编号：${value.bureauId || '未记录'}`]
  const data = value.route === 'DIRECT' ? value.contact : value.proposedBureau
  if (!data) return ['资料未记录']
  return [
    value.proposedBureau?.name,
    data.recipient,
    data.country,
    data.addressLine1,
    data.addressLine2,
    data.postalCode ? `邮编：${data.postalCode}` : '',
    data.phone ? `电话：${data.phone}` : '',
    value.proposedBureau?.email ? `卡片局邮箱：${value.proposedBureau.email}` : '',
    value.proposedBureau?.instructions,
  ].filter((line): line is string => !!line)
}

function plannedDesignName(designId: string): string {
  return (
    detail.value?.selections.find((selection) => selection.designId === designId)?.designName ||
    designId
  )
}
const selectionOrder = useTableSort(() => detail.value?.selections ?? [], {
  design: (selection) => selection.designName,
  call: (selection) => selection.qso?.call,
  time: (selection) =>
    selection.qso?.qsoDate ? selection.qso.qsoDate + 'T' + (selection.qso.timeOn ?? '') : null,
})
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-flex qsl-flex-wrap qsl-justify-between qsl-gap-3">
      <h2 class="qsl-text-lg qsl-font-semibold">申请审核与办理</h2>
      <div class="qsl-flex qsl-gap-2">
        <VButton
          :disabled="busy"
          :route="{
            name:
              route.name === 'QslEyeballApplicationDetail'
                ? 'QslEyeballApplications'
                : 'QslApplications',
            query: { callsignId: instance.callsignId },
          }"
          >返回申请列表</VButton
        ><VButton :disabled="busy" @click="load">重新读取核对</VButton>
      </div>
    </div>
    <VAlert v-if="!canRead" type="warning" :closable="false" title="无权查看申请" />
    <RequestState
      :loading="detailRequest.loading.value"
      :failure="detailRequest.failure.value"
      @retry="load"
    />
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="请核对操作结果"
      :description="error"
      role="alert"
    />
    <template v-if="detail && summary">
      <VCard :title="`${summary.call} · ${applicationKinds[summary.kind]}`">
        <div class="qsl-space-y-2 qsl-text-sm">
          <p>
            状态：<strong>{{ applicationStates[summary.state] }}</strong> · 我方呼号：{{
              summary.stationCallsign
            }}
          </p>
          <p v-if="detail.callSubject">已确认呼号主体：{{ detail.callSubject }}</p>
          <p>提交时间：{{ instant(summary.submittedAt) }}</p>
          <p>
            {{ detail.publicAccessAvailable ? '通知邮箱（首次提交后固定）' : '原申请邮箱' }}：{{
              detail.email || '未填写'
            }}
          </p>
          <p v-if="!detail.publicAccessAvailable">
            此申请仅在后台办理，补正请由工作人员沟通后代录。
          </p>
          <p v-if="detail.message" class="qsl-whitespace-pre-wrap">
            申请留言：{{ detail.message }}
          </p>
          <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">申请编号：{{ summary.id }}</p>
        </div>
        <VAlert
          v-if="instance.blocked"
          class="qsl-mt-3"
          type="warning"
          :closable="false"
          title="当前实例已封锁，请先处理实例状态。"
        />
        <VAlert
          v-if="pending"
          class="qsl-mt-3"
          type="warning"
          :closable="false"
          title="受理或审计仍有待办"
          description="先继续已保存的操作，再核对当前申请状态。"
        >
          <template #actions
            ><VButton
              v-if="canWrite"
              :disabled="busy || !!mode"
              @click="
                mutate(
                  () => applicationApi.resumeSubmission(instance.callsignId, summary!.id),
                  '已继续处理，请核对当前状态。',
                )
              "
              >继续受理 / 补记审计</VButton
            ></template
          >
        </VAlert>
        <div v-if="canWrite" class="qsl-mt-4 qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-if="mayReview && summary.state === 'PENDING'"
            type="primary"
            :disabled="busy || !!mode"
            @click="approve"
            >批准申请</VButton
          >
          <VButton v-if="mayReview" :disabled="busy || !!mode" @click="openForm('correction')"
            >要求补正</VButton
          >
          <VButton
            v-if="mayReject"
            type="danger"
            :disabled="busy || !!mode"
            @click="openForm('reject')"
            >拒绝申请</VButton
          >
          <VButton
            v-if="summary.state === 'WAITING_CORRECTION' && latestCorrection && !pending"
            type="primary"
            :disabled="busy || !!mode"
            @click="openForm('staff')"
            >代录本轮补正</VButton
          >
          <VButton
            v-if="
              detail.publicAccessAvailable &&
              summary.state === 'WAITING_CORRECTION' &&
              latestCorrection &&
              !pending
            "
            :disabled="busy || !!mode"
            @click="copyCorrectionLink"
            >复制本轮补正链接</VButton
          >
        </div>
        <p v-if="summary.state === 'APPROVED'" class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          开始建卡前仍可要求补正或拒绝；已开始的申请请按逐卡结果继续办理。
        </p>
      </VCard>

      <VCard v-if="mode" :title="formTitle">
        <FormKit type="form" :actions="false" :disabled="busy" @submit="submitForm">
          <FormKit
            v-if="mode === 'reject' || mode === 'end'"
            v-model="reason"
            type="textarea"
            :label="`${mode === 'reject' ? '拒绝原因' : '结束办理原因'}${detail.publicAccessAvailable ? '（申请人可见）' : ''}`"
            :help="
              detail.publicAccessAvailable
                ? '此内容将向申请人显示，请填写准确、明确的原因。'
                : '仅记录在后台，请填写准确、明确的原因。'
            "
            validation="required"
            maxlength="2000"
            :delay="0"
          />
          <template v-if="mode === 'correction'">
            <FormKit
              v-model="instructions"
              type="textarea"
              :label="detail.publicAccessAvailable ? '补正要求（申请人可见）' : '补正要求'"
              :help="
                detail.publicAccessAvailable
                  ? '请说明需要补充或更正的资料，申请人会看到这些要求。'
                  : '请说明需要补充或更正的资料，并联系申请人后代录。'
              "
              validation="required"
              maxlength="2000"
              :delay="0"
            />
            <FormKit
              v-model="deadline"
              type="datetime-local"
              label="补正截止时间（UTC，选填）"
              help="留空按服务器收到本次要求的时间起算 7 天；填写时使用 UTC。"
              :delay="0"
            />
          </template>
          <template v-if="mode === 'staff'">
            <p class="qsl-mb-3 qsl-text-sm">
              本轮截止：{{
                latestCorrection ? instant(latestCorrection.deadline) : '未记录'
              }}。通知邮箱保持 {{ detail.email || '未填写' }}。
            </p>
            <FormKit
              v-model="deliveryRoute"
              type="select"
              label="补正后的寄送方式"
              :options="
                Object.entries(applicationRoutes).map(([value, label]) => ({ value, label }))
              "
              :delay="0"
            />
            <div v-if="deliveryRoute === 'DIRECT'" class="qsl-grid qsl-gap-x-5 md:qsl-grid-cols-2">
              <FormKit
                v-model="contact.recipient"
                type="text"
                label="收件人"
                validation="required"
                maxlength="200"
              />
              <PostalAddressFields
                v-model:country="contact.country"
                v-model:address-line1="contact.addressLine1"
                v-model:address-line2="contact.addressLine2"
              />
              <FormKit v-model="contact.postalCode" type="text" label="邮编" maxlength="32" />
              <FormKit v-model="contact.phone" type="text" label="电话" maxlength="64" />
            </div>
            <div v-else-if="deliveryRoute === 'BUREAU'" class="qsl-space-y-3">
              <p class="qsl-break-all qsl-text-sm">所选正式卡片局：{{ bureauId || '尚未选择' }}</p>
              <FormKit v-model="bureauQuery" type="search" label="查找正式卡片局" :delay="0" />
              <VButton :disabled="busy" @click="searchBureaus">查询正式卡片局</VButton>
              <RequestState
                :loading="bureaus.loading.value"
                :failure="bureaus.failure.value"
                @retry="loadBureaus"
              />
              <template v-if="bureaus.data.value">
                <VEmpty v-if="!bureaus.data.value.items.length" title="没有符合条件的正式卡片局" />
                <div
                  v-for="bureau in bureaus.data.value.items"
                  :key="bureau.id"
                  class="qsl-list-item qsl-border-b qsl-text-sm"
                >
                  <p>{{ bureau.name }} · {{ bureau.country || '国家/地区未记录' }}</p>
                  <p>{{ bureau.recipient }} · {{ postalAddressText(bureau, ' · ') }}</p>
                  <VButton :disabled="busy" @click="bureauId = bureau.id">{{
                    bureauId === bureau.id ? '已选择' : '选择此卡片局'
                  }}</VButton>
                </div>
                <ListPagination
                  :page="bureauPage"
                  :size="bureaus.data.value.size"
                  :total="bureaus.data.value.total"
                  :disabled="busy"
                  @change="
                    (value) => {
                      bureauPage = value
                      loadBureaus()
                    }
                  "
                />
              </template>
            </div>
            <div v-else class="qsl-grid qsl-gap-x-5 md:qsl-grid-cols-2">
              <FormKit
                v-model="proposed.name"
                type="text"
                label="新卡片局名称"
                validation="required"
                maxlength="200"
              />
              <FormKit
                v-model="proposed.recipient"
                type="text"
                label="卡片局收件名称"
                validation="required"
                maxlength="200"
              />
              <PostalAddressFields
                v-model:country="proposed.country"
                v-model:address-line1="proposed.addressLine1"
                v-model:address-line2="proposed.addressLine2"
                country-required
              />
              <FormKit v-model="proposed.postalCode" type="text" label="邮编" maxlength="40" />
              <FormKit v-model="proposed.phone" type="text" label="电话" maxlength="100" />
              <FormKit
                v-model="proposed.email"
                type="email"
                label="卡片局公开联系邮箱"
                help="这是卡片局资料，不会改变本申请的固定通知邮箱。"
                validation="email"
              />
              <FormKit
                v-model="proposed.instructions"
                type="textarea"
                label="卡片局接收说明"
                maxlength="2000"
              />
            </div>
            <FormKit
              v-model="explanation"
              type="textarea"
              :label="detail.publicAccessAvailable ? '补充说明（申请人可见）' : '补充说明'"
              maxlength="2000"
            />
          </template>
          <div class="qsl-mt-4 qsl-flex qsl-gap-2">
            <button
              type="submit"
              :class="[
                'btn',
                'btn-md',
                mode === 'reject' || mode === 'end' ? 'btn-danger' : 'btn-primary',
              ]"
              :disabled="busy"
            >
              {{ busy ? '正在保存…' : mode === 'staff' ? '保存代录补正' : '保存并确认' }}</button
            ><VButton :disabled="busy" @click="cancelForm">取消</VButton>
          </div>
        </FormKit>
      </VCard>

      <div class="qsl-grid qsl-gap-4 lg:qsl-grid-cols-2">
        <VCard v-for="entry in deliveries" :key="entry.title" :title="entry.title">
          <p class="qsl-mb-2 qsl-text-sm qsl-font-medium">
            {{ applicationRoutes[entry.value.route] }}
          </p>
          <p
            v-for="(line, index) in deliveryLines(entry.value)"
            :key="index"
            class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm"
          >
            {{ line }}
          </p>
          <VButton
            v-if="entry.value.bureauId"
            class="qsl-mt-3"
            size="xs"
            :route="{ name: 'QslBureauDetail', params: { bureauId: entry.value.bureauId } }"
            >查看正式卡片局</VButton
          >
        </VCard>
      </div>
      <VCard title="申请时选择的卡款与通联" :body-class="['!qsl-p-0']">
        <div class="qsl-table-scroll">
          <table class="qsl-data-table qsl-min-w-[640px]">
            <thead>
              <tr>
                <TableSortHeader
                  label="卡款"
                  :direction="selectionOrder.direction('design')"
                  @sort="selectionOrder.sort('design', $event)"
                />
                <TableSortHeader
                  label="我方 / 对方呼号"
                  :direction="selectionOrder.direction('call')"
                  @sort="selectionOrder.sort('call', $event)"
                />
                <TableSortHeader
                  label="通联时间"
                  :direction="selectionOrder.direction('time')"
                  @sort="selectionOrder.sort('time', $event)"
                />
                <th scope="col">模式 / 波段</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(selection, index) in selectionOrder.rows.value" :key="index">
                <td>
                  {{ selection.designName }}
                  <p class="qsl-text-xs qsl-text-gray-500">
                    {{ selection.designVersion || '未记录版本名称' }}
                  </p>
                </td>
                <td>
                  {{
                    selection.qso
                      ? `${selection.qso.stationCallsign} / ${selection.qso.call}`
                      : '眼球申请，无 QSO'
                  }}
                </td>
                <td>
                  {{
                    selection.qso
                      ? displayTimeText(
                          displayQsoTime(selection.qso.qsoDate, selection.qso.timeOn, timeZone),
                        )
                      : '使用原申请时间'
                  }}
                </td>
                <td>
                  {{
                    selection.qso
                      ? `${selection.qso.mode || '未记录'} / ${selection.qso.band || '未记录'}`
                      : '不适用'
                  }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </VCard>

      <VCard
        v-if="summary.state === 'APPROVED' || summary.state === 'COMPLETED'"
        title="逐卡计划与办理结果"
      >
        <VAlert
          v-if="!canWrite"
          type="warning"
          :closable="false"
          title="当前实例状态或权限不允许读取办理预览"
        />
        <RequestState
          :loading="buildRequest.loading.value"
          :failure="buildRequest.failure.value"
          @retry="loadBuild"
        />
        <template v-if="build">
          <p class="qsl-text-sm">{{ buildDisplay?.status }} · {{ buildDisplay?.runner }}</p>
          <VAlert
            v-if="build.reason || build.endPending"
            class="qsl-my-3"
            type="warning"
            :closable="false"
            :title="build.endPending ? '有结束办理待办，请继续处理原操作' : '办理已暂停'"
            :description="build.reason || undefined"
          />
          <p v-if="build.reservationPlan" class="qsl-my-3 qsl-text-sm">
            当前尚未转换的申请预占
            {{ build.reservationPlan.reservedCards }} 张；按当前容量分组后待建
            {{ build.reservationPlan.plannedCards }}
            张。预览不释放预占，确认后才保存以下分组并释放差额。
          </p>
          <div
            v-for="design in build.designs"
            :key="design.cardDesignId"
            class="qsl-my-4 qsl-space-y-2"
          >
            <h3 class="qsl-font-medium">
              当前卡款：{{ design.name }} · {{ design.designVersion || '未记录版本名称' }}
            </h3>
            <ImagePreview :image="design.image" :alt="design.name" />
            <p class="qsl-text-sm">
              每卡 QSO 容量 {{ design.qsoCapacity }} · {{ cardUsageLabel(design.usages) }} · 总数
              {{ design.totalQuantity }} ·
              {{ design.deleted ? '已删除' : design.enabled ? '已上架' : '已下架'
              }}{{ design.auditPending ? ' · 审计待完成' : '' }}
            </p>
          </div>
          <p v-if="!build.designs.length && !buildDisplay?.completed" class="qsl-my-3 qsl-text-sm">
            当前没有需要重新核对的未建卡款；仍可继续处理已保存卡片的结果或原待办。
          </p>
          <div
            v-for="item in build.items"
            :key="item.plan.number"
            class="qsl-list-item qsl-border-b qsl-space-y-2"
          >
            <p class="qsl-text-sm">
              <strong
                >第 {{ item.plan.number }} 项 ·
                {{
                  item.result
                    ? item.result.state === 'CREATED'
                      ? '已创建卡片'
                      : '已结束办理'
                    : '尚无完成结果'
                }}</strong
              >
              · {{ item.plan.qsos.length ? `${item.plan.qsos.length} 条 QSO` : '眼球卡' }}
            </p>
            <p class="qsl-text-sm">申请时卡款：{{ plannedDesignName(item.plan.cardDesignId) }}</p>
            <p v-for="qso in item.plan.qsos" :key="qso.qsoId" class="qsl-text-xs">
              {{ qso.stationCallsign }} / {{ qso.call }} ·
              {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }} ·
              {{ qso.mode }} / {{ qso.band }}
            </p>
            <p v-if="item.result" class="qsl-text-xs qsl-text-gray-500">
              {{ actorName(item.result.actor) }} · {{ instant(item.result.at) }}
            </p>
            <p v-if="item.result?.reason" class="qsl-whitespace-pre-wrap qsl-text-sm">
              结束原因{{ detail.publicAccessAvailable ? '（申请人可见）' : '' }}：{{
                item.result.reason
              }}
            </p>
            <VButton
              v-if="item.result?.cardId"
              size="xs"
              :route="{
                name: 'QslCardDetail',
                params: { cardId: item.result.cardId },
                query: { callsignId: instance.callsignId },
              }"
              >查看已创建卡片</VButton
            >
            <VButton
              v-if="!item.result && build.state === 'PAUSED' && !build.endPending && canWrite"
              type="danger"
              size="xs"
              :disabled="busy || !!mode"
              @click="openForm('end', item.plan.number)"
              >不再办理此项</VButton
            >
          </div>
          <div v-if="canWrite && !buildDisplay?.completed" class="qsl-mt-4 qsl-flex qsl-gap-2">
            <VButton
              type="primary"
              :disabled="busy || !!mode || build.state === 'RUNNING'"
              :loading="busy"
              @click="confirmBuild"
              >{{ started ? '核对后继续办理' : '核对后开始建卡' }}</VButton
            >
            <VButton :disabled="busy" @click="loadBuild">刷新逐卡结果</VButton>
          </div>
        </template>
      </VCard>
      <VCard title="申请人通知">
        <p v-if="!detail.publicAccessAvailable" class="qsl-mb-3 qsl-text-sm">
          本申请不提供公开链接，也不提交申请通知。
        </p>
        <div class="qsl-space-y-2 qsl-text-sm">
          <p>
            邮箱订阅：{{
              detail.notificationSubscription
                ? subscriptionStates[detail.notificationSubscription.state]
                : '未订阅'
            }}
          </p>
          <template v-if="detail.notificationSubscription">
            <p v-if="detail.notificationSubscription.startedAt" class="qsl-text-gray-500">
              开始：{{ instant(detail.notificationSubscription.startedAt) }}
              <template v-if="detail.notificationSubscription.finishedAt">
                · 完成：{{ instant(detail.notificationSubscription.finishedAt) }}
              </template>
            </p>
            <p v-if="detail.notificationSubscription.failure" class="qsl-whitespace-pre-wrap">
              {{ notificationFailure(detail.notificationSubscription.failure) }}
            </p>
          </template>
          <p class="qsl-text-gray-500">
            已提交 Halo 不表示邮件已送达。通知失败或结果未知时不会再次提交。
          </p>
          <p v-if="!detail.notifications.length" class="qsl-text-gray-500">尚无通知记录。</p>
        </div>
        <div
          v-for="(notice, index) in detail.notifications"
          :key="index"
          class="qsl-border-b qsl-py-3 qsl-space-y-1 qsl-text-sm"
        >
          <p>
            {{ notificationStatuses[notice.status] }} · {{ notificationStates[notice.state] }} ·
            {{ instant(notice.occurredAt) }}
          </p>
          <p v-if="notice.startedAt" class="qsl-text-gray-500">
            开始：{{ instant(notice.startedAt) }}
            <template v-if="notice.finishedAt"> · 完成：{{ instant(notice.finishedAt) }} </template>
          </p>
          <p v-if="notice.failure" class="qsl-whitespace-pre-wrap">
            {{ notificationFailure(notice.failure) }}
          </p>
        </div>
      </VCard>
      <VCard v-if="detail.stationNotification" title="本台自动批准通知">
        <div class="qsl-space-y-2 qsl-text-sm">
          <p>
            {{ stationNotificationStates[detail.stationNotification.state] }} · 自动批准时间：{{
              instant(detail.stationNotification.approvedAt)
            }}
          </p>
          <p>本次通知邮箱：{{ detail.stationNotification.recipientEmail || '未填写' }}</p>
          <p v-if="detail.stationNotification.startedAt" class="qsl-text-gray-500">
            开始：{{ instant(detail.stationNotification.startedAt) }}
            <template v-if="detail.stationNotification.finishedAt">
              · 完成：{{ instant(detail.stationNotification.finishedAt) }}</template
            >
          </p>
          <p v-if="detail.stationNotification.failure">
            {{ stationNotificationFailure(detail.stationNotification.failure) }}
          </p>
          <p class="qsl-text-gray-500">
            邮箱取自自动批准时的本台基本资料。已提交 Halo 不表示邮件已送达；失败或结果未知不重发。
          </p>
        </div>
      </VCard>
      <VCard title="审核历史">
        <p v-if="!detail.decisions.length" class="qsl-text-sm qsl-text-gray-500">尚无审核决定。</p>
        <div
          v-for="(decision, index) in detail.decisions"
          :key="index"
          class="qsl-border-b qsl-py-3 qsl-space-y-1 qsl-text-sm"
        >
          <p>
            {{ applicationStates[decision.result] }} · {{ applicationDecisionActor(decision) }} ·
            {{ instant(decision.at) }}
          </p>
          <p v-if="decision.reason" class="qsl-whitespace-pre-wrap">
            拒绝原因{{ detail.publicAccessAvailable ? '（申请人可见）' : '' }}：{{
              decision.reason
            }}
          </p>
        </div>
      </VCard>
      <VCard title="补正历史">
        <p v-if="!detail.corrections.length" class="qsl-text-sm qsl-text-gray-500">
          尚未要求补正。
        </p>
        <div
          v-for="(correction, index) in detail.corrections"
          :key="correction.id"
          class="qsl-border-b qsl-py-3 qsl-space-y-2 qsl-text-sm"
        >
          <p>
            第 {{ index + 1 }} 轮 · {{ correction.requestedBy }} ·
            {{ instant(correction.requestedAt) }}
          </p>
          <p>截止：{{ instant(correction.deadline) }}</p>
          <p class="qsl-whitespace-pre-wrap">
            补正要求{{ detail.publicAccessAvailable ? '（申请人可见）' : '' }}：{{
              correction.instructions
            }}
          </p>
          <template v-if="correction.submittedAt"
            ><p>
              提交：{{
                correction.submittedBy === 'anonymous' ? '申请人' : correction.submittedBy
              }}
              · {{ instant(correction.submittedAt) }}
            </p>
            <p v-if="correction.explanation" class="qsl-whitespace-pre-wrap">
              补充说明：{{ correction.explanation }}
            </p>
            <template v-if="correction.delivery"
              ><p>{{ applicationRoutes[correction.delivery.route] }}</p>
              <p
                v-for="(line, lineIndex) in deliveryLines(correction.delivery)"
                :key="lineIndex"
                class="qsl-whitespace-pre-wrap"
              >
                {{ line }}
              </p></template
            ></template
          >
          <p v-else class="qsl-text-gray-500">本轮尚无有效提交。</p>
        </div>
      </VCard>
    </template>
  </div>
</template>
