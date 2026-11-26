<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { eqslDeliveryApi, eqslItemLabels, type EqslCard } from '../eqsl-delivery-api'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { createSubmission } from '../submission'
import { commandMustKeepOriginal } from '../received-card-api'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { cardListQuery } from '../card-navigation'
import EqslSendTemplatePicker from '../components/EqslSendTemplatePicker.vue'
import ImagePreview from '../components/ImagePreview.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const cardId = computed(() => (typeof route.params.cardId === 'string' ? route.params.cardId : ''))
const record = useScopedRequest<EqslCard>()
const { timeZone } = useTimeDisplay()
const canOperate = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const busy = ref(false)
const error = ref('')
const success = ref('')
const needsReload = ref(false)
const mailTemplate = ref<{ id: string; name: string }>()
const imageTemplate = ref<{ id: string; name: string }>()
const picker = ref<'image' | 'mail'>()
const address = ref('')
const suggestedAddress = ref('')
const confirmedAddress = ref(false)
const confirmDuplicateRisk = ref(false)
const voidReason = ref('')
const completed = ref(false)
type Pending =
  | { kind: 'send'; input: Parameters<typeof eqslDeliveryApi.send>[2] }
  | { kind: 'rebuild'; input: Parameters<typeof eqslDeliveryApi.rebuild>[2] }
