import type { Activity } from './activity-api'
import type { QsoInput } from './api'

const fields = [
  { field: 'myRig', key: 'rigs', label: '我方设备' },
  { field: 'myAntenna', key: 'antennas', label: '我方天线' },
  { field: 'myFeedline', key: 'feedlines', label: '我方馈线' },
  { field: 'txPwr', key: 'powers', label: '我方发射功率（W）' },
  { field: 'myCity', key: 'cities', label: '我方通联地点' },
  { field: 'myGridsquare', key: 'gridsquares', label: '我方网格' },
] as const

export interface ActivityDefaultChange {
  field: 'stationCallsign' | (typeof fields)[number]['field']
  label: string
  before: string
  after: string
}

/** 默认值由活动接口确定；这里只比较表单，不推断未指定的候选。 */
export function activityDefaultChanges(
  form: QsoInput,
  callsign: string,
  activity: Pick<Activity, 'callsignSuffix' | 'defaults'>,
) {
  const suffix = activity.callsignSuffix?.replace(/^\/+/, '')
  const values = [
    {
      field: 'stationCallsign' as const,
      label: '本次我方完整呼号',
      value: suffix ? `${callsign}/${suffix}` : callsign,
    },
    ...fields.map(({ field, key, label }) => ({ field, label, value: activity.defaults[key] })),
  ]
  const empty: ActivityDefaultChange[] = []
  const conflicts: ActivityDefaultChange[] = []
  for (const { field, label, value } of values) {
    if (!value || form[field].trim() === value) continue
    const change = { field, label, before: form[field], after: value }
    if (form[field].trim()) conflicts.push(change)
    else empty.push(change)
  }
  return { empty, conflicts }
}
