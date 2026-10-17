import { axiosInstance } from '@halo-dev/api-client'
export { requestFailure } from './request-failure'
export type { RequestFailure } from './request-failure'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export interface CallsignInstance {
  callsignId: string
  callsign: string
  ownerUsername: string
  createdAt: string
  canWrite: boolean
  defaultActivity: { activityId: string; name: string }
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

export interface Qso extends QsoInput {
  qsoId: string
  callsignId: string
  activityId: string
  createdBy: string
  createdAt: string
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
      await axiosInstance.get<{ items: CallsignInstance[]; canCreate: boolean }>(
        `${base}/instances`,
      )
    ).data
  },
  async createInstance(input: { requestId: string; callsign: string }) {
    return (await axiosInstance.post<CallsignInstance>(`${base}/instances`, input)).data
  },
  async instance(callsignId: string) {
    return (
      await axiosInstance.get<CallsignInstance>(
        `${base}/instances/${encodeURIComponent(callsignId)}`,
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
}
