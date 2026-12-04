import { axiosInstance } from '@halo-dev/api-client'

const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/activities`
const activityPath = (callsignId: string, id: string) =>
  `${base(callsignId)}/${encodeURIComponent(id)}`

export interface ActivityCandidates {
  rigs: string[]
  antennas: string[]
  feedlines: string[]
  powers: string[]
  cities: string[]
  gridsquares: string[]
}

export type ActivityDefaults = { [Key in keyof ActivityCandidates]: string | null }

export type ActivityMode = 'REGULAR' | 'CONTEST'

export interface ActivityRegularDefaults {
  call?: string | null
  freq?: string | null
  band?: string | null
  mode?: string | null
}

export type ContestFieldType = 'TEXT' | 'INTEGER' | 'NUMBER' | 'CHOICE' | 'BOOLEAN'
export type PresetFieldWidth = '1' | '1/2' | '1/3' | '1/4'

export interface ContestPresetField {
  hidden?: boolean
  name: string
  adifKey: string
  type: ContestFieldType | 'SYSTEM'
  required: boolean
  defaultValue?: string | null
  maxLength?: number | null
  min?: string | null
  max?: string | null
  options?: string[] | null
  row?: number | null
  width?: PresetFieldWidth | null
}

export interface ContestPreset {
  version: number
  fields: ContestPresetField[]
}

export interface ActivityInput {
  name: string
  description: string | null
  startsAt: string | null
  endsAt: string | null
  callsignSuffix: string | null
  candidates: ActivityCandidates
  defaults?: ActivityDefaults | null
  mode?: ActivityMode
  regularDefaults?: ActivityRegularDefaults | null
  regularPreset?: ContestPreset | null
  contestPreset?: ContestPreset | null
  tags?: string[]
}

export interface Activity extends ActivityInput {
  defaults: ActivityDefaults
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
}

export interface ActivityPage {
  items: Activity[]
  page: number
  size: number
  total: number
}

export interface SharedContestPreset {
  id: string
  version: number
  name: string
  preset: ContestPreset
  archived: boolean
  auditPending: boolean
}

type SharedPresetInput = Pick<SharedContestPreset, 'name' | 'preset' | 'archived'>
const sharedPath = '/apis/console.api.qsl.halo.run/v1alpha1/shared-contest-presets'

export const contestPresetApi = {
  async starter() {
    return (
      await axiosInstance.get<ContestPreset>(
        '/apis/console.api.qsl.halo.run/v1alpha1/activity-preset-default',
      )
    ).data
  },
  async fieldCatalog() {
    return (
      await axiosInstance.get<Record<string, string>>(
        '/apis/console.api.qsl.halo.run/v1alpha1/contest-field-catalog',
      )
    ).data
  },
  async list(page: number, callsignId?: string) {
    const path = callsignId ? `${base(callsignId)}/contest-presets` : sharedPath
    return (
      await axiosInstance.get<{
        items: SharedContestPreset[]
        page: number
        size: number
        total: number
      }>(path, { params: { page, size: 20 } })
    ).data
  },
  async create(input: SharedPresetInput & { requestId: string }) {
    return (await axiosInstance.post<SharedContestPreset>(sharedPath, input)).data
  },
  async update(id: string, input: SharedPresetInput & { version: number }) {
    return (
      await axiosInstance.put<SharedContestPreset>(`${sharedPath}/${encodeURIComponent(id)}`, input)
    ).data
  },
  async retryAudit(id: string) {
    return (
      await axiosInstance.post<SharedContestPreset>(
        `${sharedPath}/${encodeURIComponent(id)}/retry-audit`,
      )
    ).data
  },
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
