import type { InstancePermissions } from './api'
import type { ReceivedFields, ReceivedItem, ReceivedSummary } from './received-api'

export type ReceivedType = 'QSL' | 'EYEBALL' | 'OTHER'

export interface ReceivedForm {
  kind: ReceivedType
  call: string
  receivedDate: string
  name: string
  note: string
}

export const emptyReceivedForm = (): ReceivedForm => ({
  kind: 'QSL',
  call: '',
  receivedDate: '',
  name: '',
  note: '',
})

export function receivedTypeText(kind: ReceivedType): string {
  return { QSL: 'QSL 卡', EYEBALL: '眼球卡', OTHER: '其他纪念物' }[kind]
}

export function receivedFormErrors(form: ReceivedForm): string[] {
  const errors: string[] = []
  if (form.kind !== 'OTHER' && form.name) errors.push('只有其他纪念物可以填写具体名称。')
  if (form.kind !== 'OTHER' && !form.call.trim()) errors.push('请填写对方完整呼号。')
  if (!receivedDateValid(form.receivedDate))
    errors.push('请填写有效的收到日期，格式为 YYYY-MM-DD。')
  return errors
}

export function receivedFields(form: ReceivedForm): ReceivedFields {
  return {
    kind: form.kind,
    call: form.call || null,
    receivedDate: form.receivedDate,
    name: form.name || null,
    note: form.note || null,
  }
}
export function receivedToForm(fields: ReceivedFields): ReceivedForm {
  return {
    kind: fields.kind,
    call: fields.call ?? '',
    receivedDate: fields.receivedDate,
    name: fields.name ?? '',
    note: fields.note ?? '',
  }
}
export function receivedSummary(value: ReceivedItem): ReceivedSummary {
  const { fields, images, imageHistory: _history, ...summary } = value
  return {
    ...summary,
    kind: fields.kind,
    call: fields.call,
    receivedDate: fields.receivedDate,
    name: fields.name,
    imageCount: images.length,
  }
}
// 后一次确定拒绝不能否定前一次未知结果；这种情况仍须恢复原创建请求。
export function receivedCreateMustKeepOriginal(
  alreadyUncertain: boolean,
  status: number | undefined,
): boolean {
  return alreadyUncertain || status === undefined || ![400, 401, 403].includes(status)
}

export function canReadDeletedReceived(instance: {
  blocked: boolean
  permissions: Pick<InstancePermissions, 'p03Manage' | 'readAudit'>
}): boolean {
  return instance.permissions.p03Manage || (instance.blocked && instance.permissions.readAudit)
}

export function receivedDateValid(value: string): boolean {
  if (!/^(?!0000)\d{4}-\d{2}-\d{2}$/.test(value)) return false
  // 仅验证真实日历日期，原值不换算时区，也不补出未知时间。
  const date = new Date(value + 'T00:00:00Z')
  return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value
}
