import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import { requestFailure, type RequestFailure } from './request-failure'

export type ReferenceDataset = 'equipment' | 'bureaus' | 'profiles'
export interface SkippedEntry {
  row: number
  name: string | null
  reason: string
}
interface ImportResult {
  added: number
  skipped: SkippedEntry[]
}
interface EquipmentResult {
  brandsAdded: number
  brandsSkipped: number
  modelsAdded: number
  modelsSkipped: number
}
const base = '/apis/console.api.qsl.halo.run/v1alpha1'
const paths: Record<ReferenceDataset, string> = {
  equipment: '/equipment-catalog',
  bureaus: '/reference-transfers/bureaus',
  profiles: '/reference-transfers/profiles',
}

export async function referenceTransferFailure(cause: unknown): Promise<RequestFailure> {
  const failure = requestFailure(cause)
  if (failure.forbidden) {
    return { ...failure, message: '资料导入与导出需要超级管理员权限。' }
  }
  if (!isAxiosError(cause) || !(cause.response?.data instanceof Blob)) return failure
  try {
    const body: unknown = JSON.parse(await cause.response.data.text())
    if (body && typeof body === 'object' && 'message' in body && typeof body.message === 'string') {
      return { ...failure, message: body.message }
    }
  } catch {
    // A proxy may supply a non-JSON response. Keep the original HTTP status and fallback message.
    return failure
  }
  return failure
}

export const referenceTransferApi = {
  async import(dataset: ReferenceDataset, file: File) {
    const path = base + paths[dataset]
    const config = { headers: { 'Content-Type': 'application/json' } }
    if (dataset === 'equipment') {
      const { data } = await axiosInstance.post<EquipmentResult>(path, file, config)
      return {
        message: `品牌新增 ${data.brandsAdded} 个，跳过 ${data.brandsSkipped} 个。型号新增 ${data.modelsAdded} 条，跳过 ${data.modelsSkipped} 条。`,
        skipped: [],
      }
    }
    const { data } = await axiosInstance.post<ImportResult>(path, file, config)
    return {
      message: `新增 ${data.added} 条，跳过 ${data.skipped.length} 条。`,
      skipped: data.skipped,
    }
  },

  async download(dataset: ReferenceDataset) {
    return (await axiosInstance.get<Blob>(base + paths[dataset], { responseType: 'blob' })).data
  },
}
