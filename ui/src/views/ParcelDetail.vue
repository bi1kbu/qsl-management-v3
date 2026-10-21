<script setup lang="ts">
import {
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VModal,
} from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { parcelApi, type Parcel, type ParcelSummary } from '../parcel-api'
import { parcelCanOperate, parcelReturnPending, parcelStageText } from '../parcel-presentation'
import ParcelReturnActions from '../components/ParcelReturnActions.vue'
import { emptyPostalContact, postalContact } from '../parcel-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import PostalContactFields from '../components/PostalContactFields.vue'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const parcelId = computed(() => String(route.params.parcelId))
const content = useScopedRequest<Parcel>()
const status = useScopedRequest<ParcelSummary>()
const { timeZone } = useTimeDisplay()
const busy = ref(false)
const returning = ref(false)
const anyBusy = computed(() => busy.value || returning.value)
const retrying = ref(false)
const error = ref('')
const needsReload = ref(false)
const editing = ref(false)
const contact = ref(emptyPostalContact())
const confirmVisible = ref(false)
const method = ref('')
const trackingNumber = ref('')
const receiptLink = ref('')
const loading = computed(() => content.loading.value || status.loading.value)
const canAct = computed(
  () =>
    props.instance.permissions.p03Operate &&
    !anyBusy.value &&
    !loading.value &&
    !needsReload.value &&
    !!content.data.value &&
    !!status.data.value &&
    content.data.value.version === status.data.value.version &&
    parcelCanOperate(status.data.value),
)
const canReadLink = computed(
  () =>
    props.instance.permissions.readReceiptLink &&
    !anyBusy.value &&
    !loading.value &&
    !needsReload.value &&
    !!status.data.value &&
    parcelCanOperate(status.data.value),
)
const dirty = computed(
  () =>
    editing.value &&
    !!content.data.value &&
    JSON.stringify(postalContact(contact.value)) !==
      JSON.stringify(postalContact(content.data.value)),
)
useUnsavedForm(dirty, anyBusy)

function accept(parcel: Parcel) {
  content.data.value = parcel
  status.data.value = parcel
  contact.value = postalContact(parcel)
  needsReload.value = false
}

const loadStatus = () =>
  status.run(() => parcelApi.status(props.instance.callsignId, parcelId.value))
async function load() {
  editing.value = false
  confirmVisible.value = false
  receiptLink.value = ''
  error.value = ''
  content.clear()
  if (await loadStatus()) {
    const result = await content.run(() => parcelApi.get(props.instance.callsignId, parcelId.value))
    if (result) accept(result)
  }
}
async function refreshLifecycle(failure?: RequestFailure) {
  await load()
  if (failure) error.value = failure.message
}
watch(parcelId, load, { immediate: true })
watch([content.failure, status.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})

async function failed(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  needsReload.value = true
  receiptLink.value = ''
  if (failure.forbidden) emit('access-denied', failure)
  else if (failure.status === undefined || failure.status >= 500) await loadStatus()
}

async function saveContact() {
  if (!canAct.value || !content.data.value || content.data.value.dispatch) return
  busy.value = true
  error.value = ''
  try {
    accept(
      await parcelApi.edit(props.instance.callsignId, parcelId.value, {
        version: content.data.value.version,
        ...postalContact(contact.value),
      }),
    )
    editing.value = false
    Toast.success('已保存本次收件资料。')
  } catch (cause) {
    await failed(cause)
  } finally {
    busy.value = false
  }
}

function openDispatch() {
  if (!canAct.value || content.data.value?.dispatch) return
  method.value = ''
  trackingNumber.value = ''
  confirmVisible.value = true
}

function openEdit() {
  if (!canAct.value || !content.data.value) return
  contact.value = postalContact(content.data.value)
  editing.value = true
}

async function dispatch() {
  if (!canAct.value || !content.data.value || !method.value.trim()) return
  busy.value = true
  error.value = ''
  try {
    accept(
      await parcelApi.dispatch(props.instance.callsignId, parcelId.value, {
        version: content.data.value.version,
        method: method.value,
        trackingNumber: trackingNumber.value || null,
      }),
    )
    confirmVisible.value = false
    Toast.success('已记录人工投递。')
  } catch (cause) {
    confirmVisible.value = false
    await failed(cause)
  } finally {
    busy.value = false
  }
}

