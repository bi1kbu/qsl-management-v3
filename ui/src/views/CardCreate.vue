<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  writeFailure,
  type CallsignInstance,
  type Qso,
  type QsoPage,
  type RequestFailure,
} from '../api'
import { cardApi, type CardBatch, type CardDesign, type Page } from '../card-api'
import ListPagination from '../components/ListPagination.vue'
import ImagePreview from '../components/ImagePreview.vue'
import QsoFacts from '../components/QsoFacts.vue'
import RequestState from '../components/RequestState.vue'
import { createSubmission } from '../submission'
import { displayQsoTime, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useTimeDisplay } from '../use-time-display'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const router = useRouter()
const route = useRoute()
const { timeZone } = useTimeDisplay()
const step = ref(1)
const qsoPage = ref(1)
const designPage = ref(1)
const batchPage = ref(1)
const qsos = useScopedRequest<QsoPage>()
const designs = useScopedRequest<Page<CardDesign>>()
const batches = useScopedRequest<Page<CardBatch>>()
const requestedQso = useScopedRequest<Qso>()
const selectedQso = ref<Qso>()
const selectedDesign = ref<CardDesign>()
const selectedBatch = ref<CardBatch>()
const checking = ref(false)
const saving = ref(false)
const saved = ref(false)
const error = ref('')
const submission = createSubmission()
const dirty = computed(
  () => !saved.value && Boolean(selectedQso.value || selectedDesign.value || selectedBatch.value),
)
const busy = computed(() => saving.value || checking.value)
useUnsavedForm(dirty, busy)

const loadQsos = () => qsos.run(() => api.qsos(props.instance.callsignId, qsoPage.value))
const loadDesigns = () =>
  designs.run(() => cardApi.designs(props.instance.callsignId, designPage.value))
const loadBatches = () => {
  const design = selectedDesign.value
  return design
    ? batches.run(() =>
        cardApi.batches(props.instance.callsignId, design.cardDesignId, batchPage.value),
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
  selectedQso.value = undefined
  step.value = 1
  const qso = await requestedQso.run(() => api.qso(props.instance.callsignId, qsoId))
  if (qso && !qso.auditPending) {
    selectedQso.value = qso
    step.value = 2
  }
}
watch(requestedQsoId, loadRequestedQso, { immediate: true })
watch(qsoPage, loadQsos)
watch(designPage, loadDesigns)
watch(batchPage, loadBatches)
watch([qsos.failure, designs.failure, batches.failure, requestedQso.failure], (values) => {
  for (const value of values) {
    if (value?.forbidden) emit('access-denied', value)
  }
})

function selectDesign(design: CardDesign) {
  if (busy.value || selectedDesign.value?.cardDesignId === design.cardDesignId) return
  selectedDesign.value = design
  selectedBatch.value = undefined
  batchPage.value = 1
  loadBatches()
}

function failed(cause: unknown) {
  const failure = writeFailure(cause)
  error.value = failure.message
  if (failure.forbidden) emit('access-denied', failure)
}

async function review() {
  if (busy.value || !selectedQso.value || !selectedDesign.value || !selectedBatch.value) return
  checking.value = true
  error.value = ''
  try {
    const [qso, design, batch] = await Promise.all([
      api.qso(props.instance.callsignId, selectedQso.value.qsoId),
      cardApi.design(props.instance.callsignId, selectedDesign.value.cardDesignId),
      cardApi.batch(props.instance.callsignId, selectedBatch.value.batchId),
    ])
    selectedQso.value = qso
    selectedDesign.value = design
    selectedBatch.value = batch
    step.value = 3
  } catch (cause) {
    failed(cause)
  } finally {
    checking.value = false
  }
}

async function save() {
  if (
    busy.value ||
    !props.instance.permissions.p03Operate ||
    !selectedQso.value ||
    !selectedBatch.value
  )
    return
  saving.value = true
  error.value = ''
  try {
    const input = { batchId: selectedBatch.value.batchId, qsoIds: [selectedQso.value.qsoId] }
    const card = await cardApi.createCard(props.instance.callsignId, {
      ...input,
      requestId: submission.forBody(input),
    })
    saved.value = true
    saving.value = false
    await router.push({
      name: 'QslCardDetail',
      params: { cardId: card.cardId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    failed(cause)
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
      <p class="qsl-text-sm qsl-text-gray-600">
        {{ step === 1 ? '1. 选择真实通联' : step === 2 ? '2. 选择卡款和批次' : '3. 核对卡片内容'
        }}<span class="qsl-ml-3 qsl-text-xs qsl-text-gray-500"
          >每次创建一张 QSL 卡片，使用一条真实 QSO。</span
        >
      </p>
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
                        type="radio"
                        name="qsl-card-qso"
                        :aria-label="`选择 ${qso.call} ${qso.qsoDate} ${qso.timeOn}`"
                        :checked="selectedQso?.qsoId === qso.qsoId"
                        :disabled="qso.auditPending || requestedQso.loading.value"
                        @change="selectedQso = qso"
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
        <p v-if="selectedQso" class="qsl-text-sm qsl-text-gray-700">
          已选：{{ selectedQso.stationCallsign }} → {{ selectedQso.call }} ·
          {{ displayTimeText(displayQsoTime(selectedQso.qsoDate, selectedQso.timeOn, timeZone)) }}
        </p>
        <VButton
          type="secondary"
          :disabled="!selectedQso || requestedQso.loading.value"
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
              message="请先到库存管理保存卡款及印刷批次。"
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
                  :disabled="design.auditPending"
                  @change="selectDesign(design)"
                /><span
                  >{{ design.name
                  }}<span v-if="design.auditPending" class="qsl-ml-2 qsl-text-xs qsl-text-amber-700"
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
                  :disabled="batch.auditPending || batch.anomaly || batch.available <= 0"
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
      <template v-else-if="selectedQso && selectedDesign && selectedBatch">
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
        <VCard title="通联内容核对"><QsoFacts :qso="selectedQso" /></VCard>
        <VAlert
          v-if="
            selectedQso.auditPending ||
            selectedDesign.auditPending ||
            selectedBatch.auditPending ||
            selectedBatch.anomaly ||
            selectedBatch.available <= 0
          "
          :closable="false"
          type="warning"
          title="当前不能建卡"
          description="所选记录有待补审计，或批次库存不足 / 异常。请返回核对处理。"
        />
        <p class="qsl-text-xs qsl-text-gray-500">
          创建时使用最新保存的通联资料；创建后请查看卡片快照。成功创建占用 1
          张库存并进入待制卡状态；提交时重新校验当前库存及单 QSO 单未释放卡关系。
        </p>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
          <VButton :disabled="busy" @click="step = 2">返回修改选择</VButton
          ><VButton
            type="secondary"
            :loading="saving"
            :disabled="
              busy ||
              selectedQso.auditPending ||
              selectedDesign.auditPending ||
              selectedBatch.auditPending ||
              selectedBatch.anomaly ||
              selectedBatch.available <= 0
            "
            @click="save"
            >确认创建卡片</VButton
          >
        </div>
      </template>
    </template>
  </div>
</template>
