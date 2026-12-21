<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { requestFailure, type CallsignInstance, type RequestFailure } from '../api'
import ListPagination from '../components/ListPagination.vue'
import RequestState from '../components/RequestState.vue'
import {
  importApi,
  type ImportConflictChoice,
  type ImportEntry,
  type ImportReview,
  type ImportReviewAction,
  type RetainedValue,
} from '../import-api'
import { qsoDetailFields } from '../qso-details'
import { formatFieldValue } from '../power'
import { useScopedRequest } from '../use-scoped-request'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const batchId = computed(() => String(route.params.batchId ?? ''))
const number = computed(() => Number(route.params.number))
const canWrite = computed(() => props.instance.permissions.p02Operate && !props.instance.blocked)
const request = useScopedRequest<{ review: ImportReview; entry: ImportEntry }>()
const data = computed(() => request.data.value)
const loading = computed(() => request.loading.value)
const failure = computed(() => request.failure.value)
const review = computed(() => data.value?.review)
const entry = computed(() => data.value?.entry)
const page = ref(1)
const targetId = ref('')
const manualId = ref('')
const fieldChoices = ref<Record<string, ImportConflictChoice>>({})
const retainedChoices = ref<Record<string, ImportConflictChoice>>({})
const confirmFrequencyConflict = ref(false)
const busy = ref(false)
const error = ref('')
let previewKey = ''
const mainLabels: Record<string, string> = {
  qsoDate: '通联日期（UTC）',
  timeOn: '开始时间（UTC）',
  stationCallsign: '我方完整呼号',
  call: '对方完整呼号',
  callSubject: '对方呼号主体',
  mode: '模式',
  band: '波段',
  freq: '频率（MHz）',
  myCity: '我方通联地点',
  myGridsquare: '我方网格',
  qth: '对方地点',
  address: '邮寄地址',
  gridsquare: '对方网格',
  myRig: '我方设备',
  myAntenna: '我方天线',
  myFeedline: '我方馈线',
  txPwr: '我方功率',
  rig: '对方设备',
  antenna: '对方天线',
  feedline: '对方馈线',
  rxPwr: '对方功率',
}
const labels = {
  ...mainLabels,
  ...Object.fromEntries(qsoDetailFields.map(({ key, label }) => [key, label])),
} as Record<string, string>
const fieldConflicts = computed(
  () => review.value?.preview?.fields.filter((diff) => diff.kind === 'CONFLICT') ?? [],
)
const retainedConflicts = computed(
  () => review.value?.preview?.retained.filter((diff) => diff.kind === 'CONFLICT') ?? [],
)
const canMerge = computed(
  () =>
    !!review.value?.preview &&
    !review.value.decisionPending &&
    !review.value.deletedTarget &&
    fieldConflicts.value.every((diff) => !!fieldChoices.value[diff.field]) &&
    retainedConflicts.value.every((diff) => !!retainedChoices.value[diff.name]),
)

function label(key: string) {
  return labels[key] ?? key
}
function stateLabel(state: string) {
  return (
    (
      {
        REVIEW: '待人工核对',
        IMPORTED: '已新建',
        MERGED: '已合并',
        DUPLICATE: '同源版本已存在',
        SKIPPED: '已跳过',
      } as Record<string, string>
    )[state] ?? state
  )
}
function attributes(value: { attributes: Record<string, string> }) {
  return Object.entries(value.attributes)
    .map(([key, content]) => `${key}=${content}`)
    .join('、')
}
function retainedText(value: RetainedValue | null) {
  if (!value) return '空'
  const definition = value.definition
  return [
    `值：${value.field.value}`,
    `类型：${value.effectiveType ?? value.field.type ?? '未指定'}`,
    Object.keys(value.field.attributes).length ? `字段属性：${attributes(value.field)}` : '',
    definition
      ? `定义：${definition.type}；枚举 ${definition.enumeration ?? '无'}；范围 ${definition.range ?? '无'}`
      : '无用户定义',
    definition && Object.keys(definition.attributes).length
      ? `定义属性：${attributes(definition)}`
      : '',
  ]
    .filter(Boolean)
    .join(' · ')
}

