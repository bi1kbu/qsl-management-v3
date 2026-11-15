import { onScopeDispose } from 'vue'
import { auditApi, type AuditSummaryPage, type AuditViewQuery } from './audit-api'
import { useScopedRequest } from './use-scoped-request'

export function auditLoadedScope(query: AuditViewQuery, callsignId?: string) {
  return JSON.stringify([
    callsignId,
    query.callsignId,
    query.from,
    query.to,
    query.fixedResource,
    query.fixedObjectId,
  ])
}

export function auditLocalPage(value: AuditSummaryPage, query: AuditViewQuery): AuditSummaryPage {
  if (!value.complete) return value
  const fields = ['actor', 'resource', 'action', 'objectId'] as const
  const keyword = query.keyword?.trim().toLowerCase()
  const matches = value.items.filter(
    (item) =>
      fields.every((key) => !query[key]?.trim() || query[key]?.trim() === item[key]) &&
      (!keyword || fields.some((key) => item[key]?.toLowerCase().includes(keyword))),
  )
  if (value.order !== query.order) matches.reverse()
  const offset = (query.page - 1) * query.size
  return {
    ...value,
    items: matches.slice(offset, offset + query.size),
    page: query.page,
    size: query.size,
    total: matches.length,
    order: query.order === 'ASC' ? 'ASC' : 'DESC',
  }
}

export function useAuditRead() {
  const records = useScopedRequest<AuditSummaryPage>()
  let cached: { key: string; value: AuditSummaryPage } | undefined
  let generation = 0

  function clear() {
    generation++
    cached = undefined
    records.clear()
  }

  async function load(query: AuditViewQuery, callsignId?: string, refresh = false) {
    const key = auditLoadedScope(query, callsignId)
    const current = ++generation
    if (refresh || cached?.key !== key) cached = undefined
    if (cached) {
      records.clear()
      records.data.value = auditLocalPage(cached.value, query)
      return
    }
    await records.run(async () => {
      const value = await auditApi.summaries(query, callsignId)
      if (current === generation && value.complete) cached = { key, value }
      return auditLocalPage(value, query)
    })
  }

  onScopeDispose(clear)
  return { ...records, clear, load }
}
