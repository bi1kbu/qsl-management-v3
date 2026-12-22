import type { QsoDetailsInput } from './qso-details'
import type { QsoImportOrigin } from './import-api'
import { axiosInstance } from '@halo-dev/api-client'
export { requestFailure, writeFailure } from './request-failure'
export type { RequestFailure } from './request-failure'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export interface InstancePermissions {
  p01Operate: boolean
  p01Manage: boolean
  p02Operate: boolean
  p02Manage: boolean
  p03Operate: boolean
  p03Manage: boolean
  canContinueCards: boolean
  canManageExistingCards: boolean
  manageGrants: boolean
  readAudit: boolean
  viewDeletedCards: boolean
  readReceiptLink: boolean
  p01AuditRecovery: boolean
  p02AuditRecovery: boolean
  p03AuditRecovery: boolean
}

export interface CallsignInstance {
  callsignId: string
  callsign: string
  ownerUsername: string
  blocked: boolean
  createdAt: string
  permissions: InstancePermissions
  version: number
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  profile: CallsignProfile
  defaultActivity: { activityId: string; name: string }
}

export interface IncompleteInstance {
  callsignId: string
  callsign: string
  ownerUsername: string
  createdAt: string
}

export interface CallsignProfile {
  grid: string | null
  addressLine1: string | null
  addressLine2: string | null
  recipient: string | null
  postalCode: string | null
  country: string | null
  phone: string | null
  email: string | null
  addressLine1En: string | null
  addressLine2En: string | null
  recipientEn: string | null
  postalCodeEn: string | null
  countryEn: string | null
  phoneEn: string | null
  emailEn: string | null
}

export interface ProfileInput {
  callsign: string
  grid: string
  addressLine1: string
  addressLine2: string
  recipient: string
  postalCode: string
  country: string
  phone: string
  email: string
  addressLine1En: string
  addressLine2En: string
  recipientEn: string
  postalCodeEn: string
  countryEn: string
  phoneEn: string
  emailEn: string
}

export interface QsoInput {
  details?: QsoDetailsInput | null
  confirmFrequencyConflict?: boolean
  stationCallsign: string
  call: string
  callSubject: string
  qsoDate: string
  timeOn: string
  mode: string
  band: string
  freq: string
  myCity: string
  myGridsquare: string
  qth: string
  address: string
  gridsquare: string
  myRig: string
  myAntenna: string
  myFeedline: string
  txPwr: string
  rig: string
  antenna: string
  feedline: string
  rxPwr: string
}

export interface Qso extends Omit<
  QsoInput,
  | 'band'
  | 'freq'
  | 'myCity'
  | 'myGridsquare'
  | 'qth'
  | 'address'
  | 'gridsquare'
  | 'callSubject'
  | 'myRig'
  | 'myAntenna'
  | 'myFeedline'
  | 'txPwr'
  | 'rig'
  | 'antenna'
  | 'feedline'
  | 'rxPwr'
  | 'qsoDate'
  | 'timeOn'
  | 'stationCallsign'
  | 'call'
  | 'mode'
> {
  callSubject: string | null
  myRig: string | null
  myAntenna: string | null
  myFeedline: string | null
  txPwr: string | null
  rig: string | null
  antenna: string | null
  feedline: string | null
  rxPwr: string | null
  band: string | null
  freq: string | null
  myCity: string | null
  myGridsquare: string | null
  qth: string | null
  address: string | null
  gridsquare: string | null
  qsoDate: string | null
  timeOn: string | null
  stationCallsign: string | null
  call: string | null
  mode: string | null
  qsoId: string
  deleted: boolean
  cardSuppressed: boolean
  cardSuppressionPending: boolean
  callsignId: string
  activityId: string
  activityName: string | null
  createdBy: string
  createdAt: string
  version: number
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  referencePending: boolean
  referenceWarnings: string[]
  contactProfileId: string | null
  importOrigin: QsoImportOrigin | null
}

