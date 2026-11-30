export interface QsoFilters {
  from: string
  to: string
  activityId: string
  band: string
  mode: string
  call: string
  keyword: string
  tag?: string
  deleted: boolean
}

type Query = Record<string, unknown>

function singleString(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

export function qsoFiltersFromQuery(query: Query): QsoFilters {
  return {
    from: singleString(query.qsoFrom),
    to: singleString(query.qsoTo),
    activityId: singleString(query.qsoActivityId),
    band: singleString(query.qsoBand),
    mode: singleString(query.qsoMode),
    call: singleString(query.qsoCall),
    keyword: singleString(query.qsoKeyword),
    tag: singleString(query.qsoTag),
    deleted: query.qsoDeleted === 'true',
  }
}

export function qsoPageFromQuery(query: Query): number {
  const value = Number(query.page || 1)
  return Number.isSafeInteger(value) && value > 0 ? value : 1
}

export function qsoRangeError({ from, to }: Pick<QsoFilters, 'from' | 'to'>): string {
  const validDate = (value: string) => {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || value.startsWith('0000-')) return false
    const date = new Date(`${value}T00:00:00Z`)
    return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value
  }
  if ((from && !validDate(from)) || (to && !validDate(to)))
    return '日期须使用有效的 YYYY-MM-DD UTC 日期。'
  if (from && to && from > to) return '起始日期不能晚于结束日期。'
  return ''
}

export function qsoFilterParams(filters: QsoFilters) {
  return {
    from: filters.from || undefined,
    to: filters.to || undefined,
    activityId: filters.activityId || undefined,
    band: filters.band || undefined,
    mode: filters.mode || undefined,
    call: filters.call.trim() || undefined,
    keyword: filters.keyword.trim() || undefined,
    tag: filters.tag?.trim() || undefined,
  }
}

export function qsoRequest(filters: QsoFilters, page: number, order?: QsoOrder) {
  return { ...qsoFilterParams(filters), ...order, page, size: 20 }
}

export function qsoRouteQuery(
  current: Query,
  filters: QsoFilters,
  page: number,
  callsignId: string,
) {
  return {
    ...current,
    callsignId,
    page: String(page),
    qsoFrom: filters.from || undefined,
    qsoTo: filters.to || undefined,
    qsoActivityId: filters.activityId || undefined,
    qsoBand: filters.band || undefined,
    qsoMode: filters.mode || undefined,
    qsoCall: filters.call || undefined,
    qsoKeyword: filters.keyword || undefined,
    qsoTag: filters.tag?.trim() || undefined,
    qsoDeleted: filters.deleted ? 'true' : undefined,
  }
}
import { orderDirection, type OrderDirection } from './table-order'

export type QsoSortColumn = 'TIME' | 'STATION' | 'CALL' | 'MODE' | 'BAND'
export interface QsoOrder {
  sortBy: QsoSortColumn
  order: OrderDirection
}
export const defaultQsoOrder: QsoOrder = { sortBy: 'TIME', order: 'DESC' }

export function qsoOrderFromQuery(query: Record<string, unknown>): QsoOrder {
  const column = query.sortBy
  const sortBy =
    column === 'STATION' || column === 'CALL' || column === 'MODE' || column === 'BAND'
      ? column
      : 'TIME'
  return { sortBy, order: orderDirection(query.order) ?? 'DESC' }
}
