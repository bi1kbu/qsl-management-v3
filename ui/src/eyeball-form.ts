import type {
  EyeballActivityDefaults,
  EyeballFields,
  EyeballKind,
  OfflineExchange,
} from './eyeball-api'
import { displayQsoTime } from './time-display'

export const emptyEyeballFields = (stationCallsign = ''): EyeballFields => ({
  stationCallsign,
  call: '',
  exchangeDate: '',
  exchangeTime: '',
  location: '',
  message: '',
  myCity: '',
  myCityIntl: '',
})
export const emptyEyeballActivityDefaults = (): EyeballActivityDefaults => ({
  exchangeDate: '',
  exchangeTime: '',
  myCity: '',
  myCityIntl: '',
  message: '',
})

export const eyeballDefaultLabels = {
  exchangeDate: '交换日期（UTC）',
  exchangeTime: '交换时间（UTC）',
  myCity: '我方 QTH（中文）',
  myCityIntl: '我方 QTH（英文）',
  message: '卡面留言',
} satisfies Record<keyof EyeballActivityDefaults, string>

export interface EyeballDefaultChange {
  field: keyof EyeballActivityDefaults
  label: string
  before: string
  after: string
}
export function eyeballDefaultChanges(fields: EyeballFields, defaults: EyeballActivityDefaults) {
  const empty: EyeballDefaultChange[] = []
  const conflicts: EyeballDefaultChange[] = []
  for (const field of Object.keys(eyeballDefaultLabels) as (keyof EyeballActivityDefaults)[]) {
    const before = fields[field] ?? ''
    const after = defaults[field]?.trim()
    if (after && before.trim() !== after) {
      const change = { field, label: eyeballDefaultLabels[field], before, after }
      if (before.trim()) conflicts.push(change)
      else empty.push(change)
    }
  }
  return { empty, conflicts }
}
export function eyeballFormErrors(fields: EyeballFields): string[] {
  const errors: string[] = []
  if (!fields.stationCallsign?.trim()) errors.push('请填写我方完整呼号。')
  if (!fields.call?.trim()) errors.push('请填写对方完整呼号。')
  if (
    fields.exchangeDate?.startsWith('0000-') ||
    !displayQsoTime(fields.exchangeDate, fields.exchangeTime, 'UTC')
  ) {
    errors.push('请填写有效的交换日期和时间（UTC），时间支持 HH:mm 或 HH:mm:ss。')
  }
  return errors
}

export const emptyOfflineExchange = (): OfflineExchange => ({
  occasion: '',
  ownGiving: 'UNKNOWN',
  partnerGiving: 'UNKNOWN',
  note: '',
})
export function eyeballOccasionErrors(kind: EyeballKind, occasion: string | null): string[] {
  return kind === 'OFFLINE' && !occasion?.trim() ? ['请填写交换场合名称。'] : []
}
export function eyeballCardType(kind: EyeballKind) {
  return kind === 'OFFLINE' ? ('EYEBALL_OFFLINE' as const) : ('EYEBALL_ONLINE' as const)
}
