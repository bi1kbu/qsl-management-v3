<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, onMounted, ref, watch } from 'vue'
import type { QsoInput } from '../api'
import { requestFailure } from '../api'
import { qsoDetailFields, type QsoDetailsInput } from '../qso-details'
import {
  bandsForFrequency,
  frequencyMatchesBand,
  getQsoFieldOptions,
  nextDerivedBand,
  type QsoFieldOptions,
} from '../qso-field-options'
import ClockTimePicker from './ClockTimePicker.vue'

const form = defineModel<QsoInput>({ required: true })
const props = defineProps<{ disabled: boolean }>()
type FieldKey = keyof QsoDetailsInput

const fieldGroups: { title: string; key: string; fields: FieldKey[] }[] = [
  {
    title: '常用补充',
    key: 'common',
    fields: [
      'operator',
      'ownerCallsign',
      'qsoDateOff',
      'timeOff',
      'submode',
      'freqRx',
      'bandRx',
      'rstSent',
      'rstRcvd',
      'name',
      'age',
      'comment',
      'notes',
      'qslmsg',
      'qslVia',
    ],
  },
  {
    title: '设备细节',
    key: 'equipment',
    fields: ['myAntennaLength', 'myFeedlineLength', 'antennaLength', 'feedlineLength'],
  },
  {
    title: '传播与竞赛',
    key: 'propagation',
    fields: ['propMode', 'satMode', 'satName', 'contestId', 'srx', 'stx'],
  },
  {
    title: '地区与国际业余无线电标识',
    key: 'regions',
    fields: ['arrlSect', 'cnty', 'cont', 'cqz', 'dxcc', 'iota', 'ituz', 'pfx', 'state', 'tenTen'],
  },
  {
    title: '国际来源字段',
    key: 'international',
    fields: [
      'qthIntl',
      'addressIntl',
      'myCityIntl',
      'myRigIntl',
      'myAntennaIntl',
      'rigIntl',
      'nameIntl',
      'commentIntl',
      'notesIntl',
      'qslmsgIntl',
    ],
  },
]
const fieldByKey = new Map<FieldKey, (typeof qsoDetailFields)[number]>(
  qsoDetailFields.map((field) => [field.key, field]),
)
const options = ref<QsoFieldOptions>()
const optionsError = ref('')
const loadingOptions = ref(false)
const candidates = ref<{ tx: string[]; rx: string[] }>({ tx: [], rx: [] })
const pendingFrequency = {
  tx: undefined as string | undefined,
  rx: undefined as string | undefined,
}
const inferredBand: Partial<Record<'tx' | 'rx', string>> = {}

function chooseByFrequency(side: 'tx' | 'rx', frequency: string) {
  if (!options.value) {
    pendingFrequency[side] = frequency
    return
  }
  pendingFrequency[side] = undefined
  const matches = bandsForFrequency(frequency, options.value.bands)
  candidates.value[side] = matches.length > 1 ? matches : []
  const current = side === 'tx' ? form.value.band : detailValue('bandRx')
  const next = nextDerivedBand(matches, current, inferredBand[side])
  if (props.disabled || next === undefined || next === current) return
  inferredBand[side] = next || undefined
  if (side === 'tx') form.value.band = next
  else setDetail('bandRx', next)
}

function applyPendingFrequencies() {
  if (pendingFrequency.tx !== undefined) chooseByFrequency('tx', pendingFrequency.tx)
  if (pendingFrequency.rx !== undefined) chooseByFrequency('rx', pendingFrequency.rx)
}

async function loadOptions() {
  if (loadingOptions.value) return
  loadingOptions.value = true
  optionsError.value = ''
  try {
    options.value = await getQsoFieldOptions()
    applyPendingFrequencies()
  } catch (error) {
    optionsError.value = requestFailure(error).message
  } finally {
    loadingOptions.value = false
  }
}
onMounted(loadOptions)

function detailValue(key: FieldKey): string {
  return form.value.details?.[key] ?? ''
}

function setDetail(key: FieldKey, value: unknown) {
  if (props.disabled) return
  form.value.details = {
    ...(form.value.details ?? {}),
    [key]: value == null ? null : String(value),
  }
}

function enumValues(key: FieldKey): string[] | undefined {
  if (!options.value) return undefined
  if (key === 'propMode') return options.value.propModes
  if (key === 'cont') return options.value.continents
  if (key === 'arrlSect') return options.value.arrlSections
  if (key === 'submode') {
    const mode = form.value.mode.trim().toUpperCase()
    return options.value.modes[mode]
  }
  return undefined
}

function inputType(key: FieldKey): string {
  const field = fieldByKey.get(key)
  return enumValues(key) ? 'select' : (field?.type ?? 'text')
}

function inputMode(key: FieldKey): string | undefined {
  const field = fieldByKey.get(key)
  return field && 'inputmode' in field ? field.inputmode : undefined
}

function selectOptions(key: FieldKey) {
  const values = enumValues(key)
  if (!values) return []
  const current = detailValue(key).trim()
  const includesCurrent = current && !values.includes(current)
  return [
    { label: '请选择', value: '' },
    ...(includesCurrent ? [{ label: `保留当前值：${current}`, value: current }] : []),
    ...values.map((value) => ({ label: value, value })),
  ]
}

