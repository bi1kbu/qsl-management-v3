import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'

export type GrantLevel = 'READ' | 'OPERATE' | 'MANAGE'
export interface GrantLevels {
  p01: GrantLevel
  p02: GrantLevel
  p03: GrantLevel
}
export interface GrantView extends GrantLevels {
  grantId: string
  callsignId: string
  username: string
  displayName: string | null
  version: number
  active: boolean
  effective: boolean
  inactiveReason: string | null
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}
const scope = (id: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(id)}/grants`
export const grantApi = {
  async target(id: string, username: string) {
    const path = scope(id).slice(0, -'/grants'.length)
    return (
      await axiosInstance.post<{ username: string; displayName: string | null; eligible: boolean }>(
        `${path}/grant-target`,
        { username },
      )
    ).data
  },
  async list(id: string, page = 1) {
    return (await axiosInstance.get<Page<GrantView>>(scope(id), { params: { page, size: 20 } }))
      .data
  },
  async create(id: string, input: GrantLevels & { requestId: string; username: string }) {
    return (await axiosInstance.post<GrantView>(scope(id), input)).data
  },
  async update(
    id: string,
    grantId: string,
    input: GrantLevels & { version: number; active: boolean },
  ) {
    return (
      await axiosInstance.put<GrantView>(`${scope(id)}/${encodeURIComponent(grantId)}`, input)
    ).data
  },
  async revoke(id: string, grant: GrantView) {
    return (
      await axiosInstance.post<GrantView>(
        `${scope(id)}/${encodeURIComponent(grant.grantId)}/revoke`,
        { version: grant.version },
      )
    ).data
  },
  async retryAudit(id: string, grantId: string) {
    return (
      await axiosInstance.post<GrantView>(`${scope(id)}/${encodeURIComponent(grantId)}/retry-audit`)
    ).data
  },
}
