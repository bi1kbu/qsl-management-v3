import type { EyeballFields, EyeballKind, OfflineExchange } from './eyeball-api'
import { displayQsoTime } from './time-display'

export const emptyEyeballFields = (stationCallsign = ''): EyeballFields => ({
  stationCallsign,
  call: '',
  exchangeDate: '',
  exchangeTime: '',
  location: '',
  message: '',
})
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
