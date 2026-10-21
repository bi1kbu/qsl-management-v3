import type { Activity } from './activity-api'
import type { QsoInput } from './api'

type TemplateField =
  | 'stationCallsign'
  | 'myRig'
  | 'myAntenna'
  | 'myFeedline'
  | 'txPwr'
  | 'myCity'
  | 'myGridsquare'

export interface TemplateDifference {
  field: TemplateField
  label: string
  current: string
  proposed: string
}

export function activityTemplatePlan(
  form: QsoInput,
  callsign: string,
  activity: Pick<Activity, 'callsignSuffix' | 'template'>,
) {
  const suffix = activity.callsignSuffix?.replace(/^\/+/, '') || ''
  const values: Record<TemplateField, string | null | undefined> = {
    stationCallsign: suffix ? `${callsign}/${suffix}` : callsign,
    myRig: activity.template?.myRig,
    myAntenna: activity.template?.myAntenna,
    myFeedline: activity.template?.myFeedline,
    txPwr: activity.template?.txPwr,
    myCity: activity.template?.myCity,
    myGridsquare: activity.template?.myGridsquare,
  }
  const labels: Record<TemplateField, string> = {
    stationCallsign: '本次我方完整呼号',
    myRig: '我方设备',
    myAntenna: '我方天线',
    myFeedline: '我方馈线',
    txPwr: '我方发射功率（W）',
    myCity: '我方通联地点',
    myGridsquare: '我方网格',
  }
  const filled = { ...form }
  const differences: TemplateDifference[] = []
  for (const field of Object.keys(values) as TemplateField[]) {
    const proposed = values[field]
    // 缺少模板值表示未知，不清除本次已经填写的实际资料。
    if (!proposed?.trim()) continue
    if (!form[field].trim()) filled[field] = proposed
    else if (form[field] !== proposed) {
      differences.push({ field, label: labels[field], current: form[field], proposed })
    }
  }
  return { filled, differences }
}

export function applyActivityTemplate(
  plan: ReturnType<typeof activityTemplatePlan>,
  overwrite: boolean,
): QsoInput {
  const result = { ...plan.filled }
  if (overwrite) {
    for (const difference of plan.differences) result[difference.field] = difference.proposed
  }
  return result
}
