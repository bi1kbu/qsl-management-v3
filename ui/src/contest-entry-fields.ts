import type { ContestPresetField } from './activity-api'
import type { QsoInput } from './api'
import { qsoDetailFields, type QsoDetailsInput } from './qso-details'

const formFields = {
  MY_CITY: 'myCity',
  MY_GRIDSQUARE: 'myGridsquare',
  QTH: 'qth',
  ADDRESS: 'address',
  GRIDSQUARE: 'gridsquare',
  MY_RIG: 'myRig',
  MY_ANTENNA: 'myAntenna',
  TX_PWR: 'txPwr',
  RIG: 'rig',
  ANTENNA: 'antenna',
  RX_PWR: 'rxPwr',
} as const
const formFieldByAdif = new Map<string, (typeof formFields)[keyof typeof formFields]>(
  Object.entries(formFields),
)
const detailFieldByAdif = new Map<string, keyof QsoDetailsInput>(
  qsoDetailFields
    .filter(({ key }) => !key.endsWith('Length'))
    .map(({ key }) => [key.replace(/[A-Z]/g, (letter) => `_${letter}`).toUpperCase(), key]),
)

export function isMappedEntryField(adifKey: string) {
  return formFieldByAdif.has(adifKey) || detailFieldByAdif.has(adifKey)
}

export function submittedEntryValues(
  fields: readonly ContestPresetField[],
  values: Record<string, string>,
  completeRegularForm: boolean,
) {
  const submitted: Record<string, string> = {}
  for (const { adifKey, hidden, defaultValue } of fields) {
    if (completeRegularForm && isMappedEntryField(adifKey)) continue
    const value = !completeRegularForm && hidden ? defaultValue : values[adifKey]
    if (value != null) submitted[adifKey] = value
  }
  return submitted
}

export function entryFieldValue(form: QsoInput, extras: Record<string, string>, adifKey: string) {
  const field = formFieldByAdif.get(adifKey)
  if (field) return form[field]
  const detail = detailFieldByAdif.get(adifKey)
  if (!detail) return extras[adifKey] ?? ''
  const value = form.details?.[detail] ?? ''
  if (detail === 'qsoDateOff' && /^\d{4}-\d{2}-\d{2}$/.test(value)) return value.replace(/-/g, '')
  if (detail === 'timeOff' && /^\d{2}:\d{2}(?::\d{2})?$/.test(value)) return value.replace(/:/g, '')
  return value
}

/** Preset and complete views use the same draft for mapped QSO facts. */
export function writeEntryField(
  form: QsoInput,
  extras: Record<string, string>,
  adifKey: string,
  value: string,
) {
  const field = formFieldByAdif.get(adifKey)
  if (field) {
    form[field] = value
    return
  }
  const detail = detailFieldByAdif.get(adifKey)
  if (!detail) {
    extras[adifKey] = value
    return
  }
  let input = value
  if (detail === 'qsoDateOff') input = value.replace(/^(\d{4})(\d{2})(\d{2})$/, '$1-$2-$3')
  if (detail === 'timeOff')
    input = value.replace(/^(\d{2})(\d{2})(\d{2})?$/, (_, h, m, s) =>
      [h, m, s].filter(Boolean).join(':'),
    )
  form.details = { ...form.details, [detail]: input }
}

export function contestOptions(field: ContestPresetField | undefined, current: string) {
  let values: { label: string; value: string }[]
  if (field?.type === 'BOOLEAN') {
    values = [
      { value: 'Y', label: '是' },
      { value: 'N', label: '否' },
    ]
  } else if (field?.type === 'CHOICE') {
    values = (field.options ?? []).map((value) => ({ value, label: value }))
  } else {
    return undefined
  }
  return [
    { value: '', label: '请选择' },
    ...(current && !values.some(({ value }) => value === current)
      ? [{ value: current, label: `当前填写值：${current}` }]
      : []),
    ...values,
  ]
}

export function contestInputHint(field: ContestPresetField | undefined) {
  if (field?.type === 'INTEGER' || field?.type === 'NUMBER') {
    const hints = [
      ...(field.type === 'INTEGER' ? ['整数'] : []),
      ...(field.min == null ? [] : [`最小 ${field.min}`]),
      ...(field.max == null ? [] : [`最大 ${field.max}`]),
    ]
    return hints.length ? hints.join(' · ') : undefined
  }
  return field?.maxLength == null ? undefined : `最多 ${field.maxLength} 字`
}