export interface QsoTag {
  source: string
  label: string
}

export interface QsoRecord extends Qso {
  activityTags?: string[]
  dynamicTags?: QsoTag[]
  unavailableTagSources?: string[]
}

export interface QsoPage {
  items: Qso[]
  page: number
  size: number
  total: number
  activityTags?: Record<string, string[]>
  dynamicTags?: Record<string, QsoTag[]>
  unavailableTagSources?: string[]
}

export type ReferenceField = 'RIG' | 'ANTENNA' | 'FEEDLINE' | 'POWER' | 'QTH' | 'GRID'
export interface ReferenceSuggestions {
  subject: string | null
  requiresSubject: boolean
  items: { id: string; value: string; source: 'USED' | 'MODEL'; label?: string }[]
}

export const api = {
  async referenceSuggestions(params: {
    call: string
    subject?: string
    field?: ReferenceField
    query?: string
    brand?: string
    scope?: 'models'
  }) {
    return (
      await axiosInstance.get<ReferenceSuggestions>(`${base}/reference-suggestions`, { params })
    ).data
  },
  async instances() {
    return (
      await axiosInstance.get<{
        items: CallsignInstance[]
        incompleteItems: IncompleteInstance[]
        canCreate: boolean
        canManageSiteGrants: boolean
        canManageSiteGovernance: boolean
        canManageCrossParcels: boolean
      }>(`${base}/instances`)
    ).data
  },
  async createInstance(input: { requestId: string; callsign: string }) {
    return (await axiosInstance.post<CallsignInstance>(`${base}/instances`, input)).data
  },
  async completeInstance(callsignId: string) {
    return (
      await axiosInstance.post<CallsignInstance>(
        `${base}/instances/${encodeURIComponent(callsignId)}/complete`,
      )
    ).data
  },
  async instance(callsignId: string) {
    return (
      await axiosInstance.get<CallsignInstance>(
        `${base}/instances/${encodeURIComponent(callsignId)}`,
      )
    ).data
  },
  async updateProfile(callsignId: string, input: ProfileInput & { version: number }) {
    return (
      await axiosInstance.put<CallsignInstance>(
        `${base}/instances/${encodeURIComponent(callsignId)}/profile`,
        input,
      )
    ).data
  },
  async retryInstanceAudit(callsignId: string) {
    return (
      await axiosInstance.post<CallsignInstance>(
        `${base}/instances/${encodeURIComponent(callsignId)}/retry-audit`,
      )
    ).data
  },
  async qsos(callsignId: string, page = 1, order?: import('./qso-query').QsoOrder) {
    return (
      await axiosInstance.get<QsoPage>(`${base}/instances/${encodeURIComponent(callsignId)}/qsos`, {
        params: { page, size: 20, ...order },
      })
    ).data
  },
  async callsignSuggestions(callsignId: string, query: string) {
    return (
      await axiosInstance.get<{ items: string[] }>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/callsign-suggestions`,
        { params: { query } },
      )
    ).data.items
  },
  async createQso(
    callsignId: string,
    input: QsoInput & {
      requestId: string
      activityId?: string
      activityVersion?: number
      contestValues?: Record<string, string>
      regularValues?: Record<string, string>
    },
  ) {
    return (
      await axiosInstance.post<Qso>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos`,
        input,
      )
    ).data
  },
  async qso(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.get<QsoRecord>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}`,
      )
    ).data
  },
  async updateQso(
    callsignId: string,
    qsoId: string,
    input: QsoInput & { version: number; confirmIncomplete?: boolean },
  ) {
    return (
      await axiosInstance.put<Qso>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}`,
        input,
      )
    ).data
  },
  async retryQsoAudit(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.post<Qso>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}/retry-audit`,
      )
    ).data
  },
  async resumeQsoReference(callsignId: string, qsoId: string) {
    await axiosInstance.post(
      `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}/resume-reference`,
    )
    return this.qso(callsignId, qsoId)
  },
}
