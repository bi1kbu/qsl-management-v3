<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VModal,
  VDescription,
  VDescriptionItem,
} from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type DesignInventory, type CardDesign, type Page } from '../card-api'
import { cardUsageLabel } from '../card-design-usages'
import {
  eyeballApi,
  type EyeballActivity,
  type EyeballExchange,
  type EyeballSummary,
  type EyeballKind,
} from '../eyeball-api'
import {
  emptyEyeballFields,
  emptyOfflineExchange,
  eyeballDefaultChanges,
  type EyeballDefaultChange,
  eyeballFormErrors,
  eyeballOccasionErrors,
  eyeballCardType,
} from '../eyeball-form'
import { eyeballKindText, givingFactText } from '../eyeball-presentation'
import OfflineExchangeForm from '../components/OfflineExchangeForm.vue'
import EyeballHandoverSummary from '../components/EyeballHandoverSummary.vue'
import AuditObjectPanel from '../components/AuditObjectPanel.vue'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import EyeballFacts from '../components/EyeballFacts.vue'
import EyeballFieldsForm from '../components/EyeballFieldsForm.vue'
import LiveUtcFieldsSwitch from '../components/LiveUtcFieldsSwitch.vue'
import ImagePreview from '../components/ImagePreview.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { useLiveUtcFields } from '../use-live-utc-fields'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const id = computed(() =>
  typeof route.params.exchangeId === 'string' ? route.params.exchangeId : '',
)
const record = useScopedRequest<EyeballExchange>()
const status = useScopedRequest<EyeballSummary>()
const activities = useScopedRequest<EyeballActivity[]>()
const activityId = ref('')
const activityOptions = computed(() =>
  (activities.data.value ?? []).filter((activity) => !activity.auditPending),
)
const selectedActivity = computed(() =>
  activityOptions.value.find((activity) => activity.id === activityId.value),
)
const pendingDefaults = ref<EyeballDefaultChange[]>([])
const fields = ref(emptyEyeballFields(props.instance.callsign))
const source = ref('')
const kind = ref<EyeballKind>('ONLINE')
const offline = ref(emptyOfflineExchange())
const formBody = computed(() => ({
  kind: kind.value,
  activityId: activityId.value,
  fields: fields.value,
  source: kind.value === 'ONLINE' ? source.value : '',
  offline: kind.value === 'OFFLINE' ? offline.value : null,
}))
const saving = ref(false)
const creating = ref(false)
const retrying = ref(false)
const busy = computed(() => saving.value || creating.value || retrying.value)
const error = ref('')
const needsReload = ref(false)
const editing = ref(false)
const submission = createSubmission()
const cardSubmission = createSubmission()
const pendingCard = ref<{
  callsignId: string
  kind: EyeballKind
  command: Parameters<typeof eyeballApi.createCard>[1]
}>()
const uncertainCard = ref(false)
const canRetryCard = computed(
  () =>
    !!pendingCard.value &&
    pendingCard.value.callsignId === props.instance.callsignId &&
    pendingCard.value.command.exchangeId === id.value &&
    props.instance.permissions.p03Operate &&
    !props.instance.blocked &&
    (!!id.value || !!selectedActivity.value) &&
    !busy.value,
)
const designs = useScopedRequest<Page<CardDesign>>()
const inventory = useScopedRequest<DesignInventory>()
const designPage = ref(1)
const design = ref<CardDesign>()
const canEdit = computed(
  () =>
    props.instance.permissions.p03Operate &&
    !status.data.value?.auditPending &&
    !needsReload.value &&
    !pendingCard.value &&
    !record.loading.value &&
    !busy.value,
)
const liveTime = useLiveUtcFields(
  () => ({ date: fields.value.exchangeDate, time: fields.value.exchangeTime }),
  (date, time) => Object.assign(fields.value, { exchangeDate: date, exchangeTime: time }),
  () => !id.value && editing.value && canEdit.value && !props.instance.blocked,
)
const draftBody = () => {
  const { date, time } = liveTime.draftFields()
  return JSON.stringify({
    ...formBody.value,
    fields: { ...fields.value, exchangeDate: date, exchangeTime: time },
  })
}
const baseline = ref(draftBody())
const dirty = computed(() => draftBody() !== baseline.value)
useUnsavedForm(
  computed(() => dirty.value || uncertainCard.value),
  busy,
)
watch(
  [record.failure, status.failure, activities.failure, designs.failure, inventory.failure],
  (failures) => {
    for (const failure of failures)
      if (failure?.forbidden && !pendingCard.value) emit('access-denied', failure)
  },
)
let revision = 0
onScopeDispose(() => {
  revision++
  pendingCard.value = undefined
})
function accept(value: EyeballExchange) {
  record.data.value = value
  status.data.value = {
    ...value,
    stationCallsign: value.fields.stationCallsign,
    call: value.fields.call,
    exchangeDate: value.fields.exchangeDate,
    exchangeTime: value.fields.exchangeTime,
    occasion: value.offline?.occasion ?? null,
    ownGiving: value.offline?.ownGiving ?? null,
    partnerGiving: value.offline?.partnerGiving ?? null,
  }
  activityId.value = value.activity?.id ?? ''
  // 已确认主体属于保存时的呼号，修改实际呼号时由服务端重新核对归属。
  const { callSubject: _, ...editableFields } = value.fields
  fields.value = editableFields
  source.value = value.source || ''
  kind.value = value.kind
  offline.value = value.offline ? { ...value.offline } : emptyOfflineExchange()
  baseline.value = draftBody()
  needsReload.value = false
  editing.value = false
}
async function loadActivities() {
  const options = await activities.run(() => eyeballApi.activities(props.instance.callsignId))
  if (!options || activityId.value) return
  activityId.value = options.find((activity) => activity.builtIn)?.id ?? ''
  baseline.value = draftBody()
}
function selectActivity(next: unknown) {
  if (!canEdit.value || next === activityId.value) return
  const activity = activityOptions.value.find((value) => value.id === next)
  if (!activity) return
  activityId.value = activity.id
  if (activity.defaults.exchangeDate || activity.defaults.exchangeTime) liveTime.pause()
  const changes = eyeballDefaultChanges(fields.value, activity.defaults)
  for (const { field, after } of changes.empty) fields.value[field] = after
  pendingDefaults.value = changes.conflicts
}
function acceptDefaults() {
  for (const { field, after } of pendingDefaults.value) fields.value[field] = after
  pendingDefaults.value = []
}
async function load() {
  if (
    pendingCard.value &&
    (pendingCard.value.callsignId !== props.instance.callsignId ||
      pendingCard.value.command.exchangeId !== id.value)
  ) {
    pendingCard.value = undefined
    uncertainCard.value = false
    creating.value = false
    cardSubmission.reset()
  }
  const current = ++revision
  error.value = ''
  record.clear()
  status.clear()
  activities.clear()
  activityId.value = ''
  pendingDefaults.value = []
  design.value = undefined
  designs.clear()
  inventory.clear()
  editing.value = !id.value
  if (!id.value) {
    fields.value = emptyEyeballFields(props.instance.callsign)
    source.value = ''
    kind.value = 'ONLINE'
    offline.value = emptyOfflineExchange()
    needsReload.value = false
    liveTime.reset()
    baseline.value = draftBody()
    await loadActivities()
    return
  }
  const value = await record.run(() => eyeballApi.get(props.instance.callsignId, id.value))
  if (current !== revision) return
  if (value) accept(value)
  else if (!record.failure.value?.forbidden)
    await status.run(() => eyeballApi.status(props.instance.callsignId, id.value))
}
watch([id, () => props.instance.callsignId], load, { immediate: true })
function reload() {
  if (dirty.value)
    Dialog.warning({
      title: '重新读取登记？',
      description: '将以已保存记录替换未保存的输入。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: load,
    })
  else void load()
}
function fail(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  needsReload.value =
    failure.status === 409 || failure.status === undefined || failure.status >= 500
  if (failure.forbidden) emit('access-denied', failure)
}
async function save() {
  if (!canEdit.value || pendingDefaults.value.length) return
  liveTime.update()
  const errors = [
    ...eyeballFormErrors(fields.value),
    ...eyeballOccasionErrors(kind.value, offline.value.occasion),
  ]
  if (errors.length) {
    error.value = errors.join(' ')
    return
  }
  liveTime.pause()
  saving.value = true
  error.value = ''
  try {
    const body = {
      source: formBody.value.source,
      fields: { ...fields.value },
      offline: kind.value === 'OFFLINE' ? { ...offline.value } : null,
    }
    const value =
      id.value && record.data.value
        ? await eyeballApi.update(props.instance.callsignId, id.value, {
            ...body,
            version: record.data.value.version,
          })
        : await eyeballApi.create(props.instance.callsignId, {
            ...body,
            kind: kind.value,
            activityId: activityId.value,
            requestId: submission.forBody({
              kind: kind.value,
              activityId: activityId.value,
              ...body,
            }),
          })
    accept(value)
    Toast.success('眼球登记已保存。此前制作的卡片保留原内容。')
    saving.value = false
    if (!id.value)
      await router.replace({
        name: 'QslEyeballDetail',
        params: { exchangeId: value.id },
        query: { callsignId: props.instance.callsignId },
      })
  } catch (cause) {
    fail(cause)
    if (!id.value && needsReload.value) {
      needsReload.value = false
      error.value += ' 填写的内容已保留。可再次保存相同内容来核对结果，或先返回列表查看登记。'
    } else if (id.value)
      await status.run(() => eyeballApi.status(props.instance.callsignId, id.value))
  } finally {
    saving.value = false
  }
}
async function retryAudit() {
  if (busy.value || !id.value || !props.instance.permissions.p03AuditRecovery) return
  retrying.value = true
  try {
    status.data.value = await eyeballApi.retryAudit(props.instance.callsignId, id.value)
    Toast.success('审计已补记。')
    if (dirty.value) {
      needsReload.value = true
      error.value = '审计已补记，输入已保留。请重新读取实际登记并核对后再继续。'
    } else await load()
  } catch (cause) {
    fail(cause)
  } finally {
    retrying.value = false
  }
}
const loadDesigns = () => {
  if (pendingCard.value) return
  return designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, {
      selectable: true,
      usage: eyeballCardType(kind.value),
    }),
  )
}
const loadStock = () => {
  if (pendingCard.value) return
  const selected = design.value
  return selected
    ? inventory.run(() => cardApi.designInventory(props.instance.callsignId, selected.cardDesignId))
    : inventory.clear()
}
watch(designPage, loadDesigns)
function chooseDesign(value: CardDesign) {
  if (!canEdit.value || dirty.value) return
  design.value = value
  void loadStock()
}
async function createCard() {
  if (busy.value || !props.instance.permissions.p03Operate) return
  if (!pendingCard.value) {
    const value = record.data.value
    if (
      !value ||
      !design.value ||
      !inventory.data.value ||
      dirty.value ||
      !canEdit.value ||
      designs.loading.value ||
      inventory.loading.value ||
      inventory.data.value.anomaly ||
      inventory.data.value.creatable < 1
    )
      return
    const body = {
      exchangeId: value.id,
      exchangeVersion: value.version,
      cardDesignId: design.value.cardDesignId,
      designVersion: design.value.version,
    }
    pendingCard.value = {
      callsignId: props.instance.callsignId,
      kind: value.kind,
      command: { ...body, requestId: cardSubmission.forBody(body) },
    }
  }
  if (!canRetryCard.value) return
  const pending = pendingCard.value
  const isCurrent = () =>
    pendingCard.value === pending &&
    props.instance.callsignId === pending.callsignId &&
    id.value === pending.command.exchangeId
  creating.value = true
  error.value = ''
  let card: Awaited<ReturnType<typeof eyeballApi.createCard>>
  try {
    card = await eyeballApi.createCard(pending.callsignId, pending.command)
  } catch (cause) {
    if (!isCurrent()) return
    const failure = writeFailure(cause)
    uncertainCard.value =
      uncertainCard.value || failure.status === undefined || failure.status >= 500
    if (uncertainCard.value) {
      needsReload.value = false
      error.value = `${failure.message} 原建卡请求已保留，请重试核对结果；也可查看此登记的卡片。`
    } else {
      pendingCard.value = undefined
      cardSubmission.reset()
      creating.value = false
      fail(cause)
    }
    return
  } finally {
    if (isCurrent()) creating.value = false
  }
  if (!isCurrent()) return
  uncertainCard.value = false
  try {
    await router.push({
      name: 'QslEyeballCardDetail',
      params: { cardId: card.cardId },
      query: {
        callsignId: pending.callsignId,
        type: eyeballCardType(pending.kind),
        exchangeId: pending.command.exchangeId,
      },
    })
  } catch {
    if (isCurrent())
      error.value = '眼球卡已确认创建，但页面跳转未完成。可重试原请求再次打开，或查看此登记的卡片。'
  }
}
</script>
<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState :loading="record.loading.value" :failure="record.failure.value" @retry="reload" />
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="reload" />
    <RequestState
      v-if="!id"
      :loading="activities.loading.value"
      :failure="activities.failure.value"
      @retry="loadActivities"
    />
    <VAlert v-if="error" type="error" :closable="false" title="请核对后继续" :description="error" />
    <VAlert
      v-if="pendingCard"
      type="warning"
      :closable="false"
      title="请先核对上次建卡结果"
      description="核对期间保留当前卡款和登记资料，暂不能修改或另建。核对不会重复创建已成功的卡片。"
    >
      <template #actions>
        <VButton type="secondary" :loading="creating" :disabled="!canRetryCard" @click="createCard"
          >核对建卡结果</VButton
        >
      </template>
    </VAlert>
    <VAlert
      v-if="needsReload"
      type="warning"
      :closable="false"
      title="请重新读取并核对保存结果"
      description="当前输入已保留，核对实际记录后才能继续操作。"
      ><template #actions
        ><VButton :disabled="busy" @click="reload">重新读取</VButton></template
      ></VAlert
    >
    <AuditPendingNotice
      v-if="status.data.value"
      :pending="status.data.value.auditPending"
      :retrying="retrying"
      :can-retry="
        instance.permissions.p03AuditRecovery &&
        !busy &&
        !record.loading.value &&
        !status.loading.value
      "
      @retry="retryAudit"
    />
    <VAlert
      v-if="!instance.permissions.p03Operate"
      type="info"
      :closable="false"
      title="当前业务无操作权限"
      description="可以查看登记，不能修改或创建卡片。"
    />
    <VCard
      v-if="!id || record.data.value"
      :title="id ? `${eyeballKindText(kind)}登记` : '创建眼球卡 · 登记交换'"
    >
      <template v-if="editing">
        <form novalidate @submit.prevent="save">
          <FormKit
            v-if="!id"
            :model-value="activityId"
            type="select"
            label="换卡活动 *"
            :options="activityOptions.map(({ id: value, name: label }) => ({ label, value }))"
            :disabled="!canEdit"
            :delay="0"
            @update:model-value="selectActivity"
          />
          <p v-else class="qsl-mb-3 qsl-text-sm">
            换卡活动：{{ record.data.value?.activity?.name ?? '未记录' }}
          </p>
          <FormKit
            v-if="!id"
            v-model="kind"
            type="select"
            label="交换类型 *"
            :options="[
              { label: '线上眼球', value: 'ONLINE' },
              { label: '线下眼球', value: 'OFFLINE' },
            ]"
            help="保存后不可更改交换类型。线下卡请逐张登记面交情况。"
            :disabled="!canEdit"
            :delay="0"
          />
          <p v-else class="qsl-mb-3 qsl-text-sm">
            交换类型：{{ eyeballKindText(kind) }}（创建后固定）
          </p>
          <OfflineExchangeForm v-if="kind === 'OFFLINE'" v-model="offline" :disabled="!canEdit" />
          <LiveUtcFieldsSwitch
            v-if="!id"
            :following="liveTime.following.value"
            :paused="liveTime.paused.value"
            :disabled="!canEdit"
            @change="liveTime.setFollowing"
          />
          <EyeballFieldsForm v-model="fields" :disabled="!canEdit" :show-location="!!id" />
          <FormKit
            v-if="kind === 'ONLINE'"
            v-model="source"
            type="textarea"
            label="线上交换来源说明（选填）"
            maxlength="2000"
            :disabled="!canEdit"
            :delay="0"
          />
          <VButton
            v-if="instance.permissions.p03Operate"
            type="secondary"
            :disabled="!canEdit || !dirty || !!pendingDefaults.length"
            :loading="saving"
            @click="save"
            >{{ id ? '保存登记' : '保存登记并继续' }}</VButton
          >
        </form>
      </template>
      <template v-else-if="record.data.value">
        <p class="qsl-mb-3 qsl-text-sm">
          交换类型：{{ eyeballKindText(record.data.value.kind) }}（创建后固定）
        </p>
        <VDescription>
          <VDescriptionItem
            label="换卡活动"
            :content="record.data.value.activity?.name ?? '未记录'"
          />
        </VDescription>
        <VDescription v-if="record.data.value.offline">
          <VDescriptionItem label="交换场合名称" :content="record.data.value.offline.occasion" />
          <VDescriptionItem
            label="我方历史给卡声明"
            :content="givingFactText(record.data.value.offline.ownGiving)"
          />
          <VDescriptionItem
            label="对方给卡事实"
            :content="givingFactText(record.data.value.offline.partnerGiving)"
          />
          <VDescriptionItem
            label="登记备注（仅后台）"
            :content="record.data.value.offline.note || '未填写'"
          />
        </VDescription>
        <EyeballFacts :fields="record.data.value.fields" />
        <p
          v-if="record.data.value.kind === 'ONLINE'"
          class="qsl-mt-3 qsl-whitespace-pre-wrap qsl-text-sm"
        >
          来源说明：{{ record.data.value.source || '未填写' }}
        </p>
        <p class="qsl-mt-3 qsl-break-all qsl-text-xs qsl-text-gray-500">
          登记 ID：{{ record.data.value.id }}
        </p>
        <VButton
          v-if="instance.permissions.p03Operate"
          class="qsl-mt-3"
          :disabled="!canEdit"
          @click="editing = true"
          >编辑登记</VButton
        >
      </template>
    </VCard>
    <EyeballHandoverSummary
      v-if="record.data.value?.kind === 'OFFLINE' && record.data.value.offline"
      :callsign-id="instance.callsignId"
      :exchange-id="record.data.value.id"
      :own-giving="record.data.value.offline.ownGiving"
      @access-denied="emit('access-denied', $event)"
    />
    <VCard v-if="record.data.value" title="从当前登记逐张建卡">
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
        每建一张卡占用一张库存，卡面使用当前登记内容。以后修改登记，已建卡片保留原内容。同一登记可以再次建卡。
      </p>
      <VButton
        :route="{
          name: 'QslCardRecords',
          query: {
            callsignId: instance.callsignId,
            type: eyeballCardType(record.data.value.kind),
            exchangeId: id,
          },
        }"
        >查看此登记的卡片</VButton
      >
      <template v-if="instance.permissions.p03Operate">
        <VAlert
          v-if="dirty"
          class="qsl-mt-3"
          type="info"
          :closable="false"
          title="请先保存登记更正，再核对建卡"
        />
        <VButton class="qsl-mt-3" :disabled="!canEdit || dirty" @click="loadDesigns"
          >选择或刷新可用卡款</VButton
        >
        <RequestState
          :loading="designs.loading.value"
          :failure="designs.failure.value"
          @retry="loadDesigns"
        />
        <template v-if="designs.data.value">
          <VEmpty
            v-if="!designs.data.value.items.length"
            title="此页没有可选眼球卡款"
            :message="`请在库存管理设置允许用于${kind === 'OFFLINE' ? '线下眼球' : '线上眼球'}的卡款及总数。`"
          />
          <div class="qsl-my-3 qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-for="value in designs.data.value.items"
              :key="value.cardDesignId"
              :disabled="!canEdit || dirty"
              @click="chooseDesign(value)"
              >{{ value.name }} · {{ cardUsageLabel(value.usages) }} ·
              {{ value.cardDesignId }}</VButton
            >
          </div>
          <ListPagination
            :disabled="busy || dirty || !!pendingCard"
            :page="designPage"
            :size="designs.data.value.size"
            :total="designs.data.value.total"
            @change="designPage = $event"
          />
        </template>
        <template v-if="design">
          <p class="qsl-my-3 qsl-text-sm">
            已选卡款：{{ design.name }} · {{ cardUsageLabel(design.usages) }}
          </p>
          <RequestState
            :loading="inventory.loading.value"
            :failure="inventory.failure.value"
            @retry="loadStock"
          />
          <p
            v-if="inventory.data.value"
            class="qsl-my-3 qsl-text-sm"
            :class="{ 'qsl-text-red-600': inventory.data.value.anomaly }"
          >
            总数 {{ inventory.data.value.totalQuantity }} · 已占用
            {{ inventory.data.value.occupied }} · 申请预占 {{ inventory.data.value.reserved }} ·
            可用 {{ inventory.data.value.available }}
            <span v-if="inventory.data.value.anomaly"> · 库存异常，暂停建卡</span>
          </p>
        </template>
        <VCard v-if="!pendingCard && design && inventory.data.value" title="建卡前核对">
          <p class="qsl-mb-3 qsl-text-sm">
            {{ design.name }} · 本次 1 张 · 当前可用 {{ inventory.data.value.available }} 张
          </p>
          <VDescription v-if="record.data.value.activity">
            <VDescriptionItem label="换卡活动" :content="record.data.value.activity.name" />
          </VDescription>
          <VDescription v-if="record.data.value.offline"
            ><VDescriptionItem
              label="卡面上的交换场合"
              :content="record.data.value.offline.occasion"
          /></VDescription>
          <EyeballFacts :fields="record.data.value.fields" />
          <ImagePreview :image="design.image" :alt="design.name" />
          <VButton
            class="qsl-mt-3"
            type="secondary"
            :loading="creating"
            :disabled="
              !canEdit ||
              dirty ||
              designs.loading.value ||
              inventory.loading.value ||
              inventory.data.value.anomaly ||
              inventory.data.value.creatable < 1
            "
            @click="createCard"
            >确认创建一张眼球卡</VButton
          >
        </VCard>
      </template>
    </VCard>
    <AuditObjectPanel
      v-if="record.data.value"
      :callsign-id="instance.callsignId"
      resource="EyeballExchange"
      :object-id="id"
      :can-read="instance.permissions.readAudit"
    />
    <VButton
      :disabled="busy"
      :route="{ name: 'QslEyeballExchanges', query: { callsignId: instance.callsignId } }"
      >返回眼球登记列表</VButton
    >
    <VModal
      v-if="pendingDefaults.length"
      title="是否覆盖已有的登记内容？"
      :width="720"
      :mount-to-body="true"
      :layer-closable="false"
      @close="pendingDefaults = []"
    >
      <p class="qsl-mb-3 qsl-text-sm qsl-text-gray-600">
        已切换到「{{ selectedActivity?.name }}」。以下字段已填写，请核对是否改用活动默认值。
      </p>
      <div class="qsl-table-scroll">
        <table class="qsl-data-table">
          <thead>
            <tr>
              <th>字段</th>
              <th>当前内容</th>
              <th>活动默认值</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="change in pendingDefaults" :key="change.field">
              <td>{{ change.label }}</td>
              <td class="qsl-whitespace-pre-wrap qsl-break-words">{{ change.before }}</td>
              <td class="qsl-whitespace-pre-wrap qsl-break-words">{{ change.after }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <template #footer>
        <div class="qsl-flex qsl-gap-2">
          <VButton @click="pendingDefaults = []">保留已有值</VButton>
          <VButton type="secondary" @click="acceptDefaults">覆盖以上字段</VButton>
        </div>
      </template>
    </VModal>
  </div>
</template>
