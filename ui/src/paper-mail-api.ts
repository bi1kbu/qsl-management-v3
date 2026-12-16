import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'

const root = '/apis/console.api.qsl.halo.run/v1alpha1'
const base = (scope: string) => `${root}/instances/${encodeURIComponent(scope)}/paper-mail`
const item = (scope: string, id: string) => `${base(scope)}/${encodeURIComponent(id)}`
export type PaperMailScene = 'PRODUCED' | 'DISPATCHED' | 'RECEIVED'
export type PaperMailPolicy = 'AUTO_SEND' | 'MANUAL' | 'AUTO_SKIP'
export type PaperMailState =
  | 'WAITING'
  | 'STARTED'
  | 'SUBMITTED_TO_SMTP'
  | 'FAILED'
  | 'UNKNOWN'
  | 'SKIPPED'
export interface PaperMailSettings {
  version: number
  produced: PaperMailPolicy
  dispatched: PaperMailPolicy
  received: PaperMailPolicy
  auditPending: boolean
}
export interface PaperMailSiteSettings {
  version: number
  autoEnabled: boolean
  auditPending: boolean
}
export interface PaperMailNotice {
  id: string
  version: number
  callsignId: string
  scene: PaperMailScene
  sourceId: string
  senderCallsign: string
  recipientCallsign: string
  cardIds: string[]
  email: string
  occurredAt: string
  receivedDate: string | null
  receiptUrl: string | null
  subject: string
  body: string
  policy: PaperMailPolicy
  state: PaperMailState
  failure: string | null
  startedAt: string | null
  finishedAt: string | null
  createdBy: string
  test: boolean
  auditPending: boolean
  canSend: boolean
  canSkip: boolean
}
export interface PaperMailBatchResult {
  items: { id: string; state: PaperMailState | null; error: string | null }[]
  total: number
  submitted: number
  skipped: number
  failed: number
}
export interface PaperMailPreview {
  subject: string
  body: string
  receiptUrl: string | null
}
export const paperMailSceneLabels: Record<PaperMailScene, string> = {
  PRODUCED: '制卡完成通知',
  DISPATCHED: '投递提醒',
  RECEIVED: '本站收卡回执',
}
export const paperMailStateLabels: Record<PaperMailState, string> = {
  WAITING: '待处理',
  STARTED: '提交中',
  SUBMITTED_TO_SMTP: 'SMTP服务器已接受',
  FAILED: '提交失败（不重发）',
  UNKNOWN: '结果未知（不重发）',
  SKIPPED: '已跳过',
}
export const paperMailPolicyOptions = [
  { value: 'MANUAL', label: '手动发送' },
  { value: 'AUTO_SEND', label: '自动发送' },
  { value: 'AUTO_SKIP', label: '自动跳过' },
]
export function paperMailCanSend(
  notice: Pick<PaperMailNotice, 'state' | 'canSend' | 'auditPending'>,
) {
  return notice.state === 'WAITING' && notice.canSend && !notice.auditPending
}
export function paperMailCanSkip(
  notice: Pick<PaperMailNotice, 'state' | 'canSkip' | 'auditPending'>,
) {
  return notice.state === 'WAITING' && notice.canSkip && !notice.auditPending
}
export const paperMailApi = {
  async preview(scope: string, scene: PaperMailScene) {
    return (
      await axiosInstance.get<PaperMailPreview>(`${base(scope)}/preview`, { params: { scene } })
    ).data
  },
  async list(scope: string, page = 1, sourceId?: string) {
    return (
      await axiosInstance.get<Page<PaperMailNotice>>(base(scope), {
        params: { page, size: 20, ...(sourceId ? { sourceId } : {}) },
      })
    ).data
  },
  async get(scope: string, id: string) {
    return (await axiosInstance.get<PaperMailNotice>(item(scope, id))).data
  },
  async settings(scope: string) {
    return (await axiosInstance.get<PaperMailSettings>(`${base(scope)}/settings`)).data
  },
  async saveSettings(scope: string, input: Omit<PaperMailSettings, 'auditPending'>) {
    return (await axiosInstance.put<PaperMailSettings>(`${base(scope)}/settings`, input)).data
  },
  async retrySettingsAudit(scope: string) {
    return (await axiosInstance.post<PaperMailSettings>(`${base(scope)}/settings/retry-audit`)).data
  },
  async siteSettings() {
    return (await axiosInstance.get<PaperMailSiteSettings>(`${root}/paper-mail/site-settings`)).data
  },
  async saveSiteSettings(input: Omit<PaperMailSiteSettings, 'auditPending'>) {
    return (
      await axiosInstance.put<PaperMailSiteSettings>(`${root}/paper-mail/site-settings`, input)
    ).data
  },
  async retrySiteAudit() {
    return (
      await axiosInstance.post<PaperMailSiteSettings>(
        `${root}/paper-mail/site-settings/retry-audit`,
      )
    ).data
  },
  async send(scope: string, id: string, version: number) {
    return (await axiosInstance.post<PaperMailNotice>(`${item(scope, id)}/send`, { version })).data
  },
  async skip(scope: string, id: string, version: number) {
    return (await axiosInstance.post<PaperMailNotice>(`${item(scope, id)}/skip`, { version })).data
  },
  async retryAudit(scope: string, id: string) {
    return (await axiosInstance.post<PaperMailNotice>(`${item(scope, id)}/retry-audit`)).data
  },
  async batchSend(scope: string, ids: string[]) {
    return (await axiosInstance.post<PaperMailBatchResult>(`${base(scope)}/batch-send`, { ids }))
      .data
  },
  async recover(scope: string, sourceId: string) {
    return (
      await axiosInstance.post<{ recovered: boolean }>(`${base(scope)}/recover`, { sourceId })
    ).data
  },
  async test(scope: string, input: { requestId: string; scene: PaperMailScene; email: string }) {
    return (await axiosInstance.post<PaperMailNotice>(`${base(scope)}/test`, input)).data
  },
}
