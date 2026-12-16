import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import { requestFailure, type RequestFailure } from './request-failure'

export type RecordExportKind =
  | 'qsos'
  | 'cards'
  | 'received-items'
  | 'eyeball-exchanges'
  | 'preissued-cards'
export type RecordExportQuery = Record<string, string | boolean | undefined>

function filename(header: string | undefined, kind: RecordExportKind) {
  const encoded = header?.match(/filename\*=UTF-8''([^;]+)/i)?.[1]
  let value =
    header?.match(/filename="([^"]+)"/i)?.[1] ||
    header?.match(/filename=([^;]+)/i)?.[1]?.trim() ||
    `${kind}.csv`
  if (encoded) {
    try {
      value = decodeURIComponent(encoded)
    } catch {
      value = `${kind}.csv`
    }
  }
  return value.replace(/[\\/:*?"<>|\x00-\x1f]/g, '_').replace(/[. ]+$/, '') || `${kind}.csv`
}

async function errorMessage(blob: Blob, fallback: string) {
  try {
    const body: unknown = JSON.parse(await blob.text())
    if (body && typeof body === 'object' && 'message' in body && typeof body.message === 'string')
      return body.message || fallback
  } catch {
    // An unreadable error response remains a failed download.
  }
  return fallback
}

export async function recordExportFailure(error: unknown): Promise<RequestFailure> {
  const failure = requestFailure(error)
  if (failure.forbidden) return failure
  if (isAxiosError(error) && error.response?.data instanceof Blob) {
    return {
      ...failure,
      message: await errorMessage(error.response.data, 'CSV 导出失败，请稍后重试。'),
    }
  }
  return failure
}

export async function exportRecords(
  callsignId: string,
  kind: RecordExportKind,
  query: RecordExportQuery,
) {
  const response = await axiosInstance.get<Blob>(
    `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/record-exports/${kind}`,
    { params: query, responseType: 'blob' },
  )
  const contentType = String(
    response.headers['content-type'] || response.data.type || '',
  ).toLowerCase()
  if (!contentType.startsWith('text/csv')) {
    throw new Error(await errorMessage(response.data, '服务端未返回 CSV 文件，请稍后重试。'))
  }
  return { blob: response.data, filename: filename(response.headers['content-disposition'], kind) }
}
