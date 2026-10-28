<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  requestFailure,
  writeFailure,
  type CallsignInstance,
  type Qso,
  type QsoPage,
  type RequestFailure,
} from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import { hasCardBuildCallsigns } from '../card-build-api'
import ListPagination from '../components/ListPagination.vue'
import ImagePreview from '../components/ImagePreview.vue'
import QsoFacts from '../components/QsoFacts.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'
import { commandMustKeepOriginal, receivedCardApi, type QslReplyInput } from '../received-card-api'
import { receivedApi, type ReceivedItem } from '../received-api'
import { receivedToForm } from '../received-form'
import ReceivedFacts from '../components/ReceivedFacts.vue'
import { receivedListQuery } from '../received-navigation'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const route = useRoute()
const receivedId = computed(() =>
  typeof route.query.receivedId === 'string' ? route.query.receivedId : '',
)
const received = useScopedRequest<ReceivedItem>()
const associationReason = ref('')
const loadReceived = () =>
  receivedId.value
    ? received.run(() => receivedApi.get(props.instance.callsignId, receivedId.value))
    : received.clear()
watch(receivedId, loadReceived, { immediate: true })
const { timeZone } = useTimeDisplay()
const step = ref(1)
const qsoPage = ref(1)
const designPage = ref(1)
const batchPage = ref(1)
const qsos = useScopedRequest<QsoPage>()
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
const requestedQso = useScopedRequest<Qso>()
const selectedQsos = ref<Qso[]>([])
const selectedDesign = ref<CardDesign>()
const selectedBatch = ref<CardBatch>()
const checking = ref(false)
const saving = ref(false)
const saved = ref(false)
const error = ref('')
const pendingCreate = ref<Parameters<typeof cardApi.createCard>[1]>()
const pendingReply = ref<QslReplyInput>()
const uncertainCreate = ref(false)
const submission = createSubmission()
const dirty = computed(
  () =>
    !saved.value &&
    Boolean(
      pendingCreate.value ||
      selectedQsos.value.length ||
      selectedDesign.value ||
      selectedBatch.value,
    ),
)
const busy = computed(() => saving.value || checking.value)
const selectionBlocked = computed(() =>
  Boolean(
    (receivedId.value &&
      (!received.data.value ||
        received.data.value.softDeleted ||
        received.data.value.auditPending)) ||
    selectedQsos.value.some(
      (qso) =>
        qso.auditPending ||
        qso.referencePending ||
        !hasCardBuildCallsigns(qso.stationCallsign, qso.call),
    ) ||
    selectedDesign.value?.auditPending ||
    selectedDesign.value?.deleted ||
    !selectedDesign.value?.enabled ||
    selectedDesign.value?.purpose === 'EYEBALL' ||
    selectedBatch.value?.auditPending ||
    selectedBatch.value?.deleted ||
    !selectedBatch.value?.enabled ||
    selectedBatch.value?.anomaly ||
    (selectedBatch.value?.available ?? 0) <= 0,
  ),
)
useUnsavedForm(dirty, busy)

const loadQsos = () => qsos.run(() => api.qsos(props.instance.callsignId, qsoPage.value))
const loadDesigns = () =>
  designs.run(() =>
    cardApi.designs(props.instance.callsignId, designPage.value, { selectable: true }),
  )
