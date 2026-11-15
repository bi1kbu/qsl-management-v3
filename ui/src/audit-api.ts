import { axiosInstance } from '@halo-dev/api-client'
import type { api } from './api'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export interface AuditChange {
  field: string
  before: string | null
  after: string | null
}

export interface AuditEvent {
  id: string
  occurredAt: string
  recordedAt?: string | null
  actor: string
  callsignId?: string | null
  resource: string
  objectId: string
  action: string
  changes: AuditChange[]
}

export interface AuditQuery {
  from: string
  to: string
  keyword?: string
  actor?: string
  resource?: string
  action?: string
  objectId?: string
  callsignId?: string
  page: number
  size: number
}

export interface AuditPage {
  from: string
  to: string
  zone: string
  items: AuditEvent[]
  page: number
  size: number
  total: number
}

export interface AuditEntrySummary extends Omit<AuditEvent, 'changes'> {
  shardName: string
  entryIndex: number
  changeCount: number
}

export interface AuditViewQuery extends AuditQuery {
  fixedResource?: string
  fixedObjectId?: string
  order: string
}

export interface AuditSummaryPage extends Omit<AuditPage, 'items'> {
  items: AuditEntrySummary[]
  loadedAt: string
  complete: boolean
  order: 'ASC' | 'DESC'
}

export interface AuditObject {
  resource: string
  objectId: string
}

export const auditApi = {
  async summaries(params: AuditViewQuery, callsignId?: string) {
    const query = { ...params }
    if (callsignId !== undefined) delete query.callsignId
    const path =
      callsignId === undefined
        ? `${base}/audit/view`
        : `${base}/instances/${encodeURIComponent(callsignId)}/audit/view`
    return (await axiosInstance.get<AuditSummaryPage>(path, { params: query })).data
  },
  async detail(item: AuditEntrySummary, callsignId?: string) {
    const path =
      callsignId === undefined
        ? `${base}/audit/detail`
        : `${base}/instances/${encodeURIComponent(callsignId)}/audit/detail`
    return (
      await axiosInstance.get<AuditEvent>(path, {
        params: { shardName: item.shardName, entryIndex: item.entryIndex, eventId: item.id },
      })
    ).data
  },
  async list(params: AuditQuery, callsignId?: string) {
    const query = { ...params }
    // An instance endpoint fixes its scope in the path and rejects a second scope in query.
    if (callsignId !== undefined) delete query.callsignId
    const path =
      callsignId !== undefined
        ? `${base}/instances/${encodeURIComponent(callsignId)}/audit`
        : `${base}/audit`
    return (await axiosInstance.get<AuditPage>(path, { params: query })).data
  },
  async instances() {
    return (
      await axiosInstance.get<Awaited<ReturnType<typeof api.instances>>>(`${base}/audit/instances`)
    ).data
  },
}
