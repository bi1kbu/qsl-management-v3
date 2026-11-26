import type { LocationQuery, LocationQueryRaw } from 'vue-router'
import type { ReceivedFilters } from './received-api'
import { receivedDateValid } from './received-form'
import { orderDirection } from './table-order'
const single = (value: LocationQuery[string]) => (typeof value === 'string' ? value.trim() : '')
export function receivedFiltersFromQuery(query: LocationQuery): ReceivedFilters {
  const keyword = single(query.keyword)
  const kind = single(query.kind)
  const number = single(query.number)
  const call = single(query.call)
  const from = single(query.from)
  const to = single(query.to)
  return {
    ...(keyword ? { keyword } : {}),
    ...(kind === 'QSL' || kind === 'EYEBALL' || kind === 'OTHER' ? { kind } : {}),
    ...(number ? { number } : {}),
    ...(call ? { call } : {}),
    ...(from ? { from } : {}),
    ...(to ? { to } : {}),
  }
}
export function receivedFilterError(filters: ReceivedFilters): string {
  if (
    (filters.from && !receivedDateValid(filters.from)) ||
    (filters.to && !receivedDateValid(filters.to))
  )
    return '请填写有效的收到日期范围（UTC），格式为 YYYY-MM-DD。'
  if (filters.from && filters.to && filters.from > filters.to)
    return '收到日期范围的开始日期不能晚于结束日期。'
  return ''
}
export function receivedFiltersQuery(filters: ReceivedFilters): LocationQueryRaw {
  return {
    ...(filters.keyword ? { keyword: filters.keyword } : {}),
    ...(filters.kind ? { kind: filters.kind } : {}),
    ...(filters.number ? { number: filters.number } : {}),
    ...(filters.call ? { call: filters.call } : {}),
    ...(filters.from ? { from: filters.from } : {}),
    ...(filters.to ? { to: filters.to } : {}),
  }
}
export function receivedListQuery(query: LocationQuery): LocationQueryRaw {
  return {
    page: query.page,
    ...(query.sortBy === 'NUMBER' || query.sortBy === 'CALL' || query.sortBy === 'DATE'
      ? { sortBy: query.sortBy }
      : {}),
    ...(orderDirection(query.order) ? { order: orderDirection(query.order) } : {}),
    ...receivedFiltersQuery(receivedFiltersFromQuery(query)),
    ...(query.deleted === 'true' ? { deleted: 'true' } : {}),
  }
}
