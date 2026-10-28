<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VDescription,
  VDescriptionItem,
} from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { writeFailure, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import {
  eyeballApi,
  type EyeballExchange,
  type EyeballSummary,
  type EyeballKind,
} from '../eyeball-api'
import {
  emptyEyeballFields,
  emptyOfflineExchange,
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
import ImagePreview from '../components/ImagePreview.vue'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const id = computed(() =>
  typeof route.params.exchangeId === 'string' ? route.params.exchangeId : '',
)
const record = useScopedRequest<EyeballExchange>()
const status = useScopedRequest<EyeballSummary>()
const fields = ref(emptyEyeballFields(props.instance.callsign))
const source = ref('')
const kind = ref<EyeballKind>('ONLINE')
const offline = ref(emptyOfflineExchange())
const formBody = computed(() => ({
  kind: kind.value,
  fields: fields.value,
  source: kind.value === 'ONLINE' ? source.value : '',
  offline: kind.value === 'OFFLINE' ? offline.value : null,
}))
const baseline = ref(JSON.stringify(formBody.value))
const dirty = computed(() => JSON.stringify(formBody.value) !== baseline.value)
const saving = ref(false)
const creating = ref(false)
const retrying = ref(false)
const busy = computed(() => saving.value || creating.value || retrying.value)
const error = ref('')
const needsReload = ref(false)
const editing = ref(false)
const submission = createSubmission()
const cardSubmission = createSubmission()
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
const designPage = ref(1)
const batchPage = ref(1)
const design = ref<CardDesign>()
const batch = ref<CardBatch>()
const canEdit = computed(
  () =>
    props.instance.permissions.p03Operate &&
    !status.data.value?.auditPending &&
    !needsReload.value &&
    !record.loading.value &&
    !busy.value,
)
useUnsavedForm(dirty, busy)
watch([record.failure, status.failure, designs.failure, batches.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
let revision = 0
onScopeDispose(() => revision++)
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
  fields.value = { ...value.fields }
  source.value = value.source || ''
  kind.value = value.kind
  offline.value = value.offline ? { ...value.offline } : emptyOfflineExchange()
  baseline.value = JSON.stringify(formBody.value)
  needsReload.value = false
  editing.value = false
}
async function load() {
  const current = ++revision
  error.value = ''
  record.clear()
  status.clear()
  design.value = undefined
  batch.value = undefined
  designs.clear()
  batches.clear()
  editing.value = !id.value
  if (!id.value) {
    fields.value = emptyEyeballFields(props.instance.callsign)
    source.value = ''
    kind.value = 'ONLINE'
    offline.value = emptyOfflineExchange()
    baseline.value = JSON.stringify(formBody.value)
    needsReload.value = false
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
  if (!canEdit.value) return
  const errors = [
    ...eyeballFormErrors(fields.value),
    ...eyeballOccasionErrors(kind.value, offline.value.occasion),
  ]
  if (errors.length) {
    error.value = errors.join(' ')
    return
  }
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
            requestId: submission.forBody({ kind: kind.value, ...body }),
          })
    accept(value)
    Toast.success('眼球登记已保存；既有卡片内容保持各自快照。')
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
      error.value += ' 输入已保留，可再次保存同一内容以幂等核对结果；也可返回列表核对登记。'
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
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, {
      selectable: true,
      usage: eyeballCardType(kind.value),
    }),
  )
const loadBatches = () => {
  const selected = design.value
  return selected
    ? batches.run(() =>
        cardApi.batches(props.instance.callsignId, selected.cardDesignId, batchPage.value, {
          selectable: true,
          usage: eyeballCardType(kind.value),
        }),
      )
    : Promise.resolve(undefined)
}
watch(designPage, loadDesigns)
watch(batchPage, loadBatches)
function chooseDesign(value: CardDesign) {
  design.value = value
  batch.value = undefined
  batchPage.value = 1
  void loadBatches()
}
async function createCard() {
  const value = record.data.value
  if (
    !value ||
    !design.value ||
    !batch.value ||
    dirty.value ||
    !canEdit.value ||
    batch.value.anomaly ||
    batch.value.available < 1
  )
    return
  creating.value = true
  error.value = ''
  try {
    const body = {
      exchangeId: value.id,
      exchangeVersion: value.version,
      batchId: batch.value.batchId,
      designVersion: design.value.version,
      batchVersion: batch.value.version,
    }
    const card = await eyeballApi.createCard(props.instance.callsignId, {
      ...body,
      requestId: cardSubmission.forBody(body),
    })
    creating.value = false
    await router.push({
      name: 'QslCardDetail',
      params: { cardId: card.cardId },
      query: {
        callsignId: props.instance.callsignId,
        type: eyeballCardType(value.kind),
        exchangeId: value.id,
      },
    })
  } catch (cause) {
    fail(cause)
    const failure = writeFailure(cause)
    if (failure.status === undefined || failure.status >= 500) {
      needsReload.value = false
      error.value +=
        ' 请保留当前选择，再次确认将使用同一请求编号核对建卡结果；也可查看此登记的卡片。'
    }
  } finally {
    creating.value = false
  }
}
</script>
<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <RequestState :loading="record.loading.value" :failure="record.failure.value" @retry="reload" />
    <RequestState :loading="status.loading.value" :failure="status.failure.value" @retry="reload" />
    <VAlert v-if="error" type="error" :closable="false" title="请核对后继续" :description="error" />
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
      :title="id ? `${eyeballKindText(kind)}登记` : '新增眼球登记'"
    >
      <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
        登记不占库存。始终使用 UTC 录入；日期、时间和双方完整呼号每次保存均须填写。
      </p>
      <template v-if="editing">
        <form novalidate @submit.prevent="save">
          <FormKit
            v-if="!id"
            v-model="kind"
            type="select"
            label="交换类型 *"
            :options="[
              { label: '线上眼球', value: 'ONLINE' },
              { label: '线下眼球', value: 'OFFLINE' },
            ]"
            help="保存后类型固定；线下卡本轮只走逐张面交。"
            :disabled="!canEdit"
            :delay="0"
          />
          <p v-else class="qsl-mb-3 qsl-text-sm">
            交换类型：{{ eyeballKindText(kind) }}（创建后固定）
          </p>
          <OfflineExchangeForm v-if="kind === 'OFFLINE'" v-model="offline" :disabled="!canEdit" />
          <EyeballFieldsForm v-model="fields" :disabled="!canEdit" />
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
            :disabled="!canEdit || !dirty"
            :loading="saving"
            @click="save"
            >保存登记</VButton
          >
        </form>
      </template>
      <template v-else-if="record.data.value">
        <p class="qsl-mb-3 qsl-text-sm">
          交换类型：{{ eyeballKindText(record.data.value.kind) }}（创建后固定）
        </p>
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
        每次成功建卡占用一张库存，保存当前登记的独立卡面快照。后续修改登记不回写旧卡片；同一登记可以再次建卡。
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
            message="请在库存管理设置眼球或兼用卡款及可用批次。"
          />
          <div class="qsl-my-3 qsl-flex qsl-flex-wrap qsl-gap-2">
            <VButton
              v-for="value in designs.data.value.items"
              :key="value.cardDesignId"
              :disabled="!canEdit || dirty"
              @click="chooseDesign(value)"
              >{{ value.name }} · {{ value.cardDesignId }}</VButton
            >
          </div>
          <ListPagination
            :disabled="busy || dirty"
            :page="designPage"
            :size="designs.data.value.size"
            :total="designs.data.value.total"
            @change="designPage = $event"
          />
        </template>
        <template v-if="design">
          <p class="qsl-my-3 qsl-text-sm">已选卡款：{{ design.name }}</p>
          <RequestState
            :loading="batches.loading.value"
            :failure="batches.failure.value"
            @retry="loadBatches"
          />
          <template v-if="batches.data.value">
            <VEmpty v-if="!batches.data.value.items.length" title="此页没有可用批次" />
            <div class="qsl-my-3 qsl-flex qsl-flex-wrap qsl-gap-2">
              <VButton
                v-for="value in batches.data.value.items"
                :key="value.batchId"
                :disabled="!canEdit || dirty || value.anomaly || value.available < 1"
                @click="batch = value"
                >{{ value.name }} · 可用 {{ value.available }} 张</VButton
              >
            </div>
            <ListPagination
              :disabled="busy || dirty"
              :page="batchPage"
              :size="batches.data.value.size"
              :total="batches.data.value.total"
              @change="batchPage = $event"
            />
          </template>
        </template>
        <VCard v-if="design && batch" title="建卡前核对">
          <p class="qsl-mb-3 qsl-text-sm">
            {{ design.name }} / {{ batch.name }} · 本次 1 张 · 当前可用 {{ batch.available }} 张
          </p>
          <VDescription v-if="record.data.value.offline"
            ><VDescriptionItem
              label="交换场合名称（卡面快照）"
              :content="record.data.value.offline.occasion"
          /></VDescription>
          <EyeballFacts :fields="record.data.value.fields" />
          <ImagePreview :image="design.image" :alt="design.name" />
          <VButton
            class="qsl-mt-3"
            type="secondary"
            :loading="creating"
            :disabled="!canEdit || dirty || designs.loading.value || batches.loading.value"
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
  </div>
</template>
