<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
} from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import {
  receivedApi,
  type ReceivedCreate,
  type ReceivedItem,
  type ReceivedSummary,
} from '../received-api'
import {
  emptyReceivedForm,
  receivedFields,
  receivedFormErrors,
  receivedToForm,
  receivedSummary,
  receivedCreateMustKeepOriginal,
} from '../received-form'
import {
  receivedImageDrafts,
  receivedImageInputs,
  type ReceivedImageDraft,
} from '../received-images'
import { receivedListQuery } from '../received-navigation'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useLiveUtcFields } from '../use-live-utc-fields'
import { createSubmission } from '../submission'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ReceivedFacts from '../components/ReceivedFacts.vue'
import ReceivedFieldsForm from '../components/ReceivedFieldsForm.vue'
import PaperMailEmailField from '../components/PaperMailEmailField.vue'
import PaperMailPanel from '../components/PaperMailPanel.vue'
import LiveUtcFieldsSwitch from '../components/LiveUtcFieldsSwitch.vue'
import ReceivedImageDetails from '../components/ReceivedImageDetails.vue'
import ReceivedImagesEditor from '../components/ReceivedImagesEditor.vue'
import RequestState from '../components/RequestState.vue'
import ReceivedCardLinks from '../components/ReceivedCardLinks.vue'
import ReceivedEyeballReplyForm from '../components/ReceivedEyeballReplyForm.vue'
import {
  commandMustKeepOriginal,
  receivedCardApi,
  type EyeballReplyDraft,
  type EyeballReplyInput,
} from '../received-card-api'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const id = computed(() =>
  typeof route.params.receivedId === 'string' ? route.params.receivedId : '',
)
const content = useScopedRequest<ReceivedItem>()
const status = useScopedRequest<ReceivedSummary>()
const form = ref(emptyReceivedForm())
const notificationEmail = ref('')
const emailConfirmed = ref(false)
const emailLookupBusy = ref(false)
const notificationEligible = computed(
  () =>
    (form.value.kind === 'QSL' && form.value.source !== 'OFFLINE_EYEBALL') ||
    (form.value.kind === 'EYEBALL' && form.value.source === 'ONLINE_EYEBALL'),
)
const emailReady = computed(
  () =>
    !!id.value ||
    (!emailLookupBusy.value &&
      (!notificationEligible.value || !notificationEmail.value.trim() || emailConfirmed.value)),
)
const images = ref<ReceivedImageDraft[]>([])
const body = computed(() => ({
  fields: receivedFields(form.value),
  images: receivedImageInputs(images.value),
}))
const pendingCreate = ref<ReceivedCreate>()
const uncertainCreate = ref(false)
const saving = ref(false)
const deleting = ref(false)
const retrying = ref(false)
const linkBusy = ref(false)
const linkDirty = ref(false)
const associationAvailable = ref(false)
const associationRevision = ref(0)
const eyeReplyVisible = ref(false)
const eyeReplyDirty = ref(false)
const eyeReplySaving = ref(false)
const eyeReplyPending = ref<EyeballReplyInput>()
const eyeReplyUncertain = ref(false)
const eyeReplySubmission = createSubmission()
const busy = computed(
  () => saving.value || deleting.value || retrying.value || linkBusy.value || eyeReplySaving.value,
)
const editing = ref(!id.value)
const needsReload = ref(false)
const error = ref('')
const submission = createSubmission()
const { timeZone } = useTimeDisplay()
const loading = computed(() => content.loading.value || status.loading.value)
const canWrite = computed(
  () =>
    props.instance.permissions.p03Operate &&
    !busy.value &&
    !loading.value &&
    !needsReload.value &&
    !status.data.value?.auditPending &&
    !status.data.value?.softDeleted &&
    !linkDirty.value &&
    !eyeReplyDirty.value &&
    !eyeReplyPending.value &&
    !eyeReplyVisible.value,
)
const fieldsDisabled = computed(() => !canWrite.value || !!pendingCreate.value)
const liveTime = useLiveUtcFields(
  () => ({ date: form.value.receivedDate }),
  (date) => (form.value.receivedDate = date),
  () => !id.value && editing.value && !fieldsDisabled.value && !props.instance.blocked,
)
const draftBody = () =>
  JSON.stringify({
    ...body.value,
    ...(!id.value && notificationEligible.value
      ? { notificationEmail: notificationEmail.value.trim() || null }
      : {}),
    fields: receivedFields({ ...form.value, receivedDate: liveTime.draftFields().date ?? '' }),
  })