function setCandidate(side: 'tx' | 'rx', value: string) {
  if (props.disabled || !value) return
  delete inferredBand[side]
  if (side === 'tx') form.value.band = value
  else setDetail('bandRx', value)
  candidates.value[side] = []
  form.value.confirmFrequencyConflict = false
}

watch(
  () =>
    [
      form.value,
      form.value.freq,
      form.value.band,
      form.value.details?.freqRx,
      form.value.details?.bandRx,
    ] as const,
  ([record, freq, band, freqRx, bandRx], previous) => {
    if (!previous || record !== previous[0]) {
      candidates.value = { tx: [], rx: [] }
      pendingFrequency.tx = undefined
      pendingFrequency.rx = undefined
      delete inferredBand.tx
      delete inferredBand.rx
      return
    }
    const txFrequencyChanged = freq !== previous[1]
    const rxFrequencyChanged = freqRx !== previous[3]
    if (band !== previous[2] && band !== inferredBand.tx) delete inferredBand.tx
    if (bandRx !== previous[4] && bandRx !== inferredBand.rx) delete inferredBand.rx
    if (txFrequencyChanged) {
      chooseByFrequency('tx', freq)
    } else if (band !== previous[2]) candidates.value.tx = []
    if (rxFrequencyChanged) {
      chooseByFrequency('rx', freqRx ?? '')
    } else if (bandRx !== previous[4]) candidates.value.rx = []
    if (
      txFrequencyChanged ||
      rxFrequencyChanged ||
      band !== previous[2] ||
      bandRx !== previous[4]
    ) {
      record.confirmFrequencyConflict = false
    }
  },
)

const txConflict = computed(() =>
  Boolean(
    options.value &&
    form.value.freq.trim() &&
    form.value.band.trim() &&
    !frequencyMatchesBand(form.value.freq, form.value.band, options.value.bands),
  ),
)
const rxConflict = computed(() => {
  const frequency = form.value.details?.freqRx?.trim() ?? ''
  const band = form.value.details?.bandRx?.trim() ?? ''
  return Boolean(
    options.value &&
    frequency &&
    band &&
    !frequencyMatchesBand(frequency, band, options.value.bands),
  )
})
const frequencyConflict = computed(() => txConflict.value || rxConflict.value)
</script>

<template>
  <VCard title="ADIF 通联补充字段">
    <p class="qsl-mb-4 qsl-text-xs qsl-text-gray-500">
      扩展资料按原值保存。结束时间仍显示为 UTC；国际来源字段与普通资料分开填写。
    </p>
    <p v-if="optionsError" role="alert" class="qsl-mb-3 qsl-text-sm qsl-text-red-600">
      读取规范选项失败：{{ optionsError }}
      <VButton size="sm" :disabled="loadingOptions" @click="loadOptions">重试</VButton>
    </p>
    <VAlert
      v-if="frequencyConflict"
      :closable="false"
      type="warning"
      title="频率与手填波段不一致"
      description="请核对发射和接收频率与波段。若需保留当前两项，可明确勾选确认；修改任一频率或波段会撤销确认。"
    />
    <label
      v-if="frequencyConflict"
      class="qsl-mt-3 qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
    >
      <input v-model="form.confirmFrequencyConflict" type="checkbox" :disabled="disabled" />
      确认保留当前频率与波段
    </label>
    <p v-if="candidates.tx.length" class="qsl-mt-3 qsl-text-sm" role="status">
      发射频率对应多个波段，请选择：
      <button
        v-for="band in candidates.tx"
        :key="band"
        type="button"
        class="qsl-ml-2 qsl-underline"
        :disabled="disabled"
        @click="setCandidate('tx', band)"
      >
        {{ band }}
      </button>
    </p>
    <p v-if="candidates.rx.length" class="qsl-mt-2 qsl-text-sm" role="status">
      接收频率对应多个波段，请选择：
      <button
        v-for="band in candidates.rx"
        :key="band"
        type="button"
        class="qsl-ml-2 qsl-underline"
        :disabled="disabled"
        @click="setCandidate('rx', band)"
      >
        {{ band }}
      </button>
    </p>
    <details v-for="group in fieldGroups" :key="group.key" class="qsl-mt-4">
      <summary class="qsl-cursor-pointer qsl-font-medium">{{ group.title }}</summary>
      <fieldset
        :disabled="disabled"
        class="qsl-mt-3 qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
      >
        <div v-for="key in group.fields" :key="key" class="qsl-min-w-0">
          <ClockTimePicker
            v-if="inputType(key) === 'time'"
            :model-value="detailValue(key)"
            :label="fieldByKey.get(key)?.label ?? ''"
            :disabled="disabled"
            @update:model-value="setDetail(key, $event)"
          />
          <FormKit
            v-else
            outer-class="!qsl-py-0"
            :model-value="detailValue(key)"
            :type="inputType(key)"
            :label="fieldByKey.get(key)?.label"
            :options="selectOptions(key)"
            :inputmode="inputMode(key)"
            :delay="0"
            @update:model-value="setDetail(key, $event)"
          />
        </div>
      </fieldset>
    </details>
  </VCard>
</template>
