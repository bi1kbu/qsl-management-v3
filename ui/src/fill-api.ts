import { axiosInstance } from '@halo-dev/api-client'
import type { QsoDetailsInput } from './qso-details'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export type FillScope =
  | { kind: 'IMPORT_BATCH'; batchId: string; activityId: null; qsoIds: null }
  | { kind: 'ACTIVITY'; batchId: null; activityId: string; qsoIds: null }
  | { kind: 'SELECTED'; batchId: null; activityId: null; qsoIds: string[] }

export type FillFields = Record<string, string | number | null | QsoDetailsInput>

export interface FillTask {
  id: string
  version: number
  state: 'PREPARING' | 'DRAFT' | 'RUNNING' | 'PAUSED' | 'COMPLETED'
  reason: string | null
  scope: FillScope
  fields: FillFields
  evidence: string
  confirmFrequencyConflict: boolean
  total: number
  createdBy: string
  createdAt: string
  runner: string | null
  confirmedAt: string | null
  auditPending: boolean
  counts: Record<string, number>
}

export interface FillTasks {
  items: FillTask[]
  page: number
  size: number
  total: number
}

export interface FillDifference {
  field: string
  before: string | null
  incoming: string | null
  kind: 'FILL' | 'CONFLICT'
}

export interface FillItem {
  number: number
  qsoId: string
  state: 'READY' | 'NO_CHANGE' | 'INVALID' | 'APPLIED' | 'SKIPPED' | 'FAILED'
  preview: FillDifference[]
  previewError: string | null
  changedFields: string[]
  error: string | null
  actor: string | null
  attemptedAt: string | null
}

export interface FillItems {
  items: FillItem[]
  page: number
  size: number
  total: number
}

function path(callsignId: string) {
  return `${base}/instances/${encodeURIComponent(callsignId)}/qso-fills`
}

function taskPath(callsignId: string, id: string) {
  return `${path(callsignId)}/${encodeURIComponent(id)}`
}

export const fillApi = {
  async list(callsignId: string, page = 1, size = 20) {
    return (await axiosInstance.get<FillTasks>(path(callsignId), { params: { page, size } })).data
  },
  async create(
    callsignId: string,
    input: {
      requestId: string
      scope: FillScope
      fields: FillFields
      evidence: string
      confirmFrequencyConflict: boolean
    },
  ) {
    return (await axiosInstance.post<FillTask>(path(callsignId), input)).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<FillTask>(taskPath(callsignId, id))).data
  },
  async items(callsignId: string, id: string, page = 1, size = 20) {
    return (
      await axiosInstance.get<FillItems>(`${taskPath(callsignId, id)}/items`, {
        params: { page, size },
      })
    ).data
  },
  async confirm(callsignId: string, id: string, version: number) {
    return (await axiosInstance.post<FillTask>(`${taskPath(callsignId, id)}/confirm`, { version }))
      .data
  },
  async continue(callsignId: string, id: string, version: number) {
    return (await axiosInstance.post<FillTask>(`${taskPath(callsignId, id)}/continue`, { version }))
      .data
  },
}
