import { axiosInstance } from '@halo-dev/api-client'

export type BackupKind = 'BACKUP' | 'RESTORE'
export type BackupState =
  | 'PREPARING'
  | 'READY'
  | 'RESTORING'
  | 'PAUSED'
  | 'COMPLETED'
  | 'FAILED'
  | 'CLEANED'

export interface BackupJob {
  id: string
  kind: BackupKind
  state: BackupState
  actor: string
  createdAt: string
  finishedAt?: string
  reason?: string
  size: number
  sha256?: string
  completed: number
  total: number
  detachAccounts?: boolean
  policyName?: string
}

export interface BackupPreview {
  recordCount: number
  fileCount: number
  missingAttachments: string[]
  accounts: {
    username: string
    sourceCreatedAt?: string
    currentCreatedAt?: string
    matches: boolean
  }[]
  profileClaims: {
    claimId: string
    subject: string
    account: {
      username: string
      sourceCreatedAt?: string | null
      currentCreatedAt?: string | null
      matches: boolean
    }
  }[]
  detachAccounts: boolean
}

export interface BackupList {
  maintaining: boolean
  jobs: BackupJob[]
  policies: { name: string; displayName: string }[]
}

export interface BackupDetail {
  job: BackupJob
  preview?: BackupPreview
}

const base = '/apis/console.api.qsl.halo.run/v1alpha1/backups'
const path = (id: string) => `${base}/${encodeURIComponent(id)}`

export const backupApi = {
  async list() {
    return (await axiosInstance.get<BackupList>(base)).data
  },
  async get(id: string) {
    return (await axiosInstance.get<BackupDetail>(path(id))).data
  },
  async start() {
    return (await axiosInstance.post<BackupJob>(base)).data
  },
  async upload(file: File, policyName: string) {
    return (
      await axiosInstance.post<BackupJob>(`${base}/import`, file, {
        params: { policyName },
        headers: { 'Content-Type': 'application/zip' },
      })
    ).data
  },
  async restore(id: string, detachAccounts: boolean, confirmMissingFiles: boolean) {
    return (
      await axiosInstance.post<BackupJob>(`${path(id)}/restore`, {
        detachAccounts,
        confirmMissingFiles,
      })
    ).data
  },
  async continue(id: string) {
    return (await axiosInstance.post<BackupJob>(`${path(id)}/continue`)).data
  },
  async clean(id: string) {
    return (await axiosInstance.delete<BackupJob>(`${path(id)}/files`)).data
  },
  downloadUrl(id: string) {
    return `${path(id)}/download`
  },
}
