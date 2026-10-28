import type { HandoverStatus } from './card-api'
import { displayQsoTime } from './time-display'
export function handoverStatusText(status: HandoverStatus): string {
  return { NOT_HANDED_OVER: '未面交', HANDED_OVER: '已面交', UNKNOWN: '面交状态未知' }[status]
}
export function handoverTimeErrors(status: HandoverStatus, date: string, time: string): string[] {
  if (status !== 'HANDED_OVER') return []
  return date.startsWith('0000-') || !displayQsoTime(date, time, 'UTC')
    ? ['请填写有效的实际面交日期和时间（UTC），时间支持 HH:mm 或 HH:mm:ss。']
    : []
}
