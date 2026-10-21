import { axiosInstance } from '@halo-dev/api-client'

export interface InstanceGovernanceView {
  callsignId: string
  callsign: string
  ownerUsername: string
  ownerAccountCreatedAt: string | null
  ownerBindingRequired: boolean
  ready: boolean
  blocked: boolean
  version: number
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}

export interface OwnerTarget {
  username: string
  displayName: string | null
  accountCreatedAt: string
  eligible: boolean
}

const base = '/apis/console.api.qsl.halo.run/v1alpha1/instance-governance'
const scope = (id: string) => `${base}/${encodeURIComponent(id)}`

export const governanceApi = {
  async list() {
    return (await axiosInstance.get<{ items: InstanceGovernanceView[] }>(base)).data
  },
  async get(id: string) {
    return (await axiosInstance.get<InstanceGovernanceView>(scope(id))).data
  },
  async ownerTarget(id: string, username: string) {
    return (await axiosInstance.post<OwnerTarget>(`${scope(id)}/owner-target`, { username })).data
  },
  async assignOwner(
    id: string,
    input: { version: number; username: string; accountCreatedAt: string },
  ) {
    return (await axiosInstance.put<InstanceGovernanceView>(`${scope(id)}/owner`, input)).data
  },
  async setBlocked(id: string, input: { version: number; blocked: boolean }) {
    return (await axiosInstance.put<InstanceGovernanceView>(`${scope(id)}/block`, input)).data
  },
  async retryAudit(id: string) {
    return (await axiosInstance.post<InstanceGovernanceView>(`${scope(id)}/retry-audit`)).data
  },
}
