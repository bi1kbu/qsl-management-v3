<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { api, requestFailure, type QsoInput, type ReferenceSuggestions } from '../api'
import type { ActivityCandidates, ContestPresetField } from '../activity-api'
import { isContestCoreField, type ContestCoreKey } from '../activity-form-defaults'
import { contestInputHint, contestOptions, isMappedEntryField } from '../contest-entry-fields'
import {
  hasSystemFieldLayout,
  isSystemPresetKey,
  missingSystemFields,
} from '../contest-preset-form'
import QsoReferenceField from './QsoReferenceField.vue'
import QsoPowerField from './QsoPowerField.vue'
import QsoAdditionalFields from './QsoAdditionalFields.vue'
import QsoContestFields from './QsoContestFields.vue'
import QsoCoreField from './QsoCoreField.vue'

const form = defineModel<QsoInput>({ required: true })
const contestValues = defineModel<Record<string, string>>('contestValues', { default: () => ({}) })
const props = withDefaults(
  defineProps<{
    disabled: boolean
    referenceEnabled?: boolean
    activityCandidates?: ActivityCandidates
    allowIncomplete?: boolean
    readonlyCall?: boolean
    newEntry?: boolean
    edition?: 'standard' | 'full' | 'contest'
    contestFields?: readonly ContestPresetField[]
  }>(),
  { referenceEnabled: false, allowIncomplete: false, edition: 'full' },
)
const contestRules = computed(
  () =>
    new Map(
      (props.edition === 'contest' ? (props.contestFields ?? []) : [])
        .filter(({ type }) => type !== 'SYSTEM')
        .map((field) => [field.adifKey, field]),
    ),
)
const usesPreset = computed(() => props.edition !== 'full' && props.newEntry)
const modeCatalog = ref<Record<string, string[]>>()
const showSubmode = computed(
  () => !usesPreset.value || !props.contestFields?.some(({ adifKey }) => adifKey === 'SUBMODE'),
)
const visiblePresetFields = computed(() =>
  (props.contestFields ?? []).filter(({ hidden }) => !usesPreset.value || !hidden),
)
const contestDetails = computed(() =>
  visiblePresetFields.value.filter(
    ({ adifKey }) =>
      !isContestCoreField(adifKey) && (props.edition !== 'full' || !isMappedEntryField(adifKey)),
  ),
)
const usesSystemLayout = computed(
  () => usesPreset.value && hasSystemFieldLayout(props.contestFields ?? []),
)
const entryFields = computed(() => {
  if (!usesSystemLayout.value) return contestDetails.value
  const fields = visiblePresetFields.value
  return [
    ...missingSystemFields(fields),
    ...fields.filter(({ adifKey }) => !isContestCoreField(adifKey) || isSystemPresetKey(adifKey)),
  ]
})
const legacyMiddleFields = ['QSO_DATE', 'TIME_ON', 'MODE'] as const
function contestFieldProps(key: ContestCoreKey, current: string, required = false) {
  const field = contestRules.value.get(key)
  if (!field) return {}
  const options = contestOptions(field, current)
  const help = contestInputHint(field)
  const requiredHere =
    !(props.newEntry && key === 'STATION_CALLSIGN') && (required || field.required)
  return {
    label: `${field.name}${requiredHere ? ' *' : ''}`,
    required: requiredHere,
    ...(options ? { type: 'select', options } : {}),
    ...(field.maxLength == null ? {} : { maxlength: field.maxLength }),
    ...(help ? { help } : {}),
  }
}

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
  { key: 'myFeedline', label: '我方馈线', candidates: 'feedlines' },
  { key: 'feedline', label: '对方馈线' },
] as const
const displayedEquipment = computed(() =>
  props.edition === 'standard'
    ? equipmentFields.filter(({ key }) => key === 'myRig' || key === 'myAntenna')
    : equipmentFields,
)
type ActivityCandidateField = 'myFeedline' | 'txPwr' | 'myCity' | 'myGridsquare'

function candidateOptions(key: keyof ActivityCandidates) {
  const values = props.activityCandidates?.[key] ?? []
  return [
    { label: '选择活动候选…', value: '' },
    ...values.map((value) => ({ label: value, value })),
  ]
}

function equipmentCandidateValues(item: (typeof equipmentFields)[number]): string[] {
  return 'candidates' in item ? (props.activityCandidates?.[item.candidates] ?? []) : []
}

function selectActivityCandidate(field: ActivityCandidateField, value: unknown) {
  if (props.disabled || typeof value !== 'string' || !value) return
  form.value[field] = value
}
</script>

