<script setup lang="ts">
import {
  Toast,
  Dialog,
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
import { parcelApi, type Parcel, type ParcelSummary, type ParcelRoute } from '../parcel-api'
import { parcelCanOperate, parcelStageText } from '../parcel-presentation'
import ParcelMovementActions from '../components/ParcelMovementActions.vue'
import { emptyPostalContact } from '../parcel-form'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import ParcelRouteContact from '../components/ParcelRouteContact.vue'
import ParcelEmailPicker from '../components/ParcelEmailPicker.vue'
import PaperMailPanel from '../components/PaperMailPanel.vue'
import ParcelAddCards from '../components/ParcelAddCards.vue'
import { parcelListQuery } from '../parcel-navigation'
import { packingContact } from '../parcel-packing'
import RequestState from '../components/RequestState.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{
  instance?: CallsignInstance
  instances?: CallsignInstance[]
  crossInstance?: boolean
}>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const parcelId = computed(() => String(route.params.parcelId))
const scopeId = computed(() => (props.crossInstance ? undefined : props.instance?.callsignId))
const instances = computed(() => props.instances || (props.instance ? [props.instance] : []))
const content = useScopedRequest<Parcel>()
const mailRevision = ref(0)
const mailInstances = computed(() =>
  instances.value.filter(
    (item) =>
      item.permissions.canContinueCards &&
      content.data.value?.groups.some((group) => group.callsignId === item.callsignId),
  ),
)
const status = useScopedRequest<ParcelSummary>()
const { timeZone } = useTimeDisplay()
const busy = ref(false)
const returning = ref(false)
const adding = ref(false)
const addBusy = ref(false)
const addDirty = ref(false)
const addFrozen = ref(false)
const addressBusy = ref(false)
const lastParcel = ref<Parcel>()
const anyBusy = computed(() => busy.value || returning.value || addBusy.value || addressBusy.value)
const retrying = ref(false)
const error = ref('')
const needsReload = ref(false)
const editing = ref(false)
const contact = ref(emptyPostalContact())
const postalRoute = ref<ParcelRoute>('DIRECT')
const bureau = ref<{ id: string; version: number; name: string }>()
const groupEmails = ref<{ groupId: string; email: string; recipientCallsign: string }[]>([])
const editBody = computed(() => ({
  ...packingContact(
    postalRoute.value,
    contact.value,
    bureau.value?.id || null,
    bureau.value?.version ?? null,
  ),
  groupEmails: groupEmails.value.map((group) => ({
    groupId: group.groupId,
    email: group.email || null,
  })),
}))
const editBaseline = ref('')
const confirmVisible = ref(false)
const method = ref('')
const trackingNumber = ref('')
const receiptLinks = ref<Record<string, string>>({})
const loading = computed(() => content.loading.value || status.loading.value)
const canAct = computed(
  () =>
    !!status.data.value?.canManage &&
    !status.data.value.partial &&
    !anyBusy.value &&
    !loading.value &&
    !needsReload.value &&
    !!content.data.value &&
    !!status.data.value &&
    content.data.value.version === status.data.value.version &&
    parcelCanOperate(status.data.value),
)
const canDisplayReceiptNumbers = computed(
  () =>
    !!status.data.value?.dispatch &&
    (props.crossInstance || !!props.instance?.permissions.readReceiptLink) &&
    parcelCanOperate(status.data.value),
)
const canReadLink = computed(
  () =>
    (props.crossInstance || !!props.instance?.permissions.readReceiptLink) &&
    !anyBusy.value &&
    !loading.value &&
    !needsReload.value &&
    !!status.data.value &&
    parcelCanOperate(status.data.value),
)
const dirty = computed(
  () =>
    editing.value && !!content.data.value && JSON.stringify(editBody.value) !== editBaseline.value,
)
useUnsavedForm(
  computed(() => dirty.value || addDirty.value),
  anyBusy,
)

function accept(parcel: Parcel) {
  content.data.value = parcel
  status.data.value = parcel
  lastParcel.value = parcel
  mailRevision.value++
  contact.value = { ...emptyPostalContact(), ...parcel, email: '' }
  postalRoute.value = parcel.route
  bureau.value =
    parcel.bureauId && parcel.bureauVersion !== null
      ? { id: parcel.bureauId, version: parcel.bureauVersion, name: parcel.bureauName || '卡片局' }
      : undefined
  groupEmails.value = parcel.groups
    .filter((group) => group.active)
    .map((group) => ({
      groupId: group.groupId,
      recipientCallsign: group.recipientCallsign,
      email: group.email || '',
    }))
  editBaseline.value = JSON.stringify(editBody.value)
  needsReload.value = false
}

