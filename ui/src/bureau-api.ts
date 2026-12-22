import { axiosInstance } from '@halo-dev/api-client'

const base = '/apis/console.api.qsl.halo.run/v1alpha1/bureaus'
const bureauPath = (id: string) => `${base}/${encodeURIComponent(id)}`

export interface BureauInput {
  name: string
  country: string
  recipient: string
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  serviceArea: string | null
  phone: string | null
  email: string | null
  instructions: string | null
  verifiedAt: string | null
  enabled: boolean
}

export interface Bureau extends Omit<BureauInput, 'country'> {
  country: string | null
  id: string
  version: number
  deleted: boolean
  createdBy: string | null
  createdAt: string | null
  updatedBy: string | null
  updatedAt: string | null
  auditPending: boolean
  canManage: boolean
}

export interface BureauPage {
  items: Bureau[]
  page: number
  size: number
  total: number
  canManage: boolean
}

export const bureauApi = {
  async list(params: {
    query: string
    enabled?: boolean
    deleted: boolean
    page: number
    size: number
  }) {
    return (await axiosInstance.get<BureauPage>(base, { params })).data
  },
  async get(id: string) {
    return (await axiosInstance.get<Bureau>(bureauPath(id))).data
  },
  async create(input: BureauInput & { requestId: string }) {
    return (await axiosInstance.post<Bureau>(base, input)).data
  },
  async update(id: string, input: BureauInput & { version: number }) {
    return (await axiosInstance.put<Bureau>(bureauPath(id), input)).data
  },
  async state(id: string, version: number, deleted: boolean) {
    return (await axiosInstance.post<Bureau>(`${bureauPath(id)}/state`, { version, deleted })).data
  },
  async retryAudit(id: string) {
    return (await axiosInstance.post<Bureau>(`${bureauPath(id)}/retry-audit`)).data
  },
}
