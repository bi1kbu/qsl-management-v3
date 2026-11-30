import { axiosInstance } from '@halo-dev/api-client'

const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/eqsl-mail-templates`
const itemPath = (callsignId: string, id: string) => `${base(callsignId)}/${encodeURIComponent(id)}`

export interface EqslMailTemplateInput {
  name: string
  enabled: boolean
  subject: string
  body: string
}

export interface EqslMailTemplate extends EqslMailTemplateInput {
  id: string
  callsignId: string
  version: number
  businessRevision: string
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}

export interface EqslMailTemplatePage {
  items: EqslMailTemplate[]
  page: number
  size: number
  total: number
}

export interface EqslMailPreview {
  subject: string
  body: string
  missingFields: string[]
}

export const eqslMailTemplateApi = {
  async list(callsignId: string, params: { page: number; size: number; keyword: string }) {
    return (await axiosInstance.get<EqslMailTemplatePage>(base(callsignId), { params })).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<EqslMailTemplate>(itemPath(callsignId, id))).data
  },
  async create(callsignId: string, input: EqslMailTemplateInput & { requestId: string }) {
    return (await axiosInstance.post<EqslMailTemplate>(base(callsignId), input)).data
  },
  async update(
    callsignId: string,
    id: string,
    input: EqslMailTemplateInput & { version: number; businessRevision: string },
  ) {
    return (await axiosInstance.put<EqslMailTemplate>(itemPath(callsignId, id), input)).data
  },
  async retryAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<EqslMailTemplate>(`${itemPath(callsignId, id)}/retry-audit`))
      .data
  },
  async validateJson(callsignId: string, text: string) {
    return (
      await axiosInstance.post<EqslMailTemplateInput>(`${base(callsignId)}/validate-json`, text, {
        headers: { 'Content-Type': 'text/plain; charset=utf-8' },
      })
    ).data
  },
  async preview(callsignId: string, input: { qsoId: string; subject: string; body: string }) {
    return (await axiosInstance.post<EqslMailPreview>(`${base(callsignId)}/preview`, input)).data
  },
}
