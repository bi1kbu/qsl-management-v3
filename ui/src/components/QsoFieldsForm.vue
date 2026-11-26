<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { onScopeDispose, ref, watch } from 'vue'
import { api, requestFailure, type QsoInput, type ReferenceSuggestions } from '../api'
import type { ActivityCandidates } from '../activity-api'
import QsoReferenceField from './QsoReferenceField.vue'
import QsoAdditionalFields from './QsoAdditionalFields.vue'

const form = defineModel<QsoInput>({ required: true })
const props = withDefaults(
  defineProps<{
    disabled: boolean
    referenceEnabled?: boolean
    activityCandidates?: ActivityCandidates
    allowIncomplete?: boolean
    readonlyCall?: boolean
  }>(),
  { referenceEnabled: false, allowIncomplete: false },
)
const subjectSuggestion = ref<ReferenceSuggestions>()
const subjectLoading = ref(false)
const subjectError = ref('')
let revision = 0
function clearSubject() {
  revision++
  subjectSuggestion.value = undefined
  subjectError.value = ''
  subjectLoading.value = false
}
watch(
  () => [form.value, form.value.call] as const,
  ([record, call], [previousRecord, previousCall]) => {
    clearSubject()
    if (props.referenceEnabled && record === previousRecord && call !== previousCall) {
      form.value.callSubject = ''
    }
  },
)
onScopeDispose(clearSubject)
async function suggestSubject() {
  if (!props.referenceEnabled || props.disabled || subjectLoading.value) return
  clearSubject()
  const current = revision
  subjectLoading.value = true
  try {
    const result = await api.referenceSuggestions({ call: form.value.call })
    if (current === revision) subjectSuggestion.value = result
  } catch (cause) {
    if (current === revision) subjectError.value = requestFailure(cause).message
  } finally {
    if (current === revision) subjectLoading.value = false
  }
}
const equipmentFields = [
  { key: 'myRig', label: '我方设备', field: 'RIG', modelsOnly: true, candidates: 'rigs' },
  { key: 'rig', label: '对方设备', field: 'RIG', modelsOnly: false },
  {
    key: 'myAntenna',
    label: '我方天线',
    field: 'ANTENNA',
    modelsOnly: true,
    candidates: 'antennas',
  },
  { key: 'antenna', label: '对方天线', field: 'ANTENNA', modelsOnly: false },
  {
    key: 'myFeedline',
    label: '我方馈线',
    field: 'FEEDLINE',
    modelsOnly: true,
    candidates: 'feedlines',
  },
  { key: 'feedline', label: '对方馈线', field: 'FEEDLINE', modelsOnly: false },
] as const
type ActivityCandidateField =
  | 'myRig'
  | 'myAntenna'
  | 'myFeedline'
  | 'txPwr'
  | 'myCity'
  | 'myGridsquare'

function candidateOptions(key: keyof ActivityCandidates) {
  const values = props.activityCandidates?.[key] ?? []
  return [
    { label: '选择活动候选…', value: '' },
    ...values.map((value) => ({ label: value, value })),
  ]
}

function candidateList(values: string[]) {
  return [
    { label: '选择活动候选…', value: '' },
    ...values.map((value) => ({ label: value, value })),
  ]
}

function equipmentCandidateValues(item: (typeof equipmentFields)[number]): string[] {
  return 'candidates' in item ? (props.activityCandidates?.[item.candidates] ?? []) : []
}

function selectEquipmentCandidate(key: (typeof equipmentFields)[number]['key'], value: unknown) {
  if (key === 'myRig' || key === 'myAntenna' || key === 'myFeedline') {
    selectActivityCandidate(key, value)
  }
}

function selectActivityCandidate(field: ActivityCandidateField, value: unknown) {
  if (props.disabled || typeof value !== 'string' || !value) return
  form.value[field] = value
}
</script>