const pending = shallowRef<Pending>()
const uncertain = ref(false)
const submission = createSubmission()
const dirty = computed(
  () =>
    !completed.value &&
    Boolean(
      pending.value ||
      address.value !== suggestedAddress.value ||
      mailTemplate.value ||
      imageTemplate.value ||
      voidReason.value,
    ),
)
const locked = computed(
  () =>
    busy.value ||
    needsReload.value ||
    Boolean(pending.value) ||
    !canOperate.value ||
    Boolean(record.data.value?.auditPending),
)
const unknownAttempt = computed(() =>
  Boolean(record.data.value?.attempts.some((attempt) => attempt.state === 'UNKNOWN')),
)
const sendReady = computed(
  () =>
    !busy.value &&
    !needsReload.value &&
    canOperate.value &&
    (pending.value?.kind === 'send' ||
      (!pending.value &&
        record.data.value?.canSend &&
        mailTemplate.value &&
        address.value.trim() &&
        confirmedAddress.value &&
        (!unknownAttempt.value || confirmDuplicateRisk.value))),
)
useUnsavedForm(dirty, busy)
watch(address, () => {
  confirmedAddress.value = false
})
watch(record.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})
function prefillAddress(value: EqslCard) {
  if (address.value === suggestedAddress.value)
    address.value = value.suggestedRecipientAddress ?? ''
  suggestedAddress.value = value.suggestedRecipientAddress ?? ''
}
async function load() {
  if (busy.value || pending.value) return
  const value = await record.run(() =>
    eqslDeliveryApi.card(props.instance.callsignId, cardId.value),
  )
  if (value) {
    prefillAddress(value)
    needsReload.value = false
  }
}
onMounted(load)
function chooseTemplate(value: { id: string; name: string }) {
  if (locked.value) return
  if (picker.value === 'image') imageTemplate.value = value
  else mailTemplate.value = value
  picker.value = undefined
}
async function execute(kind: 'send' | 'rebuild') {
  const current = record.data.value
  if (
    !current ||
    busy.value ||
    needsReload.value ||
    !canOperate.value ||
    (pending.value && pending.value.kind !== kind)
  )
    return
  if (!pending.value) {
    if (kind === 'send') {
      if (!sendReady.value || !mailTemplate.value) return
      const body = {
        version: current.version,
        businessRevision: current.businessRevision,
        mailTemplateId: mailTemplate.value.id,
        recipientAddress: address.value,
        confirmDuplicateRisk: confirmDuplicateRisk.value,
      }
      pending.value = { kind, input: { ...body, requestId: submission.forBody(body) } }
    } else {
      if (!current.canRebuild || !imageTemplate.value || locked.value) return
      const body = {
        version: current.version,
        businessRevision: current.businessRevision,
        imageTemplateId: imageTemplate.value.id,
      }
      pending.value = { kind, input: { ...body, requestId: submission.forBody(body) } }
    }
  }
  busy.value = true
  error.value = ''
  success.value = ''
  try {
    const command = pending.value
    if (command.kind === 'send') {
      const task = await eqslDeliveryApi.send(
        props.instance.callsignId,
        current.cardId,
        command.input,
      )
      pending.value = undefined
      uncertain.value = false
      completed.value = true
      busy.value = false
      await router.push({
        name: 'QslEqslTask',
        params: { taskId: task.taskId },
        query: { callsignId: props.instance.callsignId },
      })
    } else {
      const rebuilt = await eqslDeliveryApi.rebuild(
        props.instance.callsignId,
        current.cardId,
        command.input,
      )
      if (current.qso.call !== rebuilt.qso.call) {
        address.value = suggestedAddress.value
        confirmedAddress.value = false
      }
      record.data.value = rebuilt
      prefillAddress(rebuilt)
      pending.value = undefined
      uncertain.value = false
      imageTemplate.value = undefined
      submission.reset()
      success.value = '未发卡图已覆盖保存；尚未发送邮件。'
    }
  } catch (cause) {
    const failure = writeFailure(cause)
    uncertain.value = commandMustKeepOriginal(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    error.value = failure.message
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
function rebuild() {
  if (pending.value?.kind === 'rebuild') {
    void execute('rebuild')
    return
  }
  if (locked.value || !record.data.value?.canRebuild || !imageTemplate.value) return
  Dialog.warning({
    title: '覆盖当前未发电子卡图片？',
    description: '将按所选模板重新生成并固定图片。此次操作不会发送邮件。',
    confirmText: '覆盖未发卡图',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => execute('rebuild'),
  })
}
function voidCard() {
  if (locked.value || !record.data.value?.canVoid || !voidReason.value.trim()) return
  Dialog.warning({
    title: '作废这张电子卡？',
    description: '将结束与通联的当前有效关联，保留图片及实际发送历史，已发送邮件不能撤回。',
    confirmText: '作废电子卡',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () => writeRecord('void'),
  })
}
async function writeRecord(action: 'void' | 'audit') {
  const current = record.data.value
  if (!current || busy.value || pending.value) return
  if (action === 'audit' && !props.instance.permissions.p03AuditRecovery) return
  busy.value = true
  error.value = ''
  try {
    record.data.value =
      action === 'void'
        ? await eqslDeliveryApi.voidCard(props.instance.callsignId, current.cardId, {
            version: current.version,
            businessRevision: current.businessRevision,
            reason: voidReason.value,
          })
        : await eqslDeliveryApi.retryCardAudit(props.instance.callsignId, current.cardId)
    if (action === 'audit') prefillAddress(record.data.value)
    voidReason.value = ''
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <div class="qsl-space-y-4">
    <RequestState :loading="record.loading.value" :failure="record.failure.value" @retry="load" />
    <VAlert v-if="error" :closable="false" type="error" title="未能完成操作" :description="error" />
    <VAlert v-if="success" :closable="false" type="success" :title="success" />
    <VAlert
      v-if="pending"
      :closable="false"
      type="warning"
      title="操作结果尚未确认"
      description="已保留原命令并冻结编辑，请重试原命令核对，不会另建重复请求。"
    />
    <VAlert v-if="needsReload" :closable="false" type="warning" title="请重新读取核对当前记录" />
    <template v-if="record.data.value">
      <VCard title="电子卡详情">
        <div class="qsl-space-y-3">
          <strong
            >{{ record.data.value.qso.stationCallsign || '未知' }} →
            {{ record.data.value.qso.call || '未知' }}</strong
          >
          <p class="qsl-text-sm">
            {{
              displayTimeText(
                displayQsoTime(
                  record.data.value.qso.qsoDate,
                  record.data.value.qso.timeOn,
                  timeZone,
                ),
              )
            }}
            · {{ record.data.value.qso.band || '波段未知' }} /
            {{ record.data.value.qso.mode || '模式未知' }}
          </p>
          <p class="qsl-text-sm">
            卡图模板：{{ record.data.value.currentSnapshot.imageTemplateName }} ·
            {{ record.data.value.voided ? '已作废' : '当前有效电子卡' }}
          </p>
          <VAlert
            v-if="record.data.value.voided"
            :closable="false"
            type="warning"
            title="已作废"
            :description="record.data.value.voidReason || '未记录原因'"
          />
          <ImagePreview :image="record.data.value.currentSnapshot.image" alt="当前固定电子卡图片" />
          <p class="qsl-text-xs qsl-text-gray-500">
            {{ record.data.value.createdBy }} 制卡 ·
            {{ displayTimeText(displayInstant(record.data.value.createdAt, timeZone)) }}
          </p>
          <VAlert
            v-if="record.data.value.auditPending"
            :closable="false"
            type="warning"
            title="审计待补记"
            ><template #actions
              ><VButton
                v-if="instance.permissions.p03AuditRecovery"
                :disabled="busy || Boolean(pending)"
                @click="writeRecord('audit')"
                >重试审计</VButton
              ></template
            ></VAlert
          >
          <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              :route="{
                name: 'QslEqslRecords',
                query: { ...cardListQuery(route.query), callsignId: instance.callsignId },
              }"
              >返回电子卡记录</VButton
            >
            <VButton :disabled="busy || Boolean(pending)" @click="load">重新读取</VButton
            ><VButton :route="{ name: 'QslEqslSend', query: { callsignId: instance.callsignId } }"
              >发卡与任务</VButton
            >
          </div>
        </div>
      </VCard>
      <VCard v-if="record.data.value.canSend || pending?.kind === 'send'" title="人工发送或重试">
        <div class="qsl-space-y-3">
          <p class="qsl-text-sm qsl-text-gray-600">
            使用当前固定卡图，另选邮件文字与收件人，生成待确认任务。历史成功、失败与未知发送均保留。
          </p>
          <VButton :disabled="locked" @click="picker = picker === 'mail' ? undefined : 'mail'"
            >邮件模板：{{ mailTemplate?.name || '请选择' }}</VButton
          >
          <EqslSendTemplatePicker
            v-if="picker === 'mail'"
            :callsign-id="instance.callsignId"
            kind="mail"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <FormKit
            v-model="address"
            type="email"
            label="收件邮箱"
            help="改动仅用于本次发送。"
            :disabled="locked"
          />
          <FormKit
            v-model="confirmedAddress"
            type="checkbox"
            label="已核对本次收件邮箱"
            :disabled="locked || !address.trim()"
          />
          <VAlert
            v-if="unknownAttempt"
            :closable="false"
            type="warning"
            title="历史发送结果未知，重试可能重复投递"
            description="请先核对邮件服务器记录；系统无法断定此前邮件是否已被接受。"
          />
          <FormKit
            v-if="unknownAttempt"
            v-model="confirmDuplicateRisk"
            type="checkbox"
            label="已核对未知结果，并接受可能重复投递的风险"
            :disabled="locked"
          />
          <VButton
            type="secondary"
            :disabled="!sendReady"
            :loading="busy"
            @click="execute('send')"
            >{{ pending ? '核对并重试原请求' : '生成待确认发送任务' }}</VButton
          >
        </div>
      </VCard>
      <VCard
        v-if="record.data.value.canRebuild || pending?.kind === 'rebuild'"
        title="覆盖未发卡图"
      >
        <div class="qsl-space-y-3">
          <VButton :disabled="locked" @click="picker = picker === 'image' ? undefined : 'image'"
            >卡图模板：{{ imageTemplate?.name || '请选择' }}</VButton
          >
          <EqslSendTemplatePicker
            v-if="picker === 'image'"
            :callsign-id="instance.callsignId"
            kind="image"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <VButton
            type="danger"
            :disabled="
              busy ||
              needsReload ||
              (!pending && (locked || !imageTemplate)) ||
              (Boolean(pending) && pending?.kind !== 'rebuild')
            "
            @click="rebuild"
            >{{ pending?.kind === 'rebuild' ? '核对并重试原覆盖请求' : '覆盖未发卡图' }}</VButton
          >
        </div>
      </VCard>
      <VCard title="实际发送历史">
        <p v-if="!canOperate" class="qsl-text-sm qsl-text-gray-500">发送记录需操作权限。</p>
        <p v-else-if="!record.data.value.attempts.length" class="qsl-text-sm qsl-text-gray-500">
          尚无发送尝试。
        </p>
        <ul v-else class="qsl-divide-y qsl-divide-gray-100">
          <li
            v-for="attempt in record.data.value.attempts"
            :key="attempt.attemptId"
            class="qsl-space-y-2 qsl-py-3"
          >
            <p class="qsl-break-words qsl-text-sm">
              <strong>{{ eqslItemLabels[attempt.state] }}</strong> ·
              {{ attempt.recipientAddress }} ·
              {{ displayTimeText(displayInstant(attempt.startedAt, timeZone)) }}
            </p>
            <p v-if="attempt.reason" class="qsl-break-words qsl-text-sm qsl-text-amber-700">
              {{ attempt.reason }}
            </p>
            <p v-if="attempt.closeFailed" class="qsl-text-xs qsl-text-amber-700">
              连接关闭异常，以上状态按实际 SMTP 接受结果保留。
            </p>
            <details>
              <summary class="qsl-cursor-pointer qsl-text-sm">查看当次固定邮件和图片</summary>
              <div class="qsl-mt-3 qsl-space-y-2">
                <p class="qsl-break-words qsl-text-xs">
                  发件人：{{ attempt.senderDisplayName }} &lt;{{ attempt.senderAddress }}&gt; ·
                  执行人：{{ attempt.actor }}
                </p>
                <p v-if="attempt.acceptedAt" class="qsl-text-xs">
                  SMTP 接受：{{ displayTimeText(displayInstant(attempt.acceptedAt, timeZone))
                  }}{{ attempt.smtpCode ? ` · ${attempt.smtpCode}` : '' }}；不代表对方已收到。
                </p>
                <p class="qsl-break-words qsl-font-medium">{{ attempt.subject }}</p>
                <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
                  {{ attempt.body || '（正文为空）' }}
                </p>
                <ImagePreview v-if="attempt.image" :image="attempt.image" alt="当次发送固定图片" />
                <p v-else class="qsl-text-sm qsl-text-amber-700">该次发送的固定图片不可用。</p>
                <VButton
                  size="sm"
                  :route="{
                    name: 'QslEqslTask',
                    params: { taskId: attempt.taskId },
                    query: { callsignId: instance.callsignId },
                  }"
                  >查看所属任务</VButton
                >
              </div>
            </details>
          </li>
        </ul>
      </VCard>
      <VCard v-if="record.data.value.canVoid" title="作废电子卡">
        <FormKit v-model="voidReason" type="textarea" label="作废原因" :disabled="locked" />
        <VButton type="danger" :disabled="locked || !voidReason.trim()" @click="voidCard"
          >作废电子卡</VButton
        >
      </VCard>
    </template>
  </div>
</template>
