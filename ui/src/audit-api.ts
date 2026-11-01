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

export interface AuditObject {
  resource: string
  objectId: string
}

export const auditApi = {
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