async function load() {
  if (!canWrite.value || !Number.isSafeInteger(number.value) || number.value < 1) return
  const callsignId = props.instance.callsignId
  const id = batchId.value
  const row = number.value
  const selected = targetId.value
  const result = await request.run(async () => {
    const [loadedReview, rows] = await Promise.all([
      importApi.review(callsignId, id, row, selected || undefined, page.value),
      importApi.entries(callsignId, id, row, 1),
    ])
    const loadedEntry = rows.items.find((item) => item.number === row)
    if (!loadedEntry) throw new Error('导入条目不存在，请从批次列表重新进入。')
    return { review: loadedReview, entry: loadedEntry }
  })
  if (!result) return
  const nextKey = result.review.preview
    ? `${result.review.version}:${result.review.preview.qso.qsoId}:${result.review.preview.qso.version}`
    : `${result.review.version}:none`
  if (nextKey !== previewKey) {
    fieldChoices.value = {}
    retainedChoices.value = {}
    confirmFrequencyConflict.value = false
    previewKey = nextKey
  }
  if (result.review.bound && result.review.preview?.qso.qsoId) {
    targetId.value = result.review.preview.qso.qsoId
    manualId.value = targetId.value
  }
}

watch(
  () => [props.instance.callsignId, batchId.value, number.value] as const,
  () => {
    request.clear()
    targetId.value = ''
    manualId.value = ''
    previewKey = ''
    fieldChoices.value = {}
    retainedChoices.value = {}
    page.value = 1
    error.value = ''
    void load()
  },
  { immediate: true },
)
watch(request.failure, (failure) => {
  if (failure?.forbidden) emit('access-denied', failure)
})

async function chooseTarget(id: string) {
  if (review.value?.bound || !id) return
  targetId.value = id.trim()
  manualId.value = targetId.value
  fieldChoices.value = {}
  retainedChoices.value = {}
  confirmFrequencyConflict.value = false
  page.value = 1
  await load()
}

async function clearTarget() {
  targetId.value = ''
  manualId.value = ''
  fieldChoices.value = {}
  retainedChoices.value = {}
  confirmFrequencyConflict.value = false
  page.value = 1
  await load()
}

async function turnPage(value: number) {
  page.value = value
  await load()
}

async function resolve(action: ImportReviewAction) {
  if (
    !review.value ||
    !canWrite.value ||
    busy.value ||
    review.value.state !== 'REVIEW' ||
    review.value.decisionPending
  )
    return
  if (action === 'MERGE' && !canMerge.value) {
    error.value = '请先预览目标通联，并为每个冲突选择已有值或导入值。'
    return
  }
  if (action === 'NEW' && review.value.bound) return
  const preview = review.value.preview
  const callsignId = props.instance.callsignId
  const id = batchId.value
  const row = number.value
  try {
    busy.value = true
    error.value = ''
    const result = await importApi.resolve(callsignId, id, row, {
      version: review.value.version,
      action,
      targetId: action === 'MERGE' ? preview!.qso.qsoId : null,
      targetVersion: action === 'MERGE' ? preview!.qso.version : null,
      fieldChoices: action === 'MERGE' ? fieldChoices.value : {},
      retainedChoices: action === 'MERGE' ? retainedChoices.value : {},
      confirmFrequencyConflict: action === 'SKIP' ? false : confirmFrequencyConflict.value,
    })
    await load()
    if (result.state === 'REVIEW' || result.decisionPending) {
      error.value = result.error || '操作未完成，请核对后继续。'
    } else {
      Toast.success(`第 ${row} 条已处理：${stateLabel(result.state)}`)
      await router.push({
        name: 'QslQsoImportDetail',
        params: { batchId: id },
        query: { callsignId },
      })
    }
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
    await load()
  } finally {
    busy.value = false
  }
}

