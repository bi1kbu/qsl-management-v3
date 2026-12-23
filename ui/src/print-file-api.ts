import { axiosInstance } from '@halo-dev/api-client'
import type { PrintFileKind, PrintContent, PrintUpload } from './print-files'

export interface PrintFileSummary {
  id: string
  callsignId: string
  version: number
  name: string
  formatVersion: number
  printerModel: string | null
  widthMm: number
  heightMm: number
  orientation: string | null
  paperSource: string | null
  feedMode: string | null
  updatedAt: string
  updatedBy: string
  auditPending: boolean
  deleted: boolean
}
export interface PrintFileList {
  items: PrintFileSummary[]
  canWrite: boolean
  canDelete: boolean
}
export interface PrintFileDetail {
  summary: PrintFileSummary
  content: PrintContent
}

export function printFileApi(callsignId: string, kind: PrintFileKind) {
  const base = `/apis/console.api.qsl.halo.run/v1alpha1/print-instances/${encodeURIComponent(callsignId)}/${kind}`
  const path = (id: string) => `${base}/${encodeURIComponent(id)}`
  return {
    async list() {
      return (await axiosInstance.get<PrintFileList>(base)).data
    },
    async detail(id: string) {
      return (await axiosInstance.get<PrintFileDetail>(path(id))).data
    },
    async create(input: PrintUpload, requestId: string) {
      return (await axiosInstance.post<PrintFileSummary>(base, { requestId, ...input })).data
    },
    async update(item: PrintFileSummary, input: PrintUpload) {
      return (
        await axiosInstance.put<PrintFileSummary>(path(item.id), {
          version: item.version,
          ...input,
        })
      ).data
    },
    async remove(item: PrintFileSummary) {
      return (
        await axiosInstance.post<PrintFileSummary>(`${path(item.id)}/delete`, {
          version: item.version,
        })
      ).data
    },
    async retryAudit(item: PrintFileSummary) {
      return (
        await axiosInstance.post<PrintFileSummary>(`${path(item.id)}/retry-audit`, {
          version: item.version,
        })
      ).data
    },
  }
}