<template>
  <VCard
    v-if="!usesSystemLayout || form.call.includes('/')"
    :title="!newEntry ? '通联事实' : usesSystemLayout ? '对方共享档案' : '日志录入字段'"
  >
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <FormKit
        v-if="!newEntry"
        outer-class="!qsl-py-0"
        v-model="form.stationCallsign"
        type="text"
        :label="`本次我方完整呼号${allowIncomplete ? '' : ' *'}`"
        :required="!allowIncomplete"
        maxlength="64"
        :delay="0"
        help="填写本次实际使用的完整呼号，保留 /P、/MM 等实际后缀。"
        v-bind="contestFieldProps('STATION_CALLSIGN', form.stationCallsign, !allowIncomplete)"
      />
      <QsoCoreField
        v-if="!usesSystemLayout"
        field-key="CALL"
        v-model="form"
        :rule="contestRules.get('CALL')"
        :allow-incomplete="allowIncomplete"
        :disabled="disabled"
        :new-entry="newEntry"
        :readonly-call="readonlyCall"
      />
      <div v-if="edition === 'full' || form.call.includes('/')" class="sm:qsl-col-span-2">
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
      <template v-if="!usesSystemLayout">
        <QsoCoreField
          v-for="coreKey in legacyMiddleFields"
          :key="coreKey"
          :field-key="coreKey"
          v-model="form"
          :rule="contestRules.get(coreKey)"
          :allow-incomplete="allowIncomplete"
          :disabled="disabled"
          :new-entry="newEntry"
          :mode-catalog="modeCatalog"
          :show-submode="showSubmode"
        />
      </template>
      <p v-if="!newEntry" class="qsl-self-center qsl-pb-4 qsl-text-xs qsl-text-gray-500">
        {{
          allowIncomplete
            ? '缺项可保留未知，保存前需确认；已填资料仍须合法。'
            : '频率与波段至少填写一项；只知道波段时可留空频率。'
        }}
      </p>
      <FormKit
        v-if="!newEntry"
        outer-class="!qsl-py-0"
        v-model="form.band"
        type="text"
        label="波段"
        maxlength="32"
        :delay="0"
        placeholder="例如 20m"
        v-bind="contestFieldProps('BAND', form.band)"
      />
      <QsoCoreField
        v-if="!usesSystemLayout"
        field-key="FREQ"
        v-model="form"
        :rule="contestRules.get('FREQ')"
        :allow-incomplete="allowIncomplete"
        :disabled="disabled"
        :new-entry="newEntry"
      />
      <p
        v-if="newEntry && form.band && !usesSystemLayout"
        class="qsl-self-center qsl-text-xs qsl-text-gray-500"
      >
        自动计算波段：{{ form.band }}
      </p>
    </fieldset>
  </VCard>
  <VCard v-if="edition !== 'contest' && !usesPreset" title="双方位置资料">
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      {{
        allowIncomplete
          ? '位置缺项可保留未知，保存前需确认。'
          : newEntry
            ? '按已知资料填写双方通联地点或网格。'
            : '双方各至少填写通联地点或网格中的一项。'
      }}
      <template v-if="edition === 'full'">邮寄地址独立保存，不代表对方架台位置。</template>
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
      <div v-if="edition === 'full'" class="sm:qsl-col-span-2">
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
  <VCard
    v-if="edition !== 'contest' && !usesPreset"
    :title="edition === 'standard' ? '设备、天线与功率' : '双方设备与功率'"
  >
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      功率可填写瓦数（含 0），或选择 H、M、L 档。未知请留空。
    </p>
    <p v-if="referenceEnabled" class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      未匹配的设备和天线型号会保留在通联，并进入待整理列表。馈线可直接填写。
    </p>
    <fieldset
      :disabled="disabled"
      class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
    >
      <div v-for="item in displayedEquipment" :key="item.key" class="qsl-space-y-2">
        <QsoReferenceField
          v-if="'field' in item"
          v-model="form[item.key]"
          :label="item.label"
          :field="item.field"
          :call="form.call"
          :subject="form.callSubject"
          :disabled="disabled"
          :enabled="referenceEnabled"
          :models-only="item.modelsOnly"
          :activity-options="equipmentCandidateValues(item)"
        />
        <FormKit
          v-else
          v-model="form[item.key]"
          outer-class="!qsl-py-0"
          type="text"
          :label="item.label"
          maxlength="500"
          :delay="0"
        />
        <FormKit
          v-if="item.key === 'myFeedline' && activityCandidates?.feedlines.length"
          :model-value="''"
          type="select"
          :label="`活动${item.label}候选`"
          :options="candidateOptions('feedlines')"
          :disabled="disabled"
          :delay="0"
          @update:model-value="selectActivityCandidate('myFeedline', $event)"
        />
      </div>
      <div class="qsl-space-y-2">
        <QsoPowerField v-model="form.txPwr" label="我方发射功率" :disabled="disabled" />
        <FormKit
          v-if="activityCandidates?.powers.length"
          :model-value="''"
          type="select"
          label="活动功率候选（W）"
          :options="candidateOptions('powers')"
          :disabled="disabled"
          :delay="0"
          @update:model-value="selectActivityCandidate('txPwr', $event)"
        />
      </div>
      <QsoPowerField
        v-model="form.rxPwr"
        label="对方发射功率"
        :call="form.call"
        :subject="form.callSubject"
        :disabled="disabled"
        :reference-enabled="referenceEnabled"
      />
    </fieldset>
  </VCard>
  <QsoContestFields
    v-if="entryFields.length"
    v-model="contestValues"
    :disabled="disabled"
    :fields="entryFields"
    :title="usesSystemLayout ? '日志录入字段' : edition === 'contest' ? '竞赛字段' : '活动补充字段'"
    :call="form.call"
    :subject="form.callSubject"
    :reference-enabled="referenceEnabled"
    :activity-candidates="activityCandidates"
    :mode="form.mode"
    :mode-catalog="modeCatalog"
  >
    <template #system-field="{ fieldKey }">
      <QsoCoreField
        v-model="form"
        :field-key="fieldKey"
        :rule="contestRules.get(fieldKey)"
        :allow-incomplete="allowIncomplete"
        :disabled="disabled"
        :new-entry="newEntry"
        :readonly-call="readonlyCall"
        :mode-catalog="modeCatalog"
        :show-submode="showSubmode"
      />
      <p v-if="fieldKey === 'FREQ' && form.band" class="qsl-text-xs qsl-text-gray-500">
        自动计算波段：{{ form.band }}
      </p>
    </template>
  </QsoContestFields>
  <QsoAdditionalFields
    v-model="form"
    v-model:contest-values="contestValues"
    :disabled="disabled"
    :edition="edition"
    :contest-rx-band="contestDetails.some(({ adifKey }) => adifKey === 'BAND_RX')"
    :automatic-tx-band="newEntry"
    @mode-catalog="modeCatalog = $event"
  />
</template>