<template>
  <VCard title="通联事实">
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.stationCallsign"
        type="text"
        :label="`本次我方完整呼号${allowIncomplete ? '' : ' *'}`"
        :required="!allowIncomplete"
        maxlength="64"
        :delay="0"
        help="填写本次实际使用的完整呼号，保留 /P、/MM 等实际后缀。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.call"
        :readonly="readonlyCall"
        type="text"
        :label="`对方完整呼号${allowIncomplete ? '' : ' *'}`"
        :required="!allowIncomplete"
        maxlength="64"
        :delay="0"
        placeholder="例如 BA1ABC/P"
      />
      <div class="sm:qsl-col-span-2">
        <FormKit
          v-model="form.callSubject"
          outer-class="!qsl-py-0"
          type="text"
          label="对方共享档案主体"
          maxlength="64"
          :delay="0"
          :help="
            referenceEnabled
              ? '普通呼号可自动关联档案。复杂呼号请指定对应档案的那一段呼号。历史记录缺项可保留。'
              : '此处仅更正当前记录，不会补充共享档案。'
          "
        />
        <template v-if="referenceEnabled">
          <VButton
            size="sm"
            :disabled="disabled || subjectLoading || !form.call"
            :loading="subjectLoading"
            @click="suggestSubject"
            >查看主体建议</VButton
          >
          <p v-if="subjectError" role="alert" class="qsl-mt-2 qsl-text-xs qsl-text-red-600">
            {{ subjectError }}
          </p>
          <VButton
            v-if="subjectSuggestion?.subject"
            size="sm"
            :disabled="disabled"
            @click="form.callSubject = subjectSuggestion.subject"
            >采用 {{ subjectSuggestion.subject }}</VButton
          >
          <p
            v-else-if="subjectSuggestion?.requiresSubject"
            class="qsl-mt-2 qsl-text-xs qsl-text-gray-500"
          >
            此完整呼号需要人工指定共享档案主体。
          </p>
        </template>
      </div>
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.qsoDate"
        type="date"
        :label="`通联日期（UTC）${allowIncomplete ? '' : '*'}`"
        :required="!allowIncomplete"
        :delay="0"
        help="录入始终使用 UTC；页面时间显示开关只影响已保存时间的展示。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.timeOn"
        type="text"
        :label="`开始时间（UTC）${allowIncomplete ? '' : '*'}`"
        :required="!allowIncomplete"
        maxlength="8"
        inputmode="text"
        :delay="0"
        placeholder="HH:mm 或 HH:mm:ss"
        help="只知道分钟时不要补写秒数。"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.mode"
        type="text"
        :label="`模式${allowIncomplete ? '' : ' *'}`"
        :required="!allowIncomplete"
        maxlength="32"
        :delay="0"
        placeholder="例如 SSB、CW、FT8"
        :help="allowIncomplete ? '已有历史模式可保留；新填或更改请使用正式 MODE 值。' : undefined"
      />
      <p class="qsl-self-center qsl-pb-4 qsl-text-xs qsl-text-gray-500">
        {{
          allowIncomplete
            ? '缺项可保留未知，保存前需确认；已填资料仍须合法。'
            : '频率与波段至少填写一项；只知道波段时可留空频率。'
        }}
      </p>
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.band"
        type="text"
        label="波段"
        maxlength="32"
        :delay="0"
        placeholder="例如 20m"
      />
      <FormKit
        outer-class="!qsl-py-0"
        v-model="form.freq"
        type="text"
        label="频率（MHz）"
        inputmode="decimal"
        :delay="0"
        placeholder="例如 14.250"
        help="输入 MHz 频率，匹配唯一波段时自动填入。"
      />
    </fieldset>
  </VCard>
  <VCard title="双方位置资料">
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      {{
        allowIncomplete ? '位置缺项可保留未知，保存前需确认。' : '双方各至少填写一项已知资料。'
      }}邮寄地址独立保存，不代表对方架台位置。
    </p>
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <div class="qsl-space-y-2">
        <FormKit
          outer-class="!qsl-py-0"
          v-model="form.myCity"
          type="text"
          label="我方通联地点（城市）"
          maxlength="500"
          :delay="0"
        />
        <FormKit
          v-if="activityCandidates?.cities.length"
          :model-value="''"
          type="select"
          label="活动城市候选"
          :options="candidateOptions('cities')"
          :disabled="disabled"
          :delay="0"
          @update:model-value="selectActivityCandidate('myCity', $event)"
        />
      </div>
      <div class="qsl-space-y-2">
        <FormKit
          outer-class="!qsl-py-0"
          v-model="form.myGridsquare"
          type="text"
          label="我方网格"
          maxlength="8"
          :delay="0"
          placeholder="例如 OM89"
        />
        <FormKit
          v-if="activityCandidates?.gridsquares.length"
          :model-value="''"
          type="select"
          label="活动网格候选"
          :options="candidateOptions('gridsquares')"
          :disabled="disabled"
          :delay="0"
          @update:model-value="selectActivityCandidate('myGridsquare', $event)"
        />
      </div>
      <QsoReferenceField
        v-model="form.qth"
        label="对方通联地点"
        field="QTH"
        :call="form.call"
        :subject="form.callSubject"
        :disabled="disabled"
        :enabled="referenceEnabled"
      />
      <QsoReferenceField
        v-model="form.gridsquare"
        label="对方网格"
        field="GRID"
        :maxlength="8"
        :call="form.call"
        :subject="form.callSubject"
        :disabled="disabled"
        :enabled="referenceEnabled"
      />
      <div class="sm:qsl-col-span-2">
        <FormKit
          outer-class="!qsl-py-0"
          v-model="form.address"
          type="text"
          label="对方邮寄地址"
          maxlength="2000"
          :delay="0"
        />
      </div>
    </fieldset>
  </VCard>
  <VCard title="双方设备与功率">
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      按本次通联实际情况填写，未知留空；功率单位为 W，0 为有效值。
    </p>
    <p v-if="referenceEnabled" class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      联想须选择后才带入。未知型号保留在通联并进入待整理候选，人工采纳后才进入正式型号库。
    </p>
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <div v-for="item in equipmentFields" :key="item.key" class="qsl-space-y-2">
        <QsoReferenceField
          v-model="form[item.key]"
          :label="item.label"
          :field="item.field"
          :call="form.call"
          :subject="form.callSubject"
          :disabled="disabled"
          :enabled="referenceEnabled"
          :models-only="item.modelsOnly"
        />
        <FormKit
          v-if="equipmentCandidateValues(item).length"
          :model-value="''"
          type="select"
          :label="`活动${item.label}候选`"
          :options="candidateList(equipmentCandidateValues(item))"
          :disabled="disabled"
          :delay="0"
          @update:model-value="selectEquipmentCandidate(item.key, $event)"
        />
      </div>
      <FormKit
        v-model="form.txPwr"
        outer-class="!qsl-py-0"
        type="text"
        label="我方发射功率（W）"
        inputmode="decimal"
        :delay="0"
      />
      <FormKit
        v-if="activityCandidates?.powers.length"
        :model-value="''"
        type="select"
        label="活动功率候选"
        :options="candidateOptions('powers')"
        :disabled="disabled"
        :delay="0"
        @update:model-value="selectActivityCandidate('txPwr', $event)"
      />
      <QsoReferenceField
        v-model="form.rxPwr"
        label="对方发射功率（W）"
        field="POWER"
        :call="form.call"
        :subject="form.callSubject"
        :disabled="disabled"
        :enabled="referenceEnabled"
      />
    </fieldset>
  </VCard>
  <QsoAdditionalFields v-model="form" :disabled="disabled" />
</template>
