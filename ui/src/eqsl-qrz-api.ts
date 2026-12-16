import { axiosInstance } from '@halo-dev/api-client'
import type { QrzProfileDetails } from './reference-api'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'
const settingsPath = `${base}/qrz-settings`
const webSessionPath = `${base}/qrz-web-session`

interface QrzVersion {
  version: number | null
  businessRevision: string | null
}

export interface EqslQrzSettings extends QrzVersion {
  method: 'XML' | 'WEB'
  xmlConfigured: boolean
  xmlUsername: string | null
  updatedBy: string | null
  updatedAt: string | null
  auditPending: boolean
}

type CredentialAction = { action: 'KEEP' | 'CLEAR' }
export interface EqslQrzInput extends QrzVersion {
  method: 'XML' | 'WEB'
  xml: CredentialAction | { action: 'REPLACE'; username: string; password: string }
}

export interface QrzWebSession extends QrzVersion {
  method: 'XML' | 'WEB'
  webConfigured: boolean
  xmlAvailable: boolean
  batchIntervalSeconds: number
  updatedAt: string | null
  auditPending: boolean
}

export type QrzWebUpdate = QrzVersion &
  (
    | { action: 'COOKIE'; cookie: string }
    | { action: 'LOGIN'; username: string; password: string }
    | { action: 'CLEAR' }
    | { action: 'BATCH_INTERVAL'; batchIntervalSeconds: number }
  )

export interface EqslEmailCandidate {
  address: string
  evidence: {
    location: 'XML_EMAIL_FIELD' | 'HTML_MAILTO' | 'HTML_VISIBLE_TEXT' | 'HTML_QRZ_QMAIL'
    section: string
    originalValue: string
    context: string
  }[]
}

export interface EqslEmailCandidates {
  profile?: QrzProfileDetails | null
  callsign: string
  method: 'XML' | 'WEB'
  candidates: {
    source: 'OFFICIAL_XML' | 'PROVIDED_HTML'
    candidates: EqslEmailCandidate[]
    notices: string[]
  }
}

export const eqslQrzApi = {
  async get() {
    return (await axiosInstance.get<EqslQrzSettings>(settingsPath)).data
  },
  async update(input: EqslQrzInput) {
    return (await axiosInstance.put<EqslQrzSettings>(settingsPath, input)).data
  },
  async retryAudit() {
    return (await axiosInstance.post<EqslQrzSettings>(`${settingsPath}/retry-audit`)).data
  },
  async webSession() {
    return (await axiosInstance.get<QrzWebSession>(webSessionPath)).data
  },
  async updateWebSession(input: QrzWebUpdate) {
    return (await axiosInstance.put<QrzWebSession>(webSessionPath, input)).data
  },
  async retryWebAudit() {
    return (await axiosInstance.post<QrzWebSession>(`${base}/qrz-web-session-retry-audit`)).data
  },
  async candidates(callsign: string) {
    return (
      await axiosInstance.post<EqslEmailCandidates>(`${base}/qrz-email-candidates`, { callsign })
    ).data
  },
}
