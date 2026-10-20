import { axiosInstance } from '@halo-dev/api-client'
export { requestFailure, writeFailure } from './request-failure'
export type { RequestFailure } from './request-failure'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export interface CallsignInstance {
  callsignId: string
  callsign: string
  ownerUsername: string
  createdAt: string
  canWrite: boolean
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
  address: string | null
  recipient: string | null
  postalCode: string | null
  country: string | null
  phone: string | null
  email: string | null
}

export interface ProfileInput {
  callsign: string
  grid: string
  address: string
  recipient: string
  postalCode: string
  country: string
  phone: string
  email: string
}

export interface QsoInput {
  stationCallsign: string
  call: string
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
}

export interface Qso extends Omit<
  QsoInput,
  'band' | 'freq' | 'myCity' | 'myGridsquare' | 'qth' | 'address' | 'gridsquare'
> {
  band: string | null
  freq: string | null
  myCity: string | null
  myGridsquare: string | null
  qth: string | null
  address: string | null
  gridsquare: string | null
  qsoId: string
  callsignId: string
  activityId: string
  createdBy: string
  createdAt: string
  version: number
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}

export interface QsoPage {
  items: Qso[]
  page: number
  size: number
  total: number
}

export const api = {
  async instances() {
    return (
      await axiosInstance.get<{
        items: CallsignInstance[]
        incompleteItems: IncompleteInstance[]
        canCreate: boolean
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
  async qsos(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<QsoPage>(`${base}/instances/${encodeURIComponent(callsignId)}/qsos`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async createQso(callsignId: string, input: QsoInput & { requestId: string }) {
    return (
      await axiosInstance.post<Qso>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos`,
        input,
      )
    ).data
  },
  async qso(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.get<Qso>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}`,
      )
    ).data
  },
  async updateQso(callsignId: string, qsoId: string, input: QsoInput & { version: number }) {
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
}