const loadBatches = () => {
  const design = selectedDesign.value
  return design
    ? batches.run(() =>
        cardApi.batches(props.instance.callsignId, design.cardDesignId, batchPage.value, {
          selectable: true,
        }),
      )
    : batches.clear()
}
onMounted(() => {
  loadQsos()
  loadDesigns()
})
const requestedQsoId = computed(() =>
  typeof route.query.qsoId === 'string' ? route.query.qsoId : '',
)
const loadRequestedQso = async () => {
  const qsoId = requestedQsoId.value
  requestedQso.clear()
  if (!qsoId) return
  selectedQsos.value = []
  step.value = 1
  error.value = ''
  const qso = await requestedQso.run(() => api.qso(props.instance.callsignId, qsoId))
  if (qso && !qso.auditPending && !qso.referencePending) {
    if (!hasCardBuildCallsigns(qso.stationCallsign, qso.call)) {
      error.value = '该通联缺少我方或对方完整呼号，暂不能建卡。请先补全通联记录。'
      return
    }
    selectedQsos.value = [qso]
    step.value = 2
  }
}
watch(requestedQsoId, loadRequestedQso, { immediate: true })
watch(receivedId, () => {
  selectedQsos.value = []
  selectedDesign.value = undefined
  selectedBatch.value = undefined
  pendingCreate.value = undefined
  pendingReply.value = undefined
  uncertainCreate.value = false
  associationReason.value = ''
  submission.reset()
  saved.value = false
  step.value = 1
  error.value = ''
  batches.clear()
  requestedQso.clear()
})
watch(qsoPage, loadQsos)
watch(designPage, loadDesigns)
watch(batchPage, loadBatches)
watch(
  [qsos.failure, designs.failure, batches.failure, requestedQso.failure, received.failure],
  (values) => {
    for (const value of values) {
      if (value?.forbidden) emit('access-denied', value)
    }
  },
)

function toggleQso(qso: Qso) {
  if (busy.value || pendingCreate.value || !hasCardBuildCallsigns(qso.stationCallsign, qso.call))
    return
  const chosen = selectedQsos.value.some((item) => item.qsoId === qso.qsoId)
  selectedQsos.value = chosen
    ? selectedQsos.value.filter((item) => item.qsoId !== qso.qsoId)
    : [...selectedQsos.value, qso]
}

function selectDesign(design: CardDesign) {
  if (
    busy.value ||
    pendingCreate.value ||
    selectedDesign.value?.cardDesignId === design.cardDesignId
  )
    return
  selectedDesign.value = design
  selectedBatch.value = undefined
  batchPage.value = 1
  loadBatches()
}

async function selectionFailed(cause: unknown, duringSave = false) {
  const failure = duringSave ? writeFailure(cause) : requestFailure(cause)
  error.value =
    failure.status === 403 || failure.status === 404
      ? '所选卡款或批次可能已删除、停用或发生变化。请重新选择；如仍无法读取，请检查当前权限。'
      : failure.message
  if (failure.forbidden && !uncertainCreate.value) emit('access-denied', failure)
  if (!pendingCreate.value && (!duringSave || failure.status === 403 || failure.status === 404)) {
    step.value = 2
    if (failure.status === 403 || failure.status === 404) {
      selectedDesign.value = undefined
      selectedBatch.value = undefined
      batches.clear()
    }
    await loadDesigns()
    if (selectedDesign.value) await loadBatches()
  }
}

async function review() {
  if (busy.value || !selectedQsos.value.length || !selectedDesign.value || !selectedBatch.value)
    return
  checking.value = true
  error.value = ''
  try {
    const [currentQsos, design, batch, currentReceived] = await Promise.all([
      Promise.all(selectedQsos.value.map((qso) => api.qso(props.instance.callsignId, qso.qsoId))),
      cardApi.design(props.instance.callsignId, selectedDesign.value.cardDesignId),
      cardApi.batch(props.instance.callsignId, selectedBatch.value.batchId),
      receivedId.value
        ? receivedApi.get(props.instance.callsignId, receivedId.value)
        : Promise.resolve(undefined),
    ])
    selectedQsos.value = currentQsos
    selectedDesign.value = design
    selectedBatch.value = batch
    if (currentReceived) received.data.value = currentReceived
    if (selectionBlocked.value) {
      error.value =
        '所选通联、卡款或批次当前已不可用于 QSL 建卡。请返回重新选择；已创建卡片不受影响。'
      step.value = 2
      await Promise.all([loadDesigns(), loadBatches()])
      return
    }
    if (selectedQsos.value.length > design.qsoCapacity) {
      error.value = `此卡款每张最多容纳 ${design.qsoCapacity} 条 QSO，请减少选择或调整卡款。`
      return
    }
    step.value = 3
  } catch (cause) {
    await selectionFailed(cause)
  } finally {
    checking.value = false
  }
}