const loadStatus = () => status.run(() => parcelApi.status(scopeId.value, parcelId.value))
async function load() {
  editing.value = false
  confirmVisible.value = false
  receiptLinks.value = {}
  error.value = ''
  content.clear()
  if (await loadStatus()) {
    const result = await content.run(() => parcelApi.get(scopeId.value, parcelId.value))
    if (result) accept(result)
  }
}
function reload() {
  if (anyBusy.value) return
  if (dirty.value)
    Dialog.warning({
      title: '重新读取并放弃尚未保存的资料更改？',
      description: '将重新加载已保存的包裹资料，当前编辑内容会被替换。你选中的待追加卡片会保留。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: () => void load(),
    })
  else void load()
}
async function refreshLifecycle(failure?: RequestFailure) {
  await load()
  if (failure) error.value = failure.message
}
watch([parcelId, scopeId], load, { immediate: true })
watch([content.failure, status.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})

async function failed(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  needsReload.value = true
  receiptLinks.value = {}
  if (failure.forbidden) emit('access-denied', failure)
  else if (failure.status === undefined || failure.status >= 500) await loadStatus()
}

async function saveContact() {
  if (!canAct.value || !content.data.value || content.data.value.dispatch) return
  busy.value = true
  error.value = ''
  try {
    accept(
      await parcelApi.edit(scopeId.value, parcelId.value, {
        version: content.data.value.version,
        ...editBody.value,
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
  accept(content.data.value)
  editing.value = true
}

async function dispatch() {
  if (!canAct.value || !content.data.value || !method.value.trim()) return
  busy.value = true
  error.value = ''
  try {
    accept(
      await parcelApi.dispatch(scopeId.value, parcelId.value, {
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
  if (
    anyBusy.value ||
    status.data.value?.partial ||
    !status.data.value?.canRetryAudit ||
    dirty.value ||
    addDirty.value
  )
    return
  busy.value = true
  retrying.value = true
  try {
    status.data.value = await parcelApi.retryAudit(scopeId.value, parcelId.value)
    await load()
    Toast.success('审计已补记。')
  } catch (cause) {
    await failed(cause)
  } finally {
    busy.value = false
    retrying.value = false
  }
}

async function showLink(groupId: string) {
  if (!canReadLink.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await parcelApi.link(scopeId.value, parcelId.value, groupId)
    receiptLinks.value = {
      ...receiptLinks.value,
      [groupId]: new URL(result.path, window.location.origin).href,
    }
  } catch (cause) {
    await failed(cause)
  } finally {
    busy.value = false
  }
}

async function copyLink(groupId: string) {
  try {
    await navigator.clipboard.writeText(receiptLinks.value[groupId] || '')
    Toast.success('确认链接已复制。')
  } catch {
    Toast.warning('浏览器未允许复制，请从下方文本框手动复制链接。')
  }
}
async function copyVirtualParcelNumber(groupId: string) {
  const group = status.data.value?.groups.find((item) => item.groupId === groupId)
  if (!canReadLink.value || !status.data.value?.dispatch || !group?.active) return
  try {
    await navigator.clipboard.writeText(group.groupId)
    Toast.success('虚拟包裹编号已复制。')
  } catch {
    Toast.warning('浏览器未允许复制，请手动复制页面显示的虚拟包裹编号。')
  }
}
function cancelAdd() {
  if (anyBusy.value || addFrozen.value) return
  if (addDirty.value)
    Dialog.warning({
      title: '放弃本次尚未保存的追加选择？',
      description: '已保存的包裹和卡片保持，尚未提交的追加选择将丢弃。',
      confirmText: '放弃本次选择',
      cancelText: '继续核对',
      showCancel: true,
      onConfirm: () => {
        adding.value = false
      },
    })
  else adding.value = false
}
function added() {
  adding.value = false
  void load()
}
</script>

<template>
  <div class="qsl-space-y-4">
    <RequestState
      :loading="loading"
      :failure="status.failure.value || content.failure.value"
      @retry="reload"
    />
    <VAlert v-if="error" :closable="false" type="error" title="请核对操作结果" :description="error">
      <template #actions
        ><VButton :disabled="anyBusy" @click="reload">重新读取并核对</VButton></template
      >
    </VAlert>
    <template v-if="status.data.value">
      <VButton
        v-if="status.data.value.partial && status.data.value.canManage"
        :route="{ name: 'QslCrossParcelDetail', params: { parcelId } }"
        >查看整包并办理</VButton
      >
      <VAlert
        v-if="status.data.value.partial"
        type="info"
        :closable="false"
        title="仅显示本实例有权内容"
        description="你可以查看本包裹的共同寄送资料，以及你有权查看的卡片和收卡组。修改整个跨呼号包裹或退回卡片，请联系超级管理员。"
      />
      <AuditPendingNotice
        :pending="status.data.value.auditPending"
        :retrying="retrying"
        :can-retry="
          !status.data.value.partial &&
          status.data.value.canRetryAudit &&
          !anyBusy &&
          !loading &&
          !dirty &&
          !addDirty
        "
        @retry="retryAudit"
      />
      <VCard title="包裹状态">
        <VDescription>
          <VDescriptionItem label="物理包裹编号" :content="parcelId" />
          <VDescriptionItem label="投递状态" :content="parcelStageText(status.data.value)" />
          <VDescriptionItem
            label="路线"
            :content="
              status.data.value.route === 'DIRECT'
                ? '个人直邮'
                : `卡片局中转 · ${status.data.value.bureauName || '未记录名称'}`
            "
          />
          <template v-if="status.data.value.dispatch">
            <VDescriptionItem label="投递方式" :content="status.data.value.dispatch.method" />
            <VDescriptionItem
              label="物流单号"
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
      <VCard
        v-if="
          status.data.value.recalls.length ||
          status.data.value.removals.length ||
          status.data.value.resendOrigins.length
        "
        title="实物办理历史"
      >
        <ul class="qsl-space-y-3 qsl-text-sm">
          <li
            v-for="recall in status.data.value.recalls"
            :key="recall.requestId"
            class="qsl-break-all"
          >
            {{ recall.cardId }} · 登记取回日期（UTC）：{{ recall.at.slice(0, 10) }} ·
            {{ recall.actor }}
            <p v-if="recall.note" class="qsl-whitespace-pre-wrap qsl-text-gray-600">
              {{ recall.note }}
            </p>
            <p v-if="recall.cancellation" class="qsl-text-gray-600">
              已撤销 · {{ recall.cancellation.actor }} ·
              {{ displayTimeText(displayInstant(recall.cancellation.at, timeZone)) }} ·
              {{ recall.cancellation.reason }}
            </p>
          </li>
          <li
            v-for="removal in status.data.value.removals"
            :key="removal.requestId"
            class="qsl-break-all"
          >
            {{ removal.cardId }} · 移出待寄 · {{ removal.actor }} ·
            {{ displayTimeText(displayInstant(removal.at, timeZone)) }}
          </li>
          <li
            v-for="source in status.data.value.resendOrigins"
            :key="`${source.cardId}:${source.recallId}`"
            class="qsl-break-all"
          >
            {{ source.cardId }} · 原卡重寄，前次包裹：{{ source.parcelId }}
          </li>
        </ul>
      </VCard>
      <VCard
        v-for="group in status.data.value.groups"
        :key="group.groupId"
        :title="`${group.active ? '收件确认' : '已退空历史组'} · ${group.recipientCallsign}`"
      >
        <VDescription>
          <VDescriptionItem label="发起呼号" :content="group.senderCallsign" />
          <VDescriptionItem label="最终接收主呼号" :content="group.recipientCallsign" />
          <VDescriptionItem v-if="canDisplayReceiptNumbers && group.active" label="虚拟包裹编号">
            <span class="qsl-break-all qsl-font-mono">{{ group.groupId }}</span>
          </VDescriptionItem>
          <VDescriptionItem
            label="收件结果"
            :content="
              !group.active || status.data.value.terminated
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
        <div v-if="canDisplayReceiptNumbers && group.active" class="qsl-mt-3 qsl-space-y-2">
          <p class="qsl-text-sm qsl-text-gray-600">
            请将此编号提供给本组收卡人，由对方在本台签收页填写自己的呼号和此编号，核对本组卡片后确认收到。
            物理包裹编号和物流单号分别见上方包裹状态。
          </p>
          <VButton
            size="sm"
            :disabled="!canReadLink || editing || adding"
            @click="copyVirtualParcelNumber(group.groupId)"
            >复制虚拟包裹编号</VButton
          >
        </div>
        <div class="qsl-mt-3 qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-for="cardId in group.cardIds"
            :key="cardId"
            size="sm"
            :route="{
              name: 'QslCardDetail',
              params: { cardId },
              query: { callsignId: group.callsignId },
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
        <ParcelRouteContact
          v-model:route="postalRoute"
          v-model:contact="contact"
          v-model:bureau="bureau"
          :groups="
            groupEmails.map((group) => ({
              key: group.groupId,
              recipientCallsign: group.recipientCallsign,
            }))
          "
          :disabled="anyBusy || needsReload"
          @busy="addressBusy = $event"
          @access-denied="emit('access-denied', $event)"
        />
        <VCard
          v-for="group in groupEmails"
          :key="group.groupId"
          :title="`本次确认组邮箱 · ${group.recipientCallsign}`"
          ><ParcelEmailPicker
            v-model="group.email"
            :recipient-callsign="group.recipientCallsign"
            :disabled="anyBusy || needsReload"
            @access-denied="emit('access-denied', $event)"
        /></VCard>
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
          <VDescriptionItem
            v-for="group in content.data.value.groups.filter((group) => group.active)"
            :key="group.groupId"
            :label="`${group.senderCallsign} → ${group.recipientCallsign} 本组邮箱`"
            :content="group.email || '未填写（不影响投递和确认）'"
          />
        </VDescription>
        <div
          v-if="
            !content.data.value.dispatch &&
            content.data.value.canManage &&
            !content.data.value.partial &&
            !content.data.value.terminated
          "
          class="qsl-mt-4 qsl-flex qsl-gap-2"
        >
          <VButton :disabled="!canAct || adding" @click="openEdit">编辑收件资料与组邮箱</VButton>
          <VButton :disabled="!canAct || editing || adding" @click="adding = true"
            >向此包裹追加卡片</VButton
          >
          <VButton type="secondary" :disabled="!canAct || editing || adding" @click="openDispatch"
            >确认完成投递</VButton
          >
        </div>
      </template>
    </VCard>
    <template v-if="adding && lastParcel"
      ><ParcelAddCards
        :scope-id="scopeId"
        :parcel="lastParcel"
        :instances="instances"
        :disabled="
          !!lastParcel.partial ||
          !lastParcel.canManage ||
          !parcelCanOperate(lastParcel) ||
          !!lastParcel.dispatch ||
          busy ||
          returning ||
          addressBusy ||
          loading ||
          needsReload
        "
        @busy="addBusy = $event"
        @dirty="addDirty = $event"
        @frozen="addFrozen = $event"
        @reload="load"
        @saved="added"
        @access-denied="emit('access-denied', $event)"
      /><VButton :disabled="anyBusy || addFrozen" @click="cancelAdd"
        >取消本次追加</VButton
      ></template
    >
    <ParcelMovementActions
      v-if="lastParcel && !lastParcel.partial"
      :instance="instance"
      :cross-instance="crossInstance"
      :parcel="status.data.value || lastParcel"
      :disabled="
        !!status.data.value?.partial ||
        !status.data.value?.canManage ||
        anyBusy ||
        loading ||
        needsReload ||
        editing ||
        adding
      "
      @busy="returning = $event"
      @refresh="refreshLifecycle"
      @access-denied="emit('access-denied', $event)"
    />
    <VCard
      v-if="
        status.data.value?.dispatch &&
        (crossInstance || instance?.permissions.readReceiptLink) &&
        parcelCanOperate(status.data.value)
      "
      title="收件确认链接"
    >
      <p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
        请将此链接提供给最终收卡人，由对方实际收到本组全部卡片后主动确认。
      </p>
      <div
        v-for="group in status.data.value.groups.filter((group) => group.active)"
        :key="group.groupId"
        class="qsl-mt-3 qsl-space-y-2"
      >
        <p class="qsl-text-sm">{{ group.senderCallsign }} → {{ group.recipientCallsign }}</p>
        <VButton :disabled="!canReadLink || editing || adding" @click="showLink(group.groupId)"
          >获取本组确认链接</VButton
        ><template v-if="receiptLinks[group.groupId]"
          ><FormKit
            type="textarea"
            label="本组专属确认链接"
            :model-value="receiptLinks[group.groupId]"
            readonly
          /><VButton @click="copyLink(group.groupId)">复制本组链接</VButton></template
        >
      </div>
    </VCard>
    <PaperMailPanel
      v-for="mailInstance in mailInstances"
      :key="mailInstance.callsignId"
      :callsign-id="mailInstance.callsignId"
      :source-id="parcelId"
      :refresh-token="mailRevision"
      :disabled="anyBusy || editing || adding"
      @access-denied="emit('access-denied', $event)"
    />
    <VButton
      :disabled="anyBusy"
      :route="{
        name:
          route.name === 'QslEyeballParcelDetail'
            ? 'QslEyeballParcels'
            : crossInstance
              ? 'QslCrossParcels'
              : 'QslParcels',
        query: parcelListQuery(route.query, scopeId),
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
        label="物流单号（选填）"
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