async function retryAudit() {
  if (anyBusy.value || !props.instance.permissions.p03AuditRecovery) return
  busy.value = true
  retrying.value = true
  try {
    status.data.value = await parcelApi.retryAudit(props.instance.callsignId, parcelId.value)
    await load()
    Toast.success('审计已补记。')
  } catch (cause) {
    await failed(cause)
  } finally {
    busy.value = false
    retrying.value = false
  }
}

async function showLink() {
  if (!canReadLink.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await parcelApi.link(props.instance.callsignId, parcelId.value)
    receiptLink.value = new URL(result.path, window.location.origin).href
  } catch (cause) {
    await failed(cause)
  } finally {
    busy.value = false
  }
}

async function copyLink() {
  try {
    await navigator.clipboard.writeText(receiptLink.value)
    Toast.success('确认链接已复制。')
  } catch {
    Toast.warning('浏览器未允许复制，请从下方文本框手动复制链接。')
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState
      :loading="loading"
      :failure="status.failure.value || content.failure.value"
      @retry="load"
    />
    <VAlert v-if="error" :closable="false" type="error" title="请核对操作结果" :description="error">
      <template #actions
        ><VButton :disabled="anyBusy" @click="load">重新读取并核对</VButton></template
      >
    </VAlert>
    <template v-if="status.data.value">
      <AuditPendingNotice
        :pending="status.data.value.auditPending"
        :retrying="retrying"
        :can-retry="instance.permissions.p03AuditRecovery && !anyBusy && !loading"
        @retry="retryAudit"
      />
      <VCard title="包裹状态">
        <VDescription>
          <VDescriptionItem label="包裹编号" :content="parcelId" />
          <VDescriptionItem label="投递状态" :content="parcelStageText(status.data.value)" />
          <VDescriptionItem label="路线" content="直邮" />
          <template v-if="status.data.value.dispatch">
            <VDescriptionItem label="投递方式" :content="status.data.value.dispatch.method" />
            <VDescriptionItem
              label="单号"
              :content="status.data.value.dispatch.trackingNumber || '未记录'"
            />
            <VDescriptionItem label="确认投递人员" :content="status.data.value.dispatch.actor" />
            <VDescriptionItem
              label="确认投递时间"
              :content="displayTimeText(displayInstant(status.data.value.dispatch.at, timeZone))"
            />
          </template>
        </VDescription>
      </VCard>
      <VCard v-if="status.data.value.returnTask" title="退回历史">
        <VDescription>
          <VDescriptionItem
            label="结果"
            :content="status.data.value.returnTask.completed ? '已退回制卡' : '退回未完成'"
          />
          <VDescriptionItem label="办理人" :content="status.data.value.returnTask.actor" />
          <VDescriptionItem
            label="开始时间"
            :content="displayTimeText(displayInstant(status.data.value.returnTask.at, timeZone))"
          />
          <VDescriptionItem label="原卡片编号" :content="status.data.value.returnTask.cardId" />
        </VDescription>
        <VButton
          class="qsl-mt-3"
          :route="{
            name: 'QslCardDetail',
            params: { cardId: status.data.value.returnTask.cardId },
            query: { callsignId: instance.callsignId },
          }"
          >查看退回卡片</VButton
        >
      </VCard>
      <VCard
        v-for="group in status.data.value.groups"
        :key="group.groupId"
        :title="`收件确认 · ${group.recipientCallsign}`"
      >
        <VDescription>
          <VDescriptionItem label="发起呼号" :content="group.senderCallsign" />
          <VDescriptionItem label="最终接收主呼号" :content="group.recipientCallsign" />
          <VDescriptionItem
            label="收件结果"
            :content="
              status.data.value.terminated || parcelReturnPending(status.data.value)
                ? '不适用'
                : group.receipt
                  ? '已确认收到'
                  : '未确认收到'
            "
          />
          <VDescriptionItem
            v-if="group.receipt"
            label="确认时间"
            :content="displayTimeText(displayInstant(group.receipt.at, timeZone))"
          />
        </VDescription>
        <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-for="cardId in group.cardIds"
            :key="cardId"
            size="sm"
            :route="{
              name: 'QslCardDetail',
              params: { cardId },
              query: { callsignId: instance.callsignId },
            }"
            >查看卡片内容</VButton
          >
        </div>
      </VCard>
    </template>
    <VCard v-if="content.data.value" title="本次收件资料">
      <form v-if="editing" @submit.prevent="saveContact">
        <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
          请保存或取消收件资料编辑后，再办理卡片退回。
        </p>
        <PostalContactFields v-model="contact" :disabled="busy || needsReload" />
        <div class="qsl-flex qsl-gap-2">
          <VButton
            type="secondary"
            :disabled="!canAct || !dirty"
            :loading="busy"
            @click="saveContact"
            >保存资料</VButton
          >
          <VButton :disabled="anyBusy" @click="editing = false">取消编辑</VButton>
        </div>
      </form>
      <template v-else>
        <VDescription>
          <VDescriptionItem label="收件人" :content="content.data.value.recipient" />
          <VDescriptionItem label="通信地址"
            ><span class="qsl-whitespace-pre-wrap">{{
              content.data.value.address
            }}</span></VDescriptionItem
          >
          <VDescriptionItem label="邮编" :content="content.data.value.postalCode || '未记录'" />
          <VDescriptionItem label="国家/地区" :content="content.data.value.country || '未记录'" />
          <VDescriptionItem label="电话" :content="content.data.value.phone || '未记录'" />
          <VDescriptionItem label="邮箱" :content="content.data.value.email || '未记录'" />
        </VDescription>
        <div
          v-if="
            !content.data.value.dispatch &&
            instance.permissions.p03Operate &&
            !content.data.value.terminated &&
            !parcelReturnPending(content.data.value)
          "
          class="qsl-mt-4 qsl-flex qsl-gap-2"
        >
          <VButton :disabled="!canAct" @click="openEdit">编辑收件资料</VButton>
          <VButton type="secondary" :disabled="!canAct" @click="openDispatch">确认完成投递</VButton>
        </div>
      </template>
    </VCard>
    <ParcelReturnActions
      v-if="status.data.value"
      :instance="instance"
      :parcel="status.data.value"
      :disabled="!instance.permissions.p03Operate || anyBusy || loading || needsReload || editing"
      @busy="returning = $event"
      @refresh="refreshLifecycle"
      @access-denied="emit('access-denied', $event)"
    />
    <VCard
      v-if="
        status.data.value?.dispatch &&
        instance.permissions.readReceiptLink &&
        parcelCanOperate(status.data.value)
      "
      title="收件确认链接"
    >
      <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
        请将此链接提供给最终收卡人，由对方实际收到本次全部卡片后主动确认。
      </p>
      <VButton :disabled="!canReadLink" @click="showLink">获取本次确认链接</VButton>
      <div v-if="receiptLink" class="qsl-mt-3 qsl-space-y-2">
        <FormKit type="textarea" label="专属确认链接" :model-value="receiptLink" readonly />
        <VButton @click="copyLink">复制链接</VButton>
      </div>
    </VCard>
    <VButton
      :disabled="anyBusy"
      :route="{
        name: 'QslParcels',
        query: {
          callsignId: instance.callsignId,
          page: route.query.page,
          ...(route.query.pending === 'true' ? { pending: 'true' } : {}),
        },
      }"
      >返回包裹投递</VButton
    >
    <VModal
      v-if="confirmVisible"
      title="确认完成投递"
      :width="540"
      :mount-to-body="true"
      :layer-closable="false"
      @close="!busy && (confirmVisible = false)"
    >
      <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-700">
        请确认已按本页收件资料实际交寄。确认后保留本次投递事实，收件资料不再编辑。
      </p>
      <FormKit
        v-model="method"
        type="text"
        label="实际投递方式 *"
        placeholder="例如：中国邮政挂号信"
        maxlength="100"
        :delay="0"
        :disabled="anyBusy"
      />
      <FormKit
        v-model="trackingNumber"
        type="text"
        label="单号（选填）"
        maxlength="200"
        :delay="0"
        :disabled="anyBusy"
      />
      <template #footer>
        <div class="qsl-flex qsl-gap-3">
          <VButton
            type="secondary"
            :disabled="!canAct || !method.trim()"
            :loading="busy"
            @click="dispatch"
            >已实际交寄，确认投递</VButton
          >
          <VButton :disabled="anyBusy" @click="confirmVisible = false">取消</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