async function save() {
  if (
    busy.value ||
    !props.instance.permissions.p03Operate ||
    !selectedQsos.value.length ||
    !selectedDesign.value ||
    !selectedBatch.value ||
    (!pendingCreate.value && selectionBlocked.value)
  )
    return
  saving.value = true
  error.value = ''
  let createAttempted = false
  try {
    const batch = selectedBatch.value
    const input = pendingCreate.value ?? {
      batchId: batch.batchId,
      qsoIds: selectedQsos.value.map((qso) => qso.qsoId),
      qsoVersions: Object.fromEntries(selectedQsos.value.map((qso) => [qso.qsoId, qso.version])),
      designVersion: selectedDesign.value.version,
      batchVersion: batch.version,
    }
    if (!pendingCreate.value)
      pendingCreate.value = { ...input, requestId: submission.forBody(input) }
    if (receivedId.value && !pendingReply.value) {
      if (!received.data.value) return
      pendingReply.value = {
        card: pendingCreate.value,
        receivedVersion: received.data.value.version,
        reason: associationReason.value || null,
      }
    }
    createAttempted = true
    const card = pendingReply.value
      ? await receivedCardApi.replyQsl(
          props.instance.callsignId,
          receivedId.value,
          pendingReply.value,
        )
      : await cardApi.createCard(props.instance.callsignId, pendingCreate.value)
    saved.value = true
    saving.value = false
    await router.push({
      name: 'QslCardDetail',
      params: { cardId: card.cardId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    if (createAttempted) {
      const failure = writeFailure(cause)
      uncertainCreate.value = commandMustKeepOriginal(uncertainCreate.value, failure.status)
      if (!uncertainCreate.value) {
        pendingCreate.value = undefined
        pendingReply.value = undefined
        submission.reset()
      }
    }
    await selectionFailed(cause, createAttempted)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="!instance.permissions.p03Operate"
      :closable="false"
      type="info"
      title="当前业务无操作权限"
      description="当前账号不能创建卡片，可从卡片记录查看已有卡片。"
    />
    <template v-else>
      <RequestState
        :loading="received.loading.value"
        :failure="received.failure.value"
        @retry="loadReceived"
      />
      <VCard v-if="received.data.value" :title="`回卡来源 · ${received.data.value.number}`">
        <ReceivedFacts :fields="receivedToForm(received.data.value.fields)" />
        <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
          请选择真实通联；没有真实QSO时，返回实物详情保留待处理。创建成功后占用一张库存，并同时建立当前关联。
        </p>
        <VButton
          :disabled="busy || !!pendingCreate"
          :route="{
            name: 'QslReceivedDetail',
            params: { receivedId },
            query: { callsignId: instance.callsignId, ...receivedListQuery(route.query) },
          }"
          >返回实物详情</VButton
        >
      </VCard>
      <VButton
        v-if="!instance.blocked && !receivedId"
        type="secondary"
        size="sm"
        :route="{ name: 'QslCardBuilds', query: { callsignId: instance.callsignId } }"
        >批量建卡任务</VButton
      >
      <RequestState
        :loading="requestedQso.loading.value"
        :failure="requestedQso.failure.value"
        @retry="loadRequestedQso"
      />
      <VAlert
        v-if="requestedQso.data.value?.auditPending"
        :closable="false"
        type="warning"
        title="该通联的审计待补记"
        description="请先返回通联详情补记审计，或在下方选择其他通联。"
      />
      <VAlert
        v-if="
          requestedQso.data.value &&
          !hasCardBuildCallsigns(
            requestedQso.data.value.stationCallsign,
            requestedQso.data.value.call,
          )
        "
        :closable="false"
        type="warning"
        title="通联缺少呼号，暂不能建卡"
        description="建卡要求我方和对方完整呼号均已填写。请返回编辑通联后再试。"
      />
      <p class="qsl-text-sm qsl-text-gray-600">
        {{ step === 1 ? '1. 选择真实通联' : step === 2 ? '2. 选择卡款和批次' : '3. 核对卡片内容'
        }}<span class="qsl-ml-3 qsl-text-xs qsl-text-gray-500"
          >每次创建一张 QSL 卡片，可选多条 QSO；双方完整呼号（含后缀）须分别一致。</span
        >
      </p>
      <VAlert
        v-if="pendingCreate"
        :closable="false"
        type="warning"
        title="原建卡请求已保留"
        description="输入与请求编号已冻结。恢复权限或服务后重试原请求，核对已创建结果；不要另起请求重复建卡。"
      />
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="请核对后继续"
        :description="error"
        role="alert"
      />
      <template v-if="step === 1">
        <VCard title="选择本实例的通联" :body-class="['!qsl-p-0']">
          <RequestState
            :loading="qsos.loading.value"
            :failure="qsos.failure.value"
            @retry="loadQsos"
          />
          <template v-if="qsos.data.value"
            ><VEmpty
              v-if="!qsos.data.value.items.length"
              title="此页没有通联记录"
              message="请先录入一条真实通联，再创建 QSL 卡片。"
            />
            <div v-else class="qsl-overflow-x-auto">
              <table class="qsl-w-full qsl-min-w-[650px] qsl-text-left qsl-text-xs">
                <thead class="qsl-border-b qsl-border-gray-100 qsl-bg-gray-50 qsl-text-gray-500">
                  <tr>
                    <th class="qsl-px-4 qsl-py-3 qsl-font-medium">选择</th>
                    <th class="qsl-px-4 qsl-py-3 qsl-font-medium">开始时间</th>
                    <th class="qsl-px-4 qsl-py-3 qsl-font-medium">我方 / 对方完整呼号</th>
                    <th class="qsl-px-4 qsl-py-3 qsl-font-medium">模式 / 波段 / 频率</th>
                  </tr>
                </thead>
                <tbody class="qsl-divide-y qsl-divide-gray-100 qsl-text-gray-700">
                  <tr v-for="qso in qsos.data.value.items" :key="qso.qsoId">
                    <td class="qsl-px-4 qsl-py-3">
                      <input
                        type="checkbox"
                        name="qsl-card-qso"
                        :aria-label="`选择 ${qso.call} ${qso.qsoDate} ${qso.timeOn}`"
                        :checked="selectedQsos.some((item) => item.qsoId === qso.qsoId)"
                        :disabled="
                          qso.auditPending ||
                          qso.referencePending ||
                          requestedQso.loading.value ||
                          !hasCardBuildCallsigns(qso.stationCallsign, qso.call)
                        "
                        @change="toggleQso(qso)"
                      />
                    </td>
                    <td class="qsl-px-4 qsl-py-3 qsl-tabular-nums">
                      {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }}
                    </td>
                    <td class="qsl-px-4 qsl-py-3">
                      <p>{{ qso.stationCallsign }} → {{ qso.call }}</p>
                      <p v-if="qso.auditPending" class="qsl-text-amber-700">
                        审计待补记，请先从通联详情处理。
                      </p>
                      <p
                        v-if="!hasCardBuildCallsigns(qso.stationCallsign, qso.call)"
                        class="qsl-text-amber-700"
                      >
                        缺少我方或对方完整呼号，不能用于建卡；请先补全通联。
                      </p>
                    </td>
                    <td class="qsl-px-4 qsl-py-3">
                      {{ qso.mode }} · {{ qso.band || '波段未知' }} ·
                      {{ qso.freq ? `${qso.freq} MHz` : '频率未知' }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div></template
          >
          <template v-if="qsos.data.value" #footer
            ><ListPagination
              :page="qsoPage"
              :size="qsos.data.value.size"
              :total="qsos.data.value.total"
              @change="(value) => (qsoPage = value)"
          /></template>
        </VCard>
        <VCard v-if="selectedQsos.length" :title="`已选 ${selectedQsos.length} 条通联（跨页保留）`">
          <div
            v-for="qso in selectedQsos"
            :key="qso.qsoId"
            class="qsl-flex qsl-items-center qsl-justify-between qsl-gap-3 qsl-py-2 qsl-text-sm"
          >
            <span
              >{{ qso.stationCallsign || '我方呼号未知' }} → {{ qso.call || '对方呼号未知' }} ·
              {{ displayTimeText(displayQsoTime(qso.qsoDate, qso.timeOn, timeZone)) }}</span
            >
            <VButton :disabled="busy" @click="toggleQso(qso)">移除</VButton>
          </div>
        </VCard>
        <VButton
          type="secondary"
          :disabled="!selectedQsos.length || requestedQso.loading.value"
          @click="step = 2"
          >下一步：卡款与批次</VButton
        >
      </template>
      <template v-else-if="step === 2">
        <VCard title="选择卡款">
          <RequestState
            :loading="designs.loading.value"
            :failure="designs.failure.value"
            @retry="loadDesigns"
          />
          <template v-if="designs.data.value"
            ><VEmpty
              v-if="!designs.data.value.items.length"
              title="此页没有卡款"
              message="请先到库存管理保存已上架、用途为 QSL 或兼用的卡款及可用批次。"
            />
            <fieldset v-else :disabled="busy" class="qsl-space-y-3">
              <label
                v-for="design in designs.data.value.items"
                :key="design.cardDesignId"
                class="qsl-flex qsl-items-start qsl-gap-3 qsl-text-sm qsl-text-gray-700"
                ><input
                  type="radio"
                  name="qsl-card-design"
                  :checked="selectedDesign?.cardDesignId === design.cardDesignId"
                  :disabled="
                    design.auditPending ||
                    design.deleted ||
                    !design.enabled ||
                    design.purpose === 'EYEBALL'
                  "
                  @change="selectDesign(design)"
                /><span
                  >{{ design.name }} · {{ design.purpose === 'BOTH' ? '兼用' : 'QSL'
                  }}{{ design.designVersion ? ` · ${design.designVersion}` : '' }} · 每卡
                  {{ design.qsoCapacity }} 条 QSO<span
                    v-if="design.auditPending"
                    class="qsl-ml-2 qsl-text-xs qsl-text-amber-700"
                    >审计待补记</span
                  ><small class="qsl-mt-1 qsl-block qsl-break-all qsl-text-gray-500">{{
                    design.cardDesignId
                  }}</small></span
                ></label
              >
            </fieldset></template
          >
          <template v-if="designs.data.value" #footer
            ><ListPagination
              :page="designPage"
              :size="designs.data.value.size"
              :total="designs.data.value.total"
              :disabled="busy"
              @change="(value) => (designPage = value)"
          /></template>
        </VCard>
        <VCard v-if="selectedDesign" :title="`${selectedDesign.name} · 印刷批次`">
          <RequestState
            :loading="batches.loading.value"
            :failure="batches.failure.value"
            @retry="loadBatches"
          />
          <template v-if="batches.data.value"
            ><VEmpty
              v-if="!batches.data.value.items.length"
              title="此页没有印刷批次"
              message="请在库存管理登记该卡款的批次。"
            />
            <fieldset v-else :disabled="busy" class="qsl-space-y-3">
              <label
                v-for="batch in batches.data.value.items"
                :key="batch.batchId"
                class="qsl-flex qsl-items-start qsl-gap-3 qsl-text-sm qsl-text-gray-700"
                ><input
                  type="radio"
                  name="qsl-card-batch"
                  :checked="selectedBatch?.batchId === batch.batchId"
                  :disabled="
                    batch.auditPending ||
                    batch.deleted ||
                    !batch.enabled ||
                    batch.anomaly ||
                    batch.available <= 0
                  "
                  @change="selectedBatch = batch"
                /><span
                  >{{ batch.name }} · 当前可用 {{ batch.available
                  }}<small class="qsl-mt-1 qsl-block qsl-text-gray-500"
                    >批次数量 {{ batch.totalQuantity }} · 初始可用 {{ batch.initialAvailable }} ·
                    未释放占用 {{ batch.occupied }}</small
                  ><small
                    v-if="batch.auditPending || batch.anomaly"
                    class="qsl-mt-1 qsl-block qsl-text-amber-700"
                    >{{ batch.auditPending ? '审计待补记' : '库存异常，暂停建卡' }}</small
                  ></span
                ></label
              >
            </fieldset></template
          >
          <template v-if="batches.data.value" #footer
            ><ListPagination
              :page="batchPage"
              :size="batches.data.value.size"
              :total="batches.data.value.total"
              :disabled="busy"
              @change="(value) => (batchPage = value)"
          /></template>
        </VCard>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
          <VButton :disabled="busy" @click="step = 1">上一步：选择通联</VButton
          ><VButton
            type="secondary"
            :loading="checking"
            :disabled="busy || !selectedBatch"
            @click="review"
            >下一步：核对内容</VButton
          >
        </div>
      </template>
      <template v-else-if="selectedQsos.length && selectedDesign && selectedBatch">
        <FormKit
          v-if="receivedId"
          v-model="associationReason"
          type="textarea"
          label="差异关联原因"
          help="来物类型、对方完整呼号与卡面存在差异或缺项时必填；完整呼号包含后缀。"
          maxlength="2000"
          :disabled="busy || !!pendingCreate"
          :delay="0"
        />
        <VCard title="卡款与库存"
          ><div class="qsl-space-y-2 qsl-text-sm qsl-text-gray-700">
            <ImagePreview
              :image="selectedDesign.image"
              :alt="selectedDesign.name"
              class="qsl-mb-4"
            />
            <p>卡款：{{ selectedDesign.name }}</p>
            <p>印刷批次：{{ selectedBatch.name }}</p>
            <p>当前可用：{{ selectedBatch.available }} · 本次创建 1 张</p>
          </div></VCard
        >
        <VCard
          v-for="(qso, index) in selectedQsos"
          :key="qso.qsoId"
          :title="`通联内容核对 · ${index + 1} / ${selectedQsos.length}`"
          ><QsoFacts :qso="qso"
        /></VCard>
        <VAlert
          v-if="selectionBlocked"
          :closable="false"
          type="warning"
          title="当前不能建卡"
          description="所选记录缺少我方或对方完整呼号、待补审计或共享资料，卡款或批次已停用 / 删除、卡款用途不支持 QSL，或批次库存不足 / 异常。请返回核对处理。"
        />
        <p class="qsl-text-xs qsl-text-gray-500">
          保存时核验本次预览版本；通联、卡款或批次变化时须重新核对。成功创建占用 1
          张库存并进入待制卡状态；提交时重新校验当前库存及每条 QSO 最多属于一张未释放卡。
        </p>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
          <VButton :disabled="busy || !!pendingCreate" @click="step = 2">返回修改选择</VButton
          ><VButton
            type="secondary"
            :loading="saving"
            :disabled="busy || (!pendingCreate && selectionBlocked)"
            @click="save"
            >{{
              pendingCreate
                ? '重试原建卡请求'
                : receivedId
                  ? '确认创建一张QSL回卡并关联实物'
                  : '确认创建卡片'
            }}</VButton
          >
        </div>
      </template>
    </template>
  </div>
</template>