const baseline = ref(draftBody())
const dirty = computed(() => !!pendingCreate.value || draftBody() !== baseline.value)
useUnsavedForm(
  computed(() => dirty.value || linkDirty.value || eyeReplyDirty.value || !!eyeReplyPending.value),
  busy,
)
watch([content.failure, status.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
let revision = 0
onScopeDispose(() => revision++)
function accept(value: ReceivedItem) {
  content.data.value = value
  status.data.value = receivedSummary(value)
  form.value = receivedToForm(value.fields)
  images.value = receivedImageDrafts(value.images)
  baseline.value = draftBody()
  pendingCreate.value = undefined
  uncertainCreate.value = false
  needsReload.value = false
  editing.value = false
  associationRevision.value++
}
async function load() {
  const current = ++revision
  const scope = props.instance.callsignId
  const receivedId = id.value
  error.value = ''
  content.clear()
  status.clear()
  if (!receivedId) {
    form.value = emptyReceivedForm()
    notificationEmail.value = ''
    emailConfirmed.value = false
    images.value = []
    pendingCreate.value = undefined
    uncertainCreate.value = false
    editing.value = true
    needsReload.value = false
    liveTime.reset()
    baseline.value = draftBody()
    return
  }
  editing.value = false
  const summary = await status.run(() => receivedApi.status(scope, receivedId))
  if (current !== revision || !summary) return
  const value = await content.run(() => receivedApi.get(scope, receivedId))
  if (current !== revision) return
  if (value) accept(value)
}
watch([id, () => props.instance.callsignId], load, { immediate: true })
function reload() {
  if (busy.value || (!id.value && pendingCreate.value)) return
  if (dirty.value)
    Dialog.warning({
      title: '重新读取已保存实物？',
      description: '将以服务器当前记录替换未保存输入，请先保留需要核对的内容。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  else void load()
}
async function handleFailure(cause: unknown, creating = false) {
  const failure = writeFailure(cause)
  error.value = failure.message
  if (creating) {
    uncertainCreate.value = receivedCreateMustKeepOriginal(uncertainCreate.value, failure.status)
    if (!uncertainCreate.value) {
      pendingCreate.value = undefined
      submission.reset()
    } else error.value += ' 填写的内容已保留。恢复操作后，请先核对本次登记结果，以免重复登记。'
    // 未知创建结果必须保留原请求，即使后一次权限检查失败也不能将其当成未写入。
    if (failure.forbidden && !uncertainCreate.value) emit('access-denied', failure)
    return
  }
  needsReload.value =
    failure.status === 409 || failure.status === undefined || (failure.status ?? 0) >= 500
  if (failure.forbidden) emit('access-denied', failure)
  else if (needsReload.value && id.value)
    await status.run(() => receivedApi.status(props.instance.callsignId, id.value))
}
async function save() {
  if (!canWrite.value || !emailReady.value) return
  if (!pendingCreate.value) {
    liveTime.update()
    const errors = receivedFormErrors(form.value)
    if (errors.length) {
      error.value = errors.join(' ')
      return
    }
  }
  liveTime.pause()
  saving.value = true
  error.value = ''
  const creating = !id.value
  try {
    let value: ReceivedItem
    if (creating) {
      if (!pendingCreate.value) {
        const input = {
          fields: { ...body.value.fields },
          images: body.value.images.map((image) => ({ ...image })),
          notificationEmail: notificationEligible.value
            ? notificationEmail.value.trim() || null
            : null,
        }
        pendingCreate.value = { ...input, requestId: submission.forBody(input) }
      }
      value = await receivedApi.create(props.instance.callsignId, pendingCreate.value)
    } else {
      if (!content.data.value) return
      value = await receivedApi.edit(props.instance.callsignId, id.value, {
        ...body.value,
        version: content.data.value.version,
      })
    }
    accept(value)
    if (value.matchFailure) {
      Toast.warning('收到实物已登记。自动匹配未完成，请在关联区继续匹配。')
    } else {
      Toast.success('收到实物已保存')
    }
    saving.value = false
    if (creating)
      await router.replace({
        name: 'QslReceivedDetail',
        params: { receivedId: value.id },
        query: { callsignId: props.instance.callsignId },
      })
  } catch (cause) {
    await handleFailure(cause, creating)
  } finally {
    saving.value = false
  }
}
function cancelEdit() {
  const reset = () => {
    if (content.data.value) accept(content.data.value)
  }
  if (dirty.value)
    Dialog.warning({
      title: '放弃本次实物更正？',
      description: '当前未保存的资料与图片调整将丢弃，已保存的实物和历史图片保留。',
      confirmText: '放弃更正',
      cancelText: '继续编辑',
      showCancel: true,
      onConfirm: reset,
    })
  else reset()
}
async function retryAudit() {
  if (busy.value || loading.value || !id.value || !props.instance.permissions.p03AuditRecovery)
    return
  retrying.value = true
  error.value = ''
  try {
    status.data.value = await receivedApi.retryAudit(props.instance.callsignId, id.value)
    Toast.success('审计已补记。')
    if (dirty.value) {
      needsReload.value = true
      error.value = '输入已保留。请重新读取实际实物记录并核对后再继续。'
    } else await load()
  } catch (cause) {
    await handleFailure(cause)
  } finally {
    retrying.value = false
  }
}
function confirmDelete() {
  if (
    !props.instance.permissions.p03Manage ||
    !status.data.value ||
    status.data.value.softDeleted ||
    status.data.value.auditPending ||
    busy.value ||
    loading.value ||
    dirty.value ||
    linkDirty.value ||
    eyeReplyDirty.value ||
    eyeReplyPending.value ||
    needsReload.value
  )
    return
  Dialog.warning({
    title: '删除这件收到实物？',
    description:
      '记录将进入已删除列表，不提供恢复或更正。编号和历史图片引用保留，附件不会删除，库存不变。',
    confirmText: '确认删除',
    confirmType: 'danger',
    cancelText: '取消',
    showCancel: true,
    onConfirm: softDelete,
  })
}
async function softDelete() {
  if (!status.data.value || !props.instance.permissions.p03Manage) return
  deleting.value = true
  try {
    status.data.value = await receivedApi.softDelete(
      props.instance.callsignId,
      id.value,
      status.data.value.version,
    )
    Toast.success('收到实物已删除。')
    await load()
  } catch (cause) {
    await handleFailure(cause)
  } finally {
    deleting.value = false
  }
}
async function replyEyeball(draft?: EyeballReplyDraft) {
  if (busy.value || !content.data.value || !props.instance.permissions.p03Operate) return
  if (!eyeReplyPending.value) {
    if (!draft || !associationAvailable.value) return
    const input = {
      cardDesignId: draft.design.cardDesignId,
      designVersion: draft.design.version,
      receivedVersion: content.data.value.version,
      kind: draft.kind,
      fields: { ...draft.fields },
      occasion: draft.occasion,
      reason: draft.reason,
    }
    eyeReplyPending.value = { ...input, requestId: eyeReplySubmission.forBody(input) }
  }
  eyeReplySaving.value = true
  error.value = ''
  try {
    const card = await receivedCardApi.replyEyeball(
      props.instance.callsignId,
      id.value,
      eyeReplyPending.value,
    )
    eyeReplyPending.value = undefined
    eyeReplyUncertain.value = false
    eyeReplyDirty.value = false
    eyeReplySaving.value = false
    Toast.success('眼球回卡已创建并关联此实物，占用一张库存。')
    await router.push({
      name: 'QslCardDetail',
      params: { cardId: card.cardId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    eyeReplyUncertain.value = commandMustKeepOriginal(eyeReplyUncertain.value, failure.status)
    if (!eyeReplyUncertain.value) {
      eyeReplyPending.value = undefined
      eyeReplySubmission.reset()
    }
    if (failure.forbidden && !eyeReplyUncertain.value) emit('access-denied', failure)
  } finally {
    eyeReplySaving.value = false
  }
}
function cancelEyeReply() {
  if (busy.value || eyeReplyPending.value) return
  const cancel = () => {
    eyeReplyVisible.value = false
    eyeReplyDirty.value = false
  }
  if (eyeReplyDirty.value)
    Dialog.warning({
      title: '放弃本次眼球回卡输入？',
      description: '尚未创建卡片，当前输入将丢弃。',
      confirmText: '放弃输入',
      cancelText: '继续填写',
      showCancel: true,
      onConfirm: cancel,
    })
  else cancel()
}
</script>
<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="reload" />
    <RequestState
      :loading="content.loading.value"
      :failure="content.failure.value"
      @retry="reload"
    />
    <VAlert
      v-if="error"
      type="error"
      :closable="false"
      title="请核对保存结果"
      :description="error"
    />
    <VAlert
      v-if="pendingCreate"
      type="warning"
      :closable="false"
      title="原创建请求已保留"
      description="上次登记的结果尚未确认。请在恢复操作后核对原登记，以免重复登记。"
    />
    <VAlert
      v-if="needsReload"
      type="warning"
      :closable="false"
      title="输入已保留，请重新读取实际记录后再继续"
      ><template #actions
        ><VButton :disabled="busy || loading" @click="reload">重新读取并核对</VButton></template
      ></VAlert
    >
    <AuditPendingNotice
      v-if="status.data.value"
      :pending="status.data.value.auditPending"
      :retrying="retrying"
      :can-retry="instance.permissions.p03AuditRecovery && !busy && !loading"
      @retry="retryAudit"
    />
    <VAlert
      v-if="!instance.permissions.p03Operate"
      type="info"
      :closable="false"
      title="当前业务无操作权限"
      description="可以查看有权访问的实物，不能登记或更正。"
    />
    <VAlert
      v-if="status.data.value?.softDeleted"
      type="info"
      :closable="false"
      title="此件实物已删除"
      description="编号和图片历史保留，不提供更正或恢复；不会自动删除附件。"
    />
    <VCard v-if="status.data.value" title="实物编号与办理记录">
      <VDescription>
        <VDescriptionItem label="实物编号（固定）" :content="status.data.value.number" />
        <VDescriptionItem
          label="状态"
          :content="status.data.value.softDeleted ? '已删除' : '正常记录'"
        />
        <VDescriptionItem
          label="创建"
          :content="`${status.data.value.createdBy ?? '未记录'} · ${status.data.value.createdAt ? displayTimeText(displayInstant(status.data.value.createdAt, timeZone)) : '未记录'}`"
        />
        <VDescriptionItem
          label="最近修改"
          :content="`${status.data.value.updatedBy ?? '未记录'} · ${status.data.value.updatedAt ? displayTimeText(displayInstant(status.data.value.updatedAt, timeZone)) : '未记录'}`"
        />
      </VDescription>
    </VCard>
    <form
      v-if="editing && (!id || content.data.value)"
      class="qsl-space-y-4"
      novalidate
      @submit.prevent="save"
    >
      <VCard :title="id ? '更正收到实物' : '登记收到实物'">
        <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
          逐件保存后由本实例分配固定编号。收到日期只保留UTC日期，不补出时间，也不随显示时区换算；登记不会创建我方卡片或占用库存。
        </p>
        <LiveUtcFieldsSwitch
          v-if="!id"
          date-only
          :following="liveTime.following.value"
          :paused="liveTime.paused.value"
          :disabled="fieldsDisabled"
          @change="liveTime.setFollowing"
        />
        <ReceivedFieldsForm v-model="form" :disabled="fieldsDisabled" />
        <PaperMailEmailField
          v-if="!id && notificationEligible"
          v-model="notificationEmail"
          v-model:confirmed="emailConfirmed"
          :recipient-callsign="form.call"
          @busy="emailLookupBusy = $event"
          :disabled="fieldsDisabled"
          @access-denied="emit('access-denied', $event)"
        />
      </VCard>
      <ReceivedImagesEditor
        v-model="images"
        :disabled="fieldsDisabled"
        :references="content.data.value?.images ?? []"
      />
      <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
        <VButton
          v-if="instance.permissions.p03Operate"
          type="secondary"
          :loading="saving"
          :disabled="!canWrite || (!dirty && !!id) || !emailReady"
          @click="save"
          >{{ pendingCreate ? '重试原创建请求' : id ? '保存实物更正' : '保存收到实物' }}</VButton
        >
        <VButton v-if="id" :disabled="busy || loading" @click="cancelEdit">取消更正</VButton>
      </div>
    </form>
    <template v-else-if="content.data.value">
      <VCard title="收到实物资料"
        ><ReceivedFacts :fields="receivedToForm(content.data.value.fields)"
      /></VCard>
      <ReceivedImageDetails :images="content.data.value.images" />
      <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
        <VButton
          v-if="instance.permissions.p03Operate && !status.data.value?.softDeleted"
          :disabled="!canWrite"
          @click="editing = true"
          >更正实物资料</VButton
        >
        <VButton
          v-if="instance.permissions.p03Manage && !status.data.value?.softDeleted"
          type="danger"
          :disabled="busy || loading || needsReload || status.data.value?.auditPending"
          @click="confirmDelete"
          >删除实物</VButton
        >
      </div>
    </template>
    <ReceivedImageDetails
      v-if="content.data.value"
      :images="content.data.value.imageHistory"
      :history="true"
    />
    <PaperMailPanel
      v-if="content.data.value && !editing && instance.permissions.p03Operate && !instance.blocked"
      :callsign-id="instance.callsignId"
      :source-id="id"
      :refresh-token="associationRevision"
      :disabled="busy"
      @access-denied="emit('access-denied', $event)"
    />
    <ReceivedCardLinks
      v-if="content.data.value && !editing"
      :key="`${instance.callsignId}:${id}`"
      :instance="instance"
      :received-id="id"
      :soft-deleted="content.data.value.softDeleted"
      :disabled="
        saving ||
        deleting ||
        retrying ||
        loading ||
        needsReload ||
        eyeReplyVisible ||
        !!status.data.value?.auditPending ||
        instance.blocked
      "
      :refresh-token="associationRevision"
      @busy="linkBusy = $event"
      @dirty="linkDirty = $event"
      @available="associationAvailable = $event"
      @changed="load"
      @access-denied="emit('access-denied', $event)"
    />
    <VCard
      v-if="
        content.data.value &&
        !editing &&
        associationAvailable &&
        !content.data.value.softDeleted &&
        instance.permissions.p03Operate
      "
      title="需要创建回卡"
    >
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
        先核对已有我方卡。只有明确需要创建新卡时才回卡；创建成功占用一张库存。
      </p>
      <VButton
        :disabled="busy || linkDirty || !canWrite"
        :route="{
          name: 'QslCardCreate',
          query: {
            callsignId: instance.callsignId,
            receivedId: id,
            ...receivedListQuery(route.query),
          },
        }"
        >选择真实QSO创建QSL回卡</VButton
      >
      <VButton
        :disabled="busy || linkDirty || !canWrite || eyeReplyVisible"
        @click="eyeReplyVisible = true"
        >直接创建眼球回卡</VButton
      >
    </VCard>
    <ReceivedEyeballReplyForm
      v-if="eyeReplyVisible"
      :instance="instance"
      :disabled="
        busy ||
        loading ||
        needsReload ||
        !!status.data.value?.auditPending ||
        instance.blocked ||
        !associationAvailable
      "
      :frozen="!!eyeReplyPending"
      :saving="eyeReplySaving"
      @submit="replyEyeball"
      @dirty="eyeReplyDirty = $event"
      @access-denied="emit('access-denied', $event)"
    />
    <div v-if="eyeReplyVisible" class="qsl-flex qsl-gap-3">
      <VButton :disabled="busy || !!eyeReplyPending" @click="cancelEyeReply">取消眼球回卡</VButton
      ><VButton :disabled="busy || !!eyeReplyPending" @click="reload"
        >重新读取实物并保留回卡输入</VButton
      >
    </div>
    <VAlert
      v-if="eyeReplyPending"
      type="warning"
      :closable="false"
      title="已保留本次眼球回卡资料"
      description="眼球回卡的结果尚未确认。恢复后请点击下方按钮核对本次结果，以免重复建卡。"
      ><template #actions
        ><VButton :disabled="busy" @click="replyEyeball()">核对原眼球回卡结果</VButton></template
      ></VAlert
    >
    <AuditObjectPanel
      v-if="content.data.value"
      :callsign-id="instance.callsignId"
      resource="ReceivedItem"
      :object-id="content.data.value.id"
      :can-read="instance.permissions.readAudit"
    />
    <VButton
      :disabled="busy"
      :route="{
        name: 'QslReceivedItems',
        query: { callsignId: instance.callsignId, ...receivedListQuery(route.query) },
      }"
      >返回已收卡片</VButton
    >
  </div>
</template>
