import type { LocationQuery, LocationQueryRaw } from 'vue-router'
import type { AuditObject, AuditQuery } from './audit-api'

export interface AuditFilters {
  from: string
  to: string
  actor: string
  resource: string
  action: string
  objectId: string
  callsignId: string
}

const keys = {
  from: 'auditFrom',
  to: 'auditTo',
  actor: 'auditActor',
  resource: 'auditResource',
  action: 'auditAction',
  objectId: 'auditObjectId',
  callsignId: 'auditCallsignId',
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
    actor: read(keys.actor),
    resource: read(keys.resource),
    action: read(keys.action),
    objectId: read(keys.objectId),
    callsignId: read(keys.callsignId),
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
