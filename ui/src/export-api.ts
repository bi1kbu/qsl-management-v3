import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import { requestFailure, type RequestFailure } from './request-failure'
import { qsoFilterParams, type QsoFilters } from './qso-query'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export type ExportFormat = 'ADI' | 'ADX' | 'CABRILLO_RST' | 'CABRILLO_GRID'
export type ExportScope = 'SELECTED' | 'FILTERED'

export interface ExportCorrection {
  qsoId: string
  fieldName: string
  value: string
}

export interface ExportVersion {
  qsoId: string
  version: number
}

export interface ExportRequest {
  scope: ExportScope
  qsoIds: string[]
  filters: QsoFilters
  format: ExportFormat
  corrections: ExportCorrection[]
  versions: ExportVersion[]
  acknowledgeOmissions: boolean
}

export interface ExportField {
  name: string
  original: string | null
  value: string | null
  editable: boolean
}

export interface ExportRow {
  qsoId: string
  call: string | null
  qsoDate: string | null
  fields: ExportField[]
}

export interface ExportIssue {
  qsoId: string | null
  fieldName: string | null
  code: string
  message: string
  blocking: boolean
  omitted: boolean
}

export interface ExportPreview {
  format: ExportFormat
  versions: ExportVersion[]
  rows: ExportRow[]
  issues: ExportIssue[]
  canDownload: boolean
}

function filenameFromHeader(header: string | undefined, fallback: string): string {
  const encoded = header?.match(/filename\*=UTF-8''([^;]+)/i)?.[1]
  const quoted = header?.match(/filename="([^"]+)"/i)?.[1]
  const plain = header?.match(/filename=([^;]+)/i)?.[1]
  let candidate = quoted || plain?.trim() || fallback
  if (encoded) {
    try {
      candidate = decodeURIComponent(encoded)
    } catch {
      candidate = fallback
    }
  }
  candidate = candidate.replace(/[\\/:*?"<>|\x00-\x1f]/g, '_').replace(/[. ]+$/, '')
  return candidate || fallback
}

export async function exportFailure(error: unknown): Promise<RequestFailure> {
  if (isAxiosError(error) && error.response?.data instanceof Blob) {
    const status = error.response.status
    let message = '导出失败，请核对预览后重试。'
    const contentType = error.response.data.type || error.response.headers['content-type'] || ''
    if (String(contentType).includes('json')) {
      try {
        const body: unknown = JSON.parse(await error.response.data.text())
        if (body && typeof body === 'object' && 'message' in body) {
          const value = (body as { message?: unknown }).message
          if (typeof value === 'string' && value) message = value
        }
      } catch {
        message = '无法完成导出，请稍后重试。'
      }
    }
    if (status === 401 || status === 403)
      return { status, forbidden: true, message: '当前账号无权导出这些通联。' }
    return { status, forbidden: false, message }
  }
  return requestFailure(error)
}

function exportBody(request: ExportRequest) {
  return {
    ...request,
    filters: { ...qsoFilterParams(request.filters), deleted: request.filters.deleted },
  }
}

export const exportApi = {
  async preview(callsignId: string, request: ExportRequest) {
    return (
      await axiosInstance.post<ExportPreview>(
        `${base}/instances/${encodeURIComponent(callsignId)}/exports/preview`,
        exportBody(request),
      )
    ).data
  },
  async download(callsignId: string, request: ExportRequest) {
    const response = await axiosInstance.post<Blob>(
      `${base}/instances/${encodeURIComponent(callsignId)}/exports/download`,
      exportBody(request),
      { responseType: 'blob' },
    )
    const contentType = String(response.headers['content-type'] || response.data.type || '')
    if (contentType.includes('json')) {
      const body: unknown = JSON.parse(await response.data.text())
      const message =
        body && typeof body === 'object' && 'message' in body
          ? String((body as { message: unknown }).message)
          : '导出文件未能下载，请重新导出。'
      throw new Error(message)
    }
    return {
      blob: response.data,
      filename: filenameFromHeader(
        response.headers['content-disposition'],
        `qso-export.${request.format.startsWith('CABRILLO_') ? 'log' : request.format.toLowerCase()}`,
      ),
    }
  },
}
