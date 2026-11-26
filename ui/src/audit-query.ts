import type { LocationQuery, LocationQueryRaw } from 'vue-router'
import type { AuditObject, AuditQuery, AuditViewQuery } from './audit-api'

export interface AuditFilters {
  from: string
  to: string
  keyword: string
  actor: string
  resource: string
  action: string
  objectId: string
  callsignId: string
  order: string
}

const keys = {
  from: 'auditFrom',
  to: 'auditTo',
  keyword: 'auditKeyword',
  actor: 'auditActor',
  resource: 'auditResource',
  action: 'auditAction',
  objectId: 'auditObjectId',
  callsignId: 'auditCallsignId',
  order: 'auditOrder',
} as const

export function recentAuditDays(days: 7 | 30, now = new Date()) {
  const end = new Date(now)
  const start = new Date(now)
  start.setUTCDate(start.getUTCDate() - days + 1)
  return { from: start.toISOString().slice(0, 10), to: end.toISOString().slice(0, 10) }
}

function validDate(value: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || value.startsWith('0000-')) return false
  const date = new Date(`${value}T00:00:00Z`)
  return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value
}

export function auditRangeError(filters: Pick<AuditFilters, 'from' | 'to'>) {
  if (!validDate(filters.from) || !validDate(filters.to))
    return '请填写有效的 UTC 日期，格式为 YYYY-MM-DD。'
  if (filters.from > filters.to) return '开始日期不能晚于结束日期。'
  return ''
}

export function auditFiltersFromQuery(query: LocationQuery, now = new Date()): AuditFilters {
  const defaults = recentAuditDays(7, now)
  const read = (key: string, fallback = '') =>
    query[key] === undefined ? fallback : typeof query[key] === 'string' ? query[key] : ''
  return {
    from: read(keys.from, defaults.from),
    to: read(keys.to, defaults.to),
    keyword: read(keys.keyword),
    actor: read(keys.actor),
    resource: read(keys.resource),
    action: read(keys.action),
    objectId: read(keys.objectId),
    callsignId: read(keys.callsignId),
    order: read(keys.order, 'DESC'),
  }
}

export function auditPageFromQuery(query: LocationQuery) {
  const value = typeof query.auditPage === 'string' ? Number(query.auditPage) : 1
  return Number.isSafeInteger(value) && value > 0 ? value : 1
}

export function auditRequest(
  filters: AuditFilters,
  page: number,
  scope: { callsignId?: string; object?: AuditObject },
): AuditQuery {
  return {
    from: filters.from,
    to: filters.to,
    keyword: filters.keyword.trim() || undefined,
    actor: filters.actor || undefined,
    resource: scope.object?.resource ?? (filters.resource || undefined),
    action: filters.action || undefined,
    objectId: scope.object?.objectId ?? (filters.objectId || undefined),
    ...(scope.callsignId === undefined && filters.callsignId
      ? { callsignId: filters.callsignId }
      : {}),
    page,
    size: 20,
  }
}

export function auditRouteQuery(
  current: LocationQuery,
  filters: AuditFilters,
  page: number,
  scope: { callsignId?: string; object?: AuditObject },
): LocationQueryRaw {
  const result: LocationQueryRaw = { ...current, auditPage: String(page) }
  for (const [field, key] of Object.entries(keys)) {
    result[key] = filters[field as keyof AuditFilters] || undefined
  }
  // Locked scope belongs to the surrounding page, never to editable URL filters.
  if (scope.callsignId !== undefined) result.auditCallsignId = undefined
  if (scope.object) {
    result.auditResource = undefined
    result.auditObjectId = undefined
  }
  return result
}

export function auditObjectPanelKey(callsignId: string, object: AuditObject) {
  return JSON.stringify([callsignId, object.resource, object.objectId])
}

export function auditSearchError(filters: AuditFilters) {
  const range = auditRangeError(filters)
  if (range) return range
  if (filters.order !== 'ASC' && filters.order !== 'DESC') return '请选择追加顺序正序或倒序。'
  for (const [key, limit] of [
    ['keyword', 253],
    ['actor', 253],
    ['resource', 100],
    ['action', 100],
    ['objectId', 253],
  ] as const) {
    if (filters[key].trim().length > limit) return `筛选值 ${key} 不能超过 ${limit} 个字符。`
  }
  return ''
}

export function auditViewRequest(
  filters: AuditFilters,
  page: number,
  scope: { callsignId?: string; object?: AuditObject },
): AuditViewQuery {
  return {
    ...auditRequest(filters, page, scope),
    order: filters.order,
    fixedResource: scope.object?.resource,
    fixedObjectId: scope.object?.objectId,
  }
}

// Only audit navigation is local to the mounted page. Business navigation still reloads its context.
export function auditContextRouteKey(
  route: { path: string; hash: string; query: LocationQuery },
  viewKeys: readonly string[] = [],
) {
  const navigationKeys = new Set([...Object.values(keys), 'auditPage', 'auditOpen', ...viewKeys])
  const query = Object.fromEntries(
    Object.entries(route.query).filter(([key]) => !navigationKeys.has(key)),
  )
  return JSON.stringify([route.path, query, route.hash])
}
