import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'

const root = '/apis/console.api.qsl.halo.run/v1alpha1'
const base = `${root}/team-mail`
const templates = `${root}/team-mail-templates`
const messages = `${root}/team-mail-messages`
const templatePath = (id: string) => `${templates}/${encodeURIComponent(id)}`
const messagePath = (id: string) => `${messages}/${encodeURIComponent(id)}`

export interface TeamMailCapabilities {
  actorKey: string
  canManageTemplates: boolean
  canViewAllRecords: boolean
}
export interface TeamMailTemplateInput {
  requestId: string | null
  version: number | null
  businessRevision: string | null
  name: string
  subject: string
  body: string
  enabled: boolean
}
export interface TeamMailTemplate {
  id: string
  version: number
  businessRevision: string
  name: string
  subject: string
  body: string
  enabled: boolean
  variables: string[]
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}
export interface TeamMailRecipient {
  profileId: string
  callsign: string
  email: string
}
export interface TeamMailPreviewInput {
  recipient: string
  subject: string
  body: string
  variables: Record<string, string>
}
export interface TeamMailPreview {
  recipient: string
  subject: string
  body: string
  senderAddress: string
  senderName: string | null
  previewDigest: string
}
export interface TeamMailSendInput {
  requestId: string
  recipient: string
  subject: string
  body: string
  previewDigest: string
  senderAddress: string
  senderName: string | null
}
export type TeamMailState = 'STARTED' | 'SUBMITTED_TO_SMTP' | 'FAILED' | 'UNKNOWN'
export interface TeamMailSummary {
  id: string
  requestId: string
  recipient: string
  subject: string
  senderAddress: string
  senderName: string | null
  state: TeamMailState
  failure: string | null
  createdBy: string
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  auditPending: boolean
}
export interface TeamMailMessage extends TeamMailSummary {
  body: string
}
export const teamMailStateLabels: Record<TeamMailState, string> = {
  STARTED: '提交中',
  SUBMITTED_TO_SMTP: 'SMTP服务器已接受',
  FAILED: '提交失败（不重试）',
  UNKNOWN: '结果未知（不重试）',
}

export const teamMailApi = {
  async capabilities() {
    return (await axiosInstance.get<TeamMailCapabilities>(`${base}/capabilities`)).data
  },
  async templates(page = 1, enabled?: boolean) {
    return (
      await axiosInstance.get<Page<TeamMailTemplate>>(templates, {
        params: { page, size: 20, ...(enabled === undefined ? {} : { enabled }) },
      })
    ).data
  },
  async template(id: string) {
    return (await axiosInstance.get<TeamMailTemplate>(templatePath(id))).data
  },
  async createTemplate(input: TeamMailTemplateInput) {
    return (await axiosInstance.post<TeamMailTemplate>(templates, input)).data
  },
  async updateTemplate(id: string, input: TeamMailTemplateInput) {
    return (await axiosInstance.put<TeamMailTemplate>(templatePath(id), input)).data
  },
  async retryTemplateAudit(id: string) {
    return (await axiosInstance.post<TeamMailTemplate>(`${templatePath(id)}/retry-audit`)).data
  },
  async recipients(query: string) {
    return (
      await axiosInstance.get<TeamMailRecipient[]>(`${base}/recipients`, { params: { query } })
    ).data
  },
  async preview(input: TeamMailPreviewInput) {
    return (await axiosInstance.post<TeamMailPreview>(`${base}/preview`, input)).data
  },
  async send(input: TeamMailSendInput) {
    return (await axiosInstance.post<TeamMailMessage>(messages, input)).data
  },
  async messages(page = 1) {
    return (
      await axiosInstance.get<Page<TeamMailSummary>>(messages, {
        params: { page, size: 20 },
      })
    ).data
  },
  async message(id: string) {
    return (await axiosInstance.get<TeamMailMessage>(messagePath(id))).data
  },
  async request(requestId: string) {
    return (
      await axiosInstance.get<TeamMailMessage>(
        `${root}/team-mail-requests/${encodeURIComponent(requestId)}`,
      )
    ).data
  },
  async retryMessageAudit(id: string) {
    return (await axiosInstance.post<TeamMailMessage>(`${messagePath(id)}/retry-audit`)).data
  },
}