async function continueDecision() {
  if (!review.value?.decisionPending || busy.value || !canWrite.value) return
  try {
    busy.value = true
    error.value = ''
    const result = await importApi.continueEntry(
      props.instance.callsignId,
      batchId.value,
      number.value,
      review.value.version,
    )
    await load()
    if (result.state === 'REVIEW' || result.decisionPending)
      error.value = result.error || '原操作尚未完成。'
    else Toast.success('原操作已完成。')
  } catch (cause) {
    const failure = requestFailure(cause)
    error.value = failure.message
    if (failure.forbidden) emit('access-denied', failure)
    await load()
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-2">
      <VButton
        type="secondary"
        :route="{
          name: 'QslQsoImportDetail',
          params: { batchId },
          query: { callsignId: instance.callsignId },
        }"
        >返回导入批次</VButton
      >
      <VButton
        v-if="targetId && !review?.bound"
        type="secondary"
        size="sm"
        :disabled="busy"
        @click="clearTarget"
        >清除目标并重新读取</VButton
      >
    </div>
    <VAlert v-if="!canWrite" :closable="false" type="info" title="需要 P02 操作权限核对条目" />
    <VAlert v-if="error" :closable="false" type="error" :description="error" role="alert" />
    <RequestState :loading="loading" :failure="failure" @retry="load" />
    <template v-if="review && entry">
      <VCard :title="`第 ${number} 条 · ${stateLabel(review.state)}`">
        <p v-if="review.error" class="qsl-text-sm qsl-text-amber-700">{{ review.error }}</p>
        <p v-if="review.sourceIdentity" class="qsl-mt-2 qsl-text-sm">
          来源记录：{{ review.sourceIdentity.library }} · {{ review.sourceIdentity.field }} =
          {{ review.sourceIdentity.recordId }}
        </p>
        <p v-if="review.bound" class="qsl-mt-2 qsl-text-sm">
          此来源 ID 已关联一条现有通联，不能改选或另建。
        </p>
        <VAlert
          v-if="review.deletedTarget"
          :closable="false"
          type="warning"
          title="关联通联已删除"
          description="这条来源记录已关联一条被删除的通联。请跳过这条导入记录。"
        />
        <p v-if="review.deletedQso" class="qsl-mt-2 qsl-text-sm">
          已删除通联 {{ review.deletedQso.qsoId }} · {{ review.deletedQso.stationCallsign }} ↔
          {{ review.deletedQso.call }}
        </p>
        <VButton
          v-if="review.deletedQso"
          class="qsl-mt-2"
          size="sm"
          type="secondary"
          :route="{
            name: 'QslQsoDetail',
            params: { qsoId: review.deletedQso.qsoId },
            query: { callsignId: instance.callsignId },
          }"
          >查看已删除通联</VButton
        >
        <label
          v-if="review.state === 'REVIEW' && !review.deletedTarget && !review.decisionPending"
          class="qsl-mt-3 qsl-flex qsl-items-start qsl-gap-2 qsl-text-sm"
        >
          <input v-model="confirmFrequencyConflict" type="checkbox" />
          若采用导入值后频率与波段不一致，已核对并确认保留该组合
        </label>
        <details class="qsl-mt-3">
          <summary class="qsl-cursor-pointer qsl-text-sm">查看导入原始字段与定义</summary>
          <dl class="qsl-mt-2 qsl-grid qsl-grid-cols-1 qsl-gap-2 sm:qsl-grid-cols-2">
            <div
              v-for="(field, index) in entry.mapping.sourceFields"
              :key="index"
              class="qsl-break-words qsl-text-xs"
            >
              <dt class="qsl-font-medium">
                {{ field.name }}{{ field.type ? ` · ${field.type}` : '' }}
              </dt>
              <dd>{{ field.value }}</dd>
              <dd v-if="Object.keys(field.attributes).length" class="qsl-text-gray-500">
                {{ attributes(field) }}
              </dd>
            </div>
          </dl>
          <p
            v-for="definition in entry.mapping.definitions"
            :key="definition.fieldId"
            class="qsl-mt-2 qsl-text-xs"
          >
            定义 {{ definition.name }} · 原编号 {{ definition.fieldId }} · {{ definition.type }} ·
            枚举 {{ definition.enumeration ?? '无' }} · 范围 {{ definition.range ?? '无' }}
          </p>
        </details>
        <div class="qsl-mt-4 qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton
            v-if="review.decisionPending"
            :disabled="busy"
            :loading="busy"
            @click="continueDecision"
            >继续原操作</VButton
          >
          <template v-else-if="review.state === 'REVIEW'">
            <VButton
              v-if="!review.deletedTarget && !review.bound"
              type="secondary"
              :disabled="busy"
              @click="resolve('NEW')"
              >确认是真实另一条通联并新建</VButton
            >
            <VButton
              v-if="!review.deletedTarget && canMerge"
              :disabled="busy"
              :loading="busy"
              @click="resolve('MERGE')"
              >按选择合并到目标</VButton
            >
            <VButton type="secondary" :disabled="busy" @click="resolve('SKIP')">跳过此条</VButton>
          </template>
        </div>
      </VCard>

      <template
        v-if="!review.deletedTarget && review.state === 'REVIEW' && !review.decisionPending"
      >
        <VCard v-if="!review.bound" title="选择核对目标">
          <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
            候选仅按双方呼号及开始分钟筛选，不能证明是同一次通联。也可以输入本实例的通联 ID。
          </p>
          <div class="qsl-flex qsl-flex-wrap qsl-items-end qsl-gap-2">
            <FormKit
              v-model="manualId"
              type="text"
              label="目标通联 ID"
              outer-class="!qsl-py-0"
              :delay="0"
            />
            <VButton
              type="secondary"
              :disabled="busy || !manualId.trim()"
              @click="chooseTarget(manualId)"
              >预览目标差异</VButton
            >
          </div>
          <VEmpty
            v-if="!review.candidates.items.length"
            title="没有同分钟候选"
            message="仍可输入已核实的目标通联 ID，或确认为另一条通联。"
          />
          <ul v-else class="qsl-mt-3 qsl-divide-y">
            <li
              v-for="candidate in review.candidates.items"
              :key="candidate.qsoId"
              class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2 qsl-py-2 qsl-text-sm"
            >
              <span
                >{{ candidate.stationCallsign }} ↔ {{ candidate.call }} · {{ candidate.qsoDate }}
                {{ candidate.timeOn }} UTC · {{ candidate.mode }} · {{ candidate.qsoId }}</span
              >
              <VButton
                size="sm"
                type="secondary"
                :disabled="busy"
                @click="chooseTarget(candidate.qsoId)"
                >核对这条</VButton
              >
            </li>
          </ul>
          <ListPagination
            :page="page"
            :size="review.candidates.size"
            :total="review.candidates.total"
            @change="turnPage"
          />
        </VCard>

        <VCard v-if="review.preview" title="字段级合并预览">
          <p class="qsl-mb-3 qsl-text-sm">
            目标：{{ review.preview.qso.stationCallsign }} ↔ {{ review.preview.qso.call }} ·
            {{ review.preview.qso.qsoDate }} {{ review.preview.qso.timeOn }} UTC · 版本
            {{ review.preview.qso.version }}
          </p>
          <VAlert
            v-if="review.preview.sameSourceVersion"
            :closable="false"
            type="info"
            title="同一来源版本已经合入"
            description="此条不会再次改写通联字段。"
          />
          <VAlert
            v-if="review.preview.validationError"
            :closable="false"
            type="warning"
            title="当前组合校验提示"
            :description="review.preview.validationError"
          />
          <p
            v-if="!review.preview.fields.length && !review.preview.retained.length"
            class="qsl-text-sm qsl-text-gray-500"
          >
            没有待改变的字段。
          </p>
          <div
            v-for="diff in review.preview.fields"
            :key="diff.field"
            class="qsl-mt-3 qsl-border-t qsl-pt-3 qsl-text-sm"
          >
            <p>
              <strong>{{ label(diff.field) }}</strong> ·
              {{ diff.kind === 'FILL' ? '原记录未填写，将补入' : '已有值与导入值冲突' }}
            </p>
            <p>
              已有：{{ formatFieldValue(diff.field, diff.before) }} · 导入：{{
                formatFieldValue(diff.field, diff.incoming)
              }}
            </p>
            <div v-if="diff.kind === 'CONFLICT'" class="qsl-mt-2 qsl-flex qsl-gap-4">
              <label
                ><input
                  v-model="fieldChoices[diff.field]"
                  type="radio"
                  :name="`field-${diff.field}`"
                  value="EXISTING"
                />
                保留已有</label
              >
              <label
                ><input
                  v-model="fieldChoices[diff.field]"
                  type="radio"
                  :name="`field-${diff.field}`"
                  value="INCOMING"
                />
                采用导入</label
              >
            </div>
          </div>
          <div
            v-for="diff in review.preview.retained"
            :key="diff.name"
            class="qsl-mt-3 qsl-border-t qsl-pt-3 qsl-text-sm"
          >
            <p>
              <strong>扩展字段 {{ diff.name }}</strong> ·
              {{ diff.kind === 'ADD' ? '将加入有效字段' : '值或定义冲突' }}
            </p>
            <p>已有：{{ retainedText(diff.before) }}</p>
            <p>导入：{{ retainedText(diff.incoming) }}</p>
            <div v-if="diff.kind === 'CONFLICT'" class="qsl-mt-2 qsl-flex qsl-gap-4">
              <label
                ><input
                  v-model="retainedChoices[diff.name]"
                  type="radio"
                  :name="`retained-${diff.name}`"
                  value="EXISTING"
                />
                保留已有值及定义</label
              >
              <label
                ><input
                  v-model="retainedChoices[diff.name]"
                  type="radio"
                  :name="`retained-${diff.name}`"
                  value="INCOMING"
                />
                采用导入值及定义</label
              >
            </div>
          </div>
          <p
            v-if="fieldConflicts.length || retainedConflicts.length"
            class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
          >
            所有冲突都须逐项选择；未选择时不能合并。
          </p>
        </VCard>
      </template>
    </template>
  </div>
</template>
