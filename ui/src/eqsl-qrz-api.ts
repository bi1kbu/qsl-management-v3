import { axiosInstance } from '@halo-dev/api-client'

const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`

export interface EqslQrzSettings {
  callsignId: string
  version: number | null
  businessRevision: string | null
  method: 'XML' | 'WEB'
  xmlConfigured: boolean
  xmlUsername: string | null
  webConfigured: boolean
  updatedBy: string | null
  updatedAt: string | null
  auditPending: boolean
}

type CredentialAction = { action: 'KEEP' | 'CLEAR' }
export interface EqslQrzInput {
  version: number | null
  businessRevision: string | null
  method: 'XML' | 'WEB'
  xml: CredentialAction | { action: 'REPLACE'; username: string; password: string }
  web: CredentialAction | { action: 'REPLACE'; cookie: string }
}

export interface EqslEmailCandidate {
  address: string
  evidence: {
    location: 'XML_EMAIL_FIELD' | 'HTML_MAILTO' | 'HTML_VISIBLE_TEXT'
    section: string
    originalValue: string
    context: string
  }[]
}

export interface EqslEmailCandidates {
  callsign: string
  method: 'XML' | 'WEB'
  candidates: {
    source: 'OFFICIAL_XML' | 'PROVIDED_HTML'
    candidates: EqslEmailCandidate[]
    notices: string[]
  }
}

export const eqslQrzApi = {
  async get(callsignId: string) {
    return (await axiosInstance.get<EqslQrzSettings>(`${base(callsignId)}/eqsl-qrz-settings`)).data
  },
  async update(callsignId: string, input: EqslQrzInput) {
    return (
      await axiosInstance.put<EqslQrzSettings>(`${base(callsignId)}/eqsl-qrz-settings`, input)
    ).data
  },
  async retryAudit(callsignId: string) {
    return (
      await axiosInstance.post<EqslQrzSettings>(`${base(callsignId)}/eqsl-qrz-settings/retry-audit`)
    ).data
  },
  async candidates(callsignId: string, callsign: string) {
    return (
      await axiosInstance.post<EqslEmailCandidates>(`${base(callsignId)}/eqsl-email-candidates`, {
        callsign,
      })
    ).data
  },
}
