import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'

const root = '/apis/console.api.qsl.halo.run/v1alpha1'
const base = (callsignId: string) =>
  `${root}/instances/${encodeURIComponent(callsignId)}/eqsl-templates`
const itemPath = (callsignId: string, id: string) => `${base(callsignId)}/${encodeURIComponent(id)}`

export interface EqslTextBox {
  id: string
  content: string
  x: number
  y: number
  width: number
  height: number
  fontId: string
  fontSize: number
  color: string
  bold: boolean
  italic: boolean
  alignment: 'LEFT' | 'CENTER' | 'RIGHT'
  verticalAlignment?: 'TOP' | 'MIDDLE' | 'BOTTOM'
}

export interface EqslLayout {
  width: number
  height: number
  backgroundFit: 'COVER' | 'CONTAIN'
  elements: EqslTextBox[]
}

export interface EqslTemplateInput {
  name: string
  enabled: boolean
  imageAttachmentName: string | null
  layout: EqslLayout
}

export interface EqslTemplate {
  id: string
  callsignId: string
  version: number
  businessRevision: string
  name: string
  enabled: boolean
  layout: EqslLayout
  image: {
    attachmentName: string
    path: string
    url: string | null
    unavailableReason: string | null
  } | null
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}

export type EqslTemplateDraft = Pick<EqslTemplate, 'name' | 'enabled' | 'layout' | 'image'> & {
  imageIgnored: boolean
}

export interface EqslTemplatePage {
  items: EqslTemplate[]
  page: number
  size: number
  total: number
}

export interface EqslTemplateOptions {
  canPreview: boolean
  fonts: { id: string; label: string; family: string }[]
  fields: { id: string; label: string; unit: string | null }[]
  limits: {
    maxDimension: number
    maxPixels: number
    maxTextBoxes: number
    maxTextLength: number
    maxTotalTextLength: number
    maxFontSize: number
  }
}

export interface EqslPreviewInput {
  templateId?: string
  qsoId: string
  imageAttachmentName: string | null
  layout: EqslLayout
}

export const eqslTemplateApi = {
  async list(
    callsignId: string,
    params: { page: number; size: number; keyword: string; availableOnly?: boolean },
  ) {
    return (await axiosInstance.get<EqslTemplatePage>(base(callsignId), { params })).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<EqslTemplate>(itemPath(callsignId, id))).data
  },
  async create(callsignId: string, input: EqslTemplateInput & { requestId: string }) {
    return (await axiosInstance.post<EqslTemplate>(base(callsignId), input)).data
  },
  async update(
    callsignId: string,
    id: string,
    input: EqslTemplateInput & { version: number; businessRevision: string },
  ) {
    return (await axiosInstance.put<EqslTemplate>(itemPath(callsignId, id), input)).data
  },
  async retryAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<EqslTemplate>(`${itemPath(callsignId, id)}/retry-audit`)).data
  },
  async options(callsignId: string) {
    return (
      await axiosInstance.get<EqslTemplateOptions>(`${root}/eqsl-template-options`, {
        params: { callsignId },
      })
    ).data
  },
  async validateJson(callsignId: string, text: string, templateId?: string) {
    return (
      await axiosInstance.post<EqslTemplateDraft>(`${base(callsignId)}/validate-json`, text, {
        headers: { 'Content-Type': 'text/plain; charset=utf-8' },
        params: { templateId },
      })
    ).data
  },
  async preview(callsignId: string, input: EqslPreviewInput, signal: AbortSignal) {
    try {
      return (
        await axiosInstance.post<Blob>(`${base(callsignId)}/preview`, input, {
          responseType: 'blob',
          signal,
        })
      ).data
    } catch (error) {
      // Axios also returns JSON failures as Blob when responseType is blob. Preserve server diagnostics.
      if (isAxiosError(error) && error.response?.data instanceof Blob) {
        const body = await error.response.data.text()
        try {
          const parsed: unknown = JSON.parse(body)
          error.response.data =
            parsed &&
            typeof parsed === 'object' &&
            'message' in parsed &&
            typeof parsed.message === 'string'
              ? parsed
              : { message: '预览未能打开，请稍后重试。' }
        } catch {
          error.response.data = { message: '预览未能打开，请稍后重试。' }
        }
      }
      throw error
    }
  },
}
