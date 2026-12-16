import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'
import type { ReceivedSource, ReceivedType } from './received-form'

export interface ReceivedFields {
  kind: ReceivedType
  call: string | null
  receivedDate: string | null
  name: string | null
  note: string | null
  source: ReceivedSource | null
}
export type ReceivedImageSide = 'FRONT' | 'BACK' | 'OTHER'
export interface ReceivedImageInput {
  attachmentName: string
  side: ReceivedImageSide
  purpose: string | null
}
export interface ReceivedImageReference extends ReceivedImageInput {
  path: string
  fileName: string
}
export interface ReceivedImageView {
  reference: ReceivedImageReference
  url: string | null
  unavailableReason: string | null
}
export interface ReceivedSummary {
  id: string
  callsignId: string
  version: number
  sequence: number
  number: string
  kind: ReceivedType
  call: string | null
  receivedDate: string | null
  name: string | null
  createdBy: string | null
  createdAt: string | null
  updatedBy: string | null
  updatedAt: string | null
  softDeleted: boolean
  auditPending: boolean
  matchPending?: boolean
  imageCount: number
  source: ReceivedSource | null
}
export interface ReceivedItem extends Omit<
  ReceivedSummary,
  'kind' | 'call' | 'receivedDate' | 'name' | 'imageCount' | 'source'
> {
  fields: ReceivedFields
  images: ReceivedImageView[]
  imageHistory: ReceivedImageView[]
  matchFailure?: string | null
}
export interface ReceivedInput {
  fields: ReceivedFields
  images: ReceivedImageInput[]
}
export interface ReceivedCreate extends ReceivedInput {
  requestId: string
  notificationEmail?: string | null
}
export interface ReceivedFilters {
  keyword?: string
  kind?: ReceivedType
  number?: string
  call?: string
  from?: string
  to?: string
}
const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/received-items`
const item = (callsignId: string, id: string) => `${base(callsignId)}/${encodeURIComponent(id)}`
export const receivedApi = {
  async list(
    callsignId: string,
    page = 1,
    deleted = false,
    filters: ReceivedFilters = {},
    sort?: { sortBy: 'NUMBER' | 'CALL' | 'DATE'; order: OrderDirection },
  ) {
    return (
      await axiosInstance.get<Page<ReceivedSummary>>(base(callsignId), {
        params: { page, size: 20, deleted, ...filters, ...sort },
      })
    ).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<ReceivedItem>(item(callsignId, id))).data
  },
  async status(callsignId: string, id: string) {
    return (await axiosInstance.get<ReceivedSummary>(`${item(callsignId, id)}/status`)).data
  },
  async create(callsignId: string, input: ReceivedCreate) {
    return (await axiosInstance.post<ReceivedItem>(base(callsignId), input)).data
  },
  async edit(callsignId: string, id: string, input: ReceivedInput & { version: number }) {
    return (await axiosInstance.put<ReceivedItem>(item(callsignId, id), input)).data
  },
  async changeDate(
    callsignId: string,
    id: string,
    input: { version: number; receivedDate: string },
  ) {
    return (
      await axiosInstance.post<ReceivedSummary>(`${item(callsignId, id)}/received-date`, input)
    ).data
  },
  async softDelete(callsignId: string, id: string, version: number) {
    return (
      await axiosInstance.post<ReceivedSummary>(`${item(callsignId, id)}/soft-delete`, { version })
    ).data
  },
  async retryAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<ReceivedSummary>(`${item(callsignId, id)}/retry-audit`)).data
  },
}
