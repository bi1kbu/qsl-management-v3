import { axiosInstance } from '@halo-dev/api-client'

const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/activities`
const activityPath = (callsignId: string, id: string) =>
  `${base(callsignId)}/${encodeURIComponent(id)}`

export interface StationTemplate {
  myRig: string | null
  myAntenna: string | null
  myFeedline: string | null
  txPwr: string | null
  myCity: string | null
  myGridsquare: string | null
}

export interface ActivityInput {
  name: string
  description: string | null
  startsAt: string | null
  endsAt: string | null
  callsignSuffix: string | null
  template: StationTemplate
}

export interface Activity extends Omit<ActivityInput, 'template'> {
  id: string
  callsignId: string
  version: number
  defaultActivity: boolean
  deleted: boolean
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  template: StationTemplate | null
}

export interface ActivityPage {
  items: Activity[]
  page: number
  size: number
  total: number
}

export const activityApi = {
  async list(
    callsignId: string,
    params: { query?: string; deleted: boolean; page: number; size: number },
  ) {
    return (await axiosInstance.get<ActivityPage>(base(callsignId), { params })).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<Activity>(activityPath(callsignId, id))).data
  },
  async create(callsignId: string, input: ActivityInput & { requestId: string }) {
    return (await axiosInstance.post<Activity>(base(callsignId), input)).data
  },
  async update(callsignId: string, id: string, input: ActivityInput & { version: number }) {
    return (await axiosInstance.put<Activity>(activityPath(callsignId, id), input)).data
  },
  async state(callsignId: string, id: string, version: number, deleted: boolean) {
    return (
      await axiosInstance.post<Activity>(`${activityPath(callsignId, id)}/state`, {
        version,
        deleted,
      })
    ).data
  },
  async retryAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<Activity>(`${activityPath(callsignId, id)}/retry-audit`)).data
  },
}
