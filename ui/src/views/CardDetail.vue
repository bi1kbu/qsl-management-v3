<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard, VModal } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  cardApi,
  type Card,
  type CardSummary,
  type CardActions,
  type ProductionMethod,
} from '../card-api'
import { cardActionAllowed, cardSummary } from '../card-presentation'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import CardHandoverPanel from '../components/CardHandoverPanel.vue'
import CardDelivery from '../components/CardDelivery.vue'
import CardLifecycleActions from '../components/CardLifecycleActions.vue'
import CardNotePanel from '../components/CardNotePanel.vue'
import { cardListQuery } from '../card-navigation'
import CardStatusDetails from '../components/CardStatusDetails.vue'
import CardSnapshotDetails from '../components/CardSnapshotDetails.vue'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import RequestState from '../components/RequestState.vue'
import CardReceivedLinks from '../components/CardReceivedLinks.vue'
import PaperMailEmailField from '../components/PaperMailEmailField.vue'
import PaperMailPanel from '../components/PaperMailPanel.vue'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const cardId = computed(() => String(route.params.cardId))
const eyeballPage = computed(() => route.name === 'QslEyeballCardDetail')
const content = useScopedRequest<Card>()
const preissuedBlank = computed(
  () => !!content.data.value?.preissue && !content.data.value.preissue.issue,
)
const status = useScopedRequest<CardSummary>()
const actions = useScopedRequest<CardActions>()
const lifecycleBusy = ref(false)
const postalBusy = ref(false)
const handoverBusy = ref(false)
const handoverDirty = ref(false)
const noteBusy = ref(false)
const noteDirty = ref(false)
const deliveryRevision = ref(0)
const retrying = ref(false)
const completing = ref(false)
const confirmVisible = ref(false)
const method = ref<ProductionMethod | ''>('')
const notificationEmail = ref('')
const emailConfirmed = ref(false)
const emailLookupBusy = ref(false)
const notificationEligible = computed(
  () => content.data.value?.type === 'QSL' || content.data.value?.type === 'EYEBALL_ONLINE',
)
const notificationCall = computed(() => {
  const card = content.data.value
  return (
    card?.eyeball?.fields.callSubject ||
    card?.eyeball?.fields.call ||
    card?.qsoSnapshots[0]?.callSubject ||
    card?.qsoSnapshots[0]?.call ||
    ''
  )
})
const emailReady = computed(
  () =>
    !emailLookupBusy.value &&
    (!notificationEligible.value || !notificationEmail.value.trim() || emailConfirmed.value),
)
const error = ref('')
const needsReload = ref(false)
const busy = computed(
  () =>
    retrying.value ||
    completing.value ||
    lifecycleBusy.value ||
    postalBusy.value ||
    noteBusy.value ||
    handoverBusy.value,
)
const loading = computed(
  () => content.loading.value || status.loading.value || actions.loading.value,
)
const canAct = computed(
  () =>
    props.instance.permissions.canContinueCards &&
    !!content.data.value &&
    !!status.data.value &&
    !!actions.data.value &&
    actions.data.value.version === content.data.value.version &&
    actions.data.value.version === status.data.value.version &&
    !needsReload.value &&
    !noteDirty.value &&
    !busy.value &&
    !loading.value,
)
useUnsavedForm(
  computed(
    () =>
      noteDirty.value ||
      handoverDirty.value ||
      (confirmVisible.value && !!(method.value || notificationEmail.value)),
  ),
  busy,
)

function accept(card: Card) {
  content.data.value = card
  status.data.value = cardSummary(card)
  needsReload.value = false
  deliveryRevision.value++
}

const loadActions = () =>
  actions.run(() => cardApi.actions(props.instance.callsignId, cardId.value))
const loadStatus = () =>
  status.run(() => cardApi.cardStatus(props.instance.callsignId, cardId.value))
