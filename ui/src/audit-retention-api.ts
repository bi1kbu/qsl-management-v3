import { axiosInstance } from '@halo-dev/api-client'

const base = '/apis/console.api.qsl.halo.run/v1alpha1/audit/retention'

export interface RetentionPolicy {
  mode: 'FOREVER' | 'DAYS'
  days: number | null
}

export interface CleanupResult {
  id: string
  actor: string
  automatic: boolean
  startedAt: string
  finishedAt: string | null
  keepFrom: string
  deletedDocuments: number
  status: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'INTERRUPTED'
  message: string | null
}

export interface RetentionSettings {
  version: number
  policy: RetentionPolicy
  today: string
  keepFrom: string | null
  updatedBy: string | null
  updatedAt: string | null
  auditPending: boolean
  lastCleanup: CleanupResult | null
}

export interface RetentionPreview {
  version: number
  policy: RetentionPolicy
  today: string
  keepFrom: string | null
  expiredDocuments: number
}

export const retentionApi = {
  async get() {
    return (await axiosInstance.get<RetentionSettings>(base)).data
  },
  async preview(policy: RetentionPolicy) {
    return (await axiosInstance.post<RetentionPreview>(`${base}/preview`, policy)).data
  },
  async save(preview: RetentionPreview) {
    return (
      await axiosInstance.put<RetentionSettings>(base, {
        version: preview.version,
        previewDate: preview.today,
        policy: preview.policy,
      })
    ).data
  },
  async retryAudit() {
    return (await axiosInstance.post<RetentionSettings>(`${base}/retry-audit`)).data
  },
  async cleanup(version: number) {
    return (await axiosInstance.post<RetentionSettings>(`${base}/cleanup`, { version })).data
  },
}
