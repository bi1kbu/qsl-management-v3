import type { Activity, ContestPresetField } from './activity-api'
import type { QsoInput } from './api'

const fields = [
  { field: 'myRig', key: 'rigs', adifKey: 'MY_RIG', label: '我方设备' },
  { field: 'myAntenna', key: 'antennas', adifKey: 'MY_ANTENNA', label: '我方天线' },
  { field: 'myFeedline', key: 'feedlines', adifKey: 'MY_FEEDLINE', label: '我方馈线' },
  { field: 'txPwr', key: 'powers', adifKey: 'TX_PWR', label: '我方发射功率（W）' },
  { field: 'myCity', key: 'cities', adifKey: 'MY_CITY', label: '我方通联地点' },
  { field: 'myGridsquare', key: 'gridsquares', adifKey: 'MY_GRIDSQUARE', label: '我方网格' },
] as const
const regularDefaultFields = [{ field: 'mode', adifKey: 'MODE', label: '模式' }] as const
export const contestCoreFields = {
  QSO_DATE: 'qsoDate',
  TIME_ON: 'timeOn',
  STATION_CALLSIGN: 'stationCallsign',
  CALL: 'call',
  MODE: 'mode',
  FREQ: 'freq',
  BAND: 'band',
} as const
export type ContestCoreKey = keyof typeof contestCoreFields

export function isContestCoreField(key: string): key is ContestCoreKey {
  return Object.prototype.hasOwnProperty.call(contestCoreFields, key)
}

export function isCallOrFrequency(key: string) {
  return key === 'CALL' || key === 'FREQ'
}

function stationCallsign(callsign: string, suffix: string | null) {
  const suffixText = suffix?.replace(/^\/+/, '')
  return suffixText ? `${callsign}/${suffixText}` : callsign
}

export interface ActivityDefaultChange {
  field: (typeof contestCoreFields)[ContestCoreKey] | (typeof fields)[number]['field']
  label: string
  before: string
  after: string
}

export type EntryDefaultChange =
  | ActivityDefaultChange
  | (Omit<ActivityDefaultChange, 'field'> & { field: string; contestDetail: true })

function partitionDefaults<T extends EntryDefaultChange>(changes: T[]) {
  const empty: T[] = []
  const conflicts: T[] = []
  for (const change of changes) {
    if (!change.after || change.before.trim() === change.after) continue
    if (!change.before.trim()) empty.push(change)
    else conflicts.push(change)
  }
  return { empty, conflicts }
}

/** 默认值由活动接口确定；这里只比较表单，不推断未指定的候选。 */
export function activityDefaultChanges(
  form: QsoInput,
  callsign: string,
  activity: Pick<Activity, 'callsignSuffix' | 'defaults' | 'regularDefaults'>,
) {
  const values = [
    {
      field: 'stationCallsign' as const,
      label: '本次我方完整呼号',
      value: stationCallsign(callsign, activity.callsignSuffix),
    },
    ...fields.map(({ field, key, label }) => ({ field, label, value: activity.defaults[key] })),
    ...regularDefaultFields.map(({ field, label }) => ({
      field,
      label,
      value: activity.regularDefaults?.[field],
    })),
  ]
  return partitionDefaults(
    values.map(({ field, label, value }) => ({
      field,
      label,
      before: form[field],
      after: value ?? '',
    })),
  )
}

export function contestCoreInput(key: ContestCoreKey, value: string) {
  if (key === 'QSO_DATE' && /^\d{8}$/.test(value)) {
    return `${value.slice(0, 4)}-${value.slice(4, 6)}-${value.slice(6)}`
  }
  if (key === 'TIME_ON' && /^\d{4}(?:\d{2})?$/.test(value)) {
    return [value.slice(0, 2), value.slice(2, 4), value.slice(4)].filter(Boolean).join(':')
  }
  return value
}

export function entryTimeMinutes(value: string) {
  const time = contestCoreInput('TIME_ON', value)
  return /^\d{2}:\d{2}(?::\d{2})?$/.test(time) ? time.slice(0, 5) : value
}

export function contestDefaultChanges(
  form: QsoInput,
  details: Record<string, string>,
  callsign: string,
  activity: Pick<Activity, 'callsignSuffix' | 'defaults'>,
  presetFields: readonly ContestPresetField[],
) {
  const ordinaryStation = stationCallsign(callsign, activity.callsignSuffix)
  const changes: EntryDefaultChange[] = [
    {
      field: 'stationCallsign',
      label: '本次我方完整呼号',
      before: form.stationCallsign,
      after:
        presetFields.find(({ adifKey }) => adifKey === 'STATION_CALLSIGN')?.defaultValue ??
        ordinaryStation,
    },
  ]
  for (const { adifKey, name, defaultValue, type } of presetFields) {
    if (
      type === 'SYSTEM' ||
      adifKey === 'STATION_CALLSIGN' ||
      adifKey === 'BAND' ||
      isCallOrFrequency(adifKey)
    )
      continue
    if (isContestCoreField(adifKey)) {
      const field = contestCoreFields[adifKey]
      changes.push({
        field,
        label: name,
        before: form[field],
        after: contestCoreInput(adifKey, defaultValue ?? ''),
      })
    } else {
      const candidate = fields.find((field) => field.adifKey === adifKey)
      changes.push({
        field: adifKey,
        label: name,
        contestDetail: true,
        before: details[adifKey] ?? '',
        after: defaultValue ?? (candidate ? activity.defaults[candidate.key] : null) ?? '',
      })
    }
  }
  return partitionDefaults(changes)
}

/** Apply a configured default in preference to an earlier regular activity default. */
export function regularPresetDefaultChanges(
  form: QsoInput,
  details: Record<string, string>,
  callsign: string,
  activity: Pick<Activity, 'callsignSuffix' | 'defaults' | 'regularDefaults'>,
  presetFields: readonly ContestPresetField[],
) {
  const ordinary = activityDefaultChanges(form, callsign, activity)
  const configured = contestDefaultChanges(form, details, callsign, activity, presetFields)
  const configuredKeys = new Set(
    presetFields.filter(({ defaultValue }) => defaultValue?.trim()).map(({ adifKey }) => adifKey),
  )
  const hasConfiguredDefault = (change: ActivityDefaultChange) =>
    [...fields, ...regularDefaultFields].some(
      ({ field, adifKey }) => field === change.field && configuredKeys.has(adifKey),
    )
  const additional = (change: EntryDefaultChange) =>
    'contestDetail' in change
      ? configuredKeys.has(change.field)
      : change.field !== 'stationCallsign'
  return {
    empty: [
      ...ordinary.empty.filter((item) => !hasConfiguredDefault(item)),
      ...configured.empty.filter(additional),
    ],
    conflicts: [
      ...ordinary.conflicts.filter((item) => !hasConfiguredDefault(item)),
      ...configured.conflicts.filter(additional),
    ],
  }
}