// 作用域请求会丢弃旧结果；整条读取链也须在离页或重读后停止后续请求。
let loadRevision = 0
onScopeDispose(() => loadRevision++)
const load = async () => {
  const revision = ++loadRevision
  const callsignId = props.instance.callsignId
  const id = cardId.value
  confirmVisible.value = false
  error.value = ''
  content.clear()
  actions.clear()
  const currentStatus = await status.run(() => cardApi.cardStatus(callsignId, id))
  if (revision !== loadRevision) return
  if (currentStatus) {
    const result = await content.run(() => cardApi.card(callsignId, id))
    if (revision !== loadRevision) return
    if (result) accept(result)
    await actions.run(() => cardApi.actions(callsignId, id))
  }
}
async function refreshHandover(failure?: RequestFailure) {
  if (failure) {
    error.value = failure.message
    needsReload.value = true
  } else await load()
}
async function refreshLifecycle(failure?: RequestFailure) {
  await load()
  if (failure) error.value = failure.message
}
watch([() => props.instance.callsignId, cardId], load, { immediate: true })
watch([content.failure, status.failure, actions.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

async function retryAudit() {
  if (busy.value || loading.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = true
  error.value = ''
  try {
    status.data.value = await cardApi.retryCardAudit(props.instance.callsignId, cardId.value)
    Toast.success('审计已补记。')
    const result = await content.run(() => cardApi.card(props.instance.callsignId, cardId.value))
    if (result) accept(result)
    await loadActions()
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    needsReload.value = true
    if (failure.forbidden) emit('access-denied', failure)
  } finally {
    retrying.value = false
  }
}

function openConfirmation() {
  if (
    !canAct.value ||
    !cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version)
  )
    return
  method.value = ''
  notificationEmail.value = ''
  emailConfirmed.value = false
  confirmVisible.value = true
}

function closeConfirmation() {
  if (busy.value) return
  if (method.value || notificationEmail.value)
    Dialog.warning({
      title: '关闭制卡确认？',
      description: '尚未确认完成制卡，本次制作方式和通知邮箱输入将丢弃。',
      confirmText: '关闭',
      cancelText: '继续核对',
      showCancel: true,
      onConfirm: () => {
        confirmVisible.value = false
      },
    })
  else confirmVisible.value = false
}

async function complete() {
  if (
    !canAct.value ||
    !cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version) ||
    !method.value ||
    !emailReady.value ||
    !content.data.value
  )
    return
  completing.value = true
  error.value = ''
  try {
    accept(
      await cardApi.completeCard(props.instance.callsignId, cardId.value, {
        version: content.data.value.version,
        method: method.value,
        notificationEmail: notificationEligible.value
          ? notificationEmail.value.trim() || null
          : null,
      }),
    )
    confirmVisible.value = false
    await loadActions()
    Toast.success('已确认完成制卡。')
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value =
      failure.status === 409
        ? `${failure.message} 当前核对内容已保留，请重新读取后再核对。`
        : failure.message
    needsReload.value = true
    confirmVisible.value = false
    if (failure.forbidden) emit('access-denied', failure)
    else if (failure.status === undefined || failure.status >= 500) await loadStatus()
  } finally {
    completing.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="load" />
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      title="请核对操作结果"
      :description="error"
      role="alert"
    >
      <template #actions>
        <VButton :disabled="busy || loading" @click="load">重新读取并核对</VButton>
      </template>
    </VAlert>
    <template v-if="status.data.value">
      <AuditPendingNotice
        :pending="status.data.value.auditPending"
        :retrying="retrying"
        :can-retry="
          instance.permissions.p03AuditRecovery && !busy && !noteDirty && !handoverDirty && !loading
        "
        @retry="retryAudit"
      />
      <VCard title="卡片状态">
        <CardStatusDetails :card="status.data.value" />
      </VCard>
    </template>
    <CardNotePanel
      v-if="content.data.value || noteDirty || noteBusy"
      :instance="instance"
      :card-id="cardId"
      :card-version="status.data.value?.version"
      :actions="actions.data.value"
      :disabled="
        retrying ||
        completing ||
        lifecycleBusy ||
        handoverBusy ||
        loading ||
        needsReload ||
        !content.data.value
      "
      :refresh-token="deliveryRevision"
      @dirty="noteDirty = $event"
      @busy="noteBusy = $event"
      @saved="load"
      @refresh="load"
      @access-denied="emit('access-denied', $event)"
    />
    <RequestState :loading="content.loading.value" :failure="content.failure.value" @retry="load" />
    <template v-if="content.data.value">
      <VAlert
        v-if="needsReload"
        :closable="false"
        type="warning"
        title="以下仍是上次核对的卡片内容"
        description="请重新读取实际记录后再核对；当前不允许继续编辑或确认完成制卡。"
      />
      <VAlert
        v-else-if="!instance.permissions.canContinueCards"
        :closable="false"
        type="info"
        title="当前业务无操作权限"
        description="可以查看卡片内容，不能编辑或确认完成制卡。"
      />
      <VAlert
        v-if="preissuedBlank"
        type="info"
        :closable="false"
        title="预制待发：尚未绑定对方资料"
        description="此卡已分配卡号并占用库存。请在预制与发卡页面填写对方呼号和活动，实际发卡后一次提交。"
      >
        <template #actions>
          <VButton
            :disabled="!instance.permissions.canContinueCards || busy"
            :route="{
              name: 'QslPreissuedCards',
              query: { callsignId: instance.callsignId, cardId },
            }"
            >填写发卡资料</VButton
          >
        </template>
      </VAlert>
      <CardSnapshotDetails :card="content.data.value" />
      <CardReceivedLinks
        :callsign-id="instance.callsignId"
        :card-id="cardId"
        :refresh-token="deliveryRevision"
        :disabled="busy || noteDirty || handoverDirty"
        :can-match="!preissuedBlank && instance.permissions.p03Operate && !instance.blocked"
        @changed="load"
      />
      <div
        v-if="
          !preissuedBlank &&
          instance.permissions.canContinueCards &&
          (cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version) ||
            cardActionAllowed(actions.data.value, 'EDIT', status.data.value?.version))
        "
        class="qsl-flex qsl-flex-wrap qsl-gap-3"
      >
        <VButton
          v-if="cardActionAllowed(actions.data.value, 'COMPLETE', status.data.value?.version)"
          type="secondary"
          :disabled="!canAct"
          @click="openConfirmation"
          >确认完成制卡</VButton
        >
        <VButton
          v-if="cardActionAllowed(actions.data.value, 'EDIT', status.data.value?.version)"
          :disabled="!canAct"
          :route="{
            name: 'QslCardEdit',
            params: { cardId },
            query: { callsignId: instance.callsignId, ...cardListQuery(route.query) },
          }"
          >编辑卡片内容</VButton
        >
      </div>
      <p v-else-if="status.data.value?.stage === 'MADE'" class="qsl-text-xs qsl-text-gray-500">
        已确认完成制卡，当前内容只读。
      </p>
    </template>
    <VCard
      v-if="
        status.data.value &&
        (actions.loading.value ||
          actions.failure.value ||
          actions.data.value?.blocking ||
          (actions.data.value && actions.data.value.version !== status.data.value.version))
      "
      title="可用操作"
    >
      <RequestState
        :loading="actions.loading.value"
        :failure="actions.failure.value"
        @retry="loadActions"
      />
      <VAlert
        v-if="actions.data.value && actions.data.value.version !== status.data.value.version"
        :closable="false"
        type="warning"
        title="卡片状态已变化"
        description="请重新读取并核对当前卡片后再操作。"
      >
        <template #actions
          ><VButton :disabled="busy || loading" @click="load">重新读取并核对</VButton></template
        >
      </VAlert>
      <p v-if="actions.data.value?.blocking" class="qsl-text-sm qsl-text-gray-600">
        {{ actions.data.value.blocking }}
      </p>
    </VCard>
    <CardLifecycleActions
      v-if="status.data.value"
      :instance="instance"
      :card="status.data.value"
      :actions="actions.data.value"
      :disabled="
        !instance.permissions.canContinueCards ||
        busy ||
        noteDirty ||
        loading ||
        needsReload ||
        actions.data.value?.version !== status.data.value.version
      "
      @refresh="refreshLifecycle"
      @busy="lifecycleBusy = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <CardHandoverPanel
      v-if="content.data.value?.eyeball && !preissuedBlank"
      :instance="instance"
      :card="content.data.value"
      :actions="actions.data.value"
      :disabled="!canAct"
      @busy="handoverBusy = $event"
      @dirty="handoverDirty = $event"
      @refresh="refreshHandover"
      @access-denied="emit('access-denied', $event)"
    />
    <CardDelivery
      v-if="status.data.value"
      :instance="instance"
      :card="status.data.value"
      :actions="actions.data.value"
      :refresh-token="deliveryRevision"
      :disabled="!canAct || handoverDirty"
      @refresh="refreshLifecycle"
      @busy="postalBusy = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <PaperMailPanel
      v-if="content.data.value && instance.permissions.canContinueCards"
      :callsign-id="instance.callsignId"
      :source-id="cardId"
      :refresh-token="deliveryRevision"
      :disabled="busy || noteDirty || handoverDirty"
      @access-denied="emit('access-denied', $event)"
    />
    <AuditObjectPanel
      v-if="content.data.value"
      :callsign-id="instance.callsignId"
      resource="Card"
      :object-id="cardId"
      :can-read="instance.permissions.readAudit"
    />
    <VButton
      :disabled="busy"
      :route="{
        name: eyeballPage ? 'QslEyeballProduction' : 'QslCardRecords',
        query: { callsignId: instance.callsignId, ...cardListQuery(route.query) },
      }"
      >{{ eyeballPage ? '返回眼球卡制卡' : '返回卡片记录' }}</VButton
    >
    <VModal
      v-if="confirmVisible && content.data.value"
      title="确认完成制卡"
      :width="540"
      :mount-to-body="true"
      :layer-closable="false"
      @close="closeConfirmation"
    >
      <div class="qsl-space-y-4">
        <p class="qsl-text-sm qsl-text-gray-700">
          请先核对本页内容并完成实物制作。确认后卡片记为已制卡，当前内容变为只读；不会再次占用库存。
        </p>
        <p class="qsl-break-all qsl-text-xs qsl-text-gray-500">{{ content.data.value.cardId }}</p>
        <FormKit
          v-model="method"
          type="select"
          label="实际制作方式 *"
          placeholder="请选择制作方式"
          :options="[
            { label: '手写', value: 'HANDWRITTEN' },
            { label: '外部打印', value: 'EXTERNAL_PRINT' },
          ]"
          :disabled="busy"
          :delay="0"
          help="按已完成的实际制作方式选择。"
        />
        <PaperMailEmailField
          v-if="notificationEligible"
          v-model="notificationEmail"
          v-model:confirmed="emailConfirmed"
          :recipient-callsign="notificationCall"
          @busy="emailLookupBusy = $event"
          :disabled="busy"
          @access-denied="emit('access-denied', $event)"
        />
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            type="secondary"
            :loading="completing"
            :disabled="!method || !canAct || !emailReady"
            @click="complete"
            >已制作，确认完成</VButton
          >
          <VButton :disabled="busy" @click="closeConfirmation">取消</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
