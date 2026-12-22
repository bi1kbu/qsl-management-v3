import { axiosInstance } from '@halo-dev/api-client'
import type { BureauInput } from './bureau-api'

export type BureauProposalDetails = Pick<
  BureauInput,
  | 'name'
  | 'country'
  | 'recipient'
  | 'addressLine1'
  | 'addressLine2'
  | 'postalCode'
  | 'phone'
  | 'email'
  | 'instructions'
>
export interface BureauProposal {
  status: {
    id: string
    callsignId: string
    applicationId: string
    state: 'PENDING' | 'APPROVING_NEW' | 'APPROVED' | 'REJECTED'
    bureauId: string | null
    auditPending: boolean
  }
  version: number
  details: BureauProposalDetails
  submittedAt: string
  approvedDetails: BureauProposalDetails | null
  decision: { actor: string; at: string; reason: string | null } | null
}
const base = '/apis/console.api.qsl.halo.run/v1alpha1/bureau-proposals'
const path = (id: string) => `${base}/${encodeURIComponent(id)}`
export const bureauProposalApi = {
  async list(page = 1, includeReviewed = false) {
    return (
      await axiosInstance.get<{
        items: BureauProposal[]
        page: number
        size: number
        total: number
      }>(base, { params: { page, size: 20, includeReviewed } })
    ).data
  },
  async get(id: string) {
    return (await axiosInstance.get<BureauProposal>(path(id))).data
  },
  async approveNew(id: string, version: number, details: BureauProposalDetails) {
    return (
      await axiosInstance.post<BureauProposal>(`${path(id)}/approve-new`, { version, details })
    ).data
  },
  async approveExisting(id: string, version: number, bureauId: string) {
    return (
      await axiosInstance.post<BureauProposal>(`${path(id)}/approve-existing`, {
        version,
        bureauId,
      })
    ).data
  },
  async reject(id: string, version: number, reason: string) {
    return (await axiosInstance.post<BureauProposal>(`${path(id)}/reject`, { version, reason }))
      .data
  },
  async resume(id: string) {
    return (await axiosInstance.post<BureauProposal>(`${path(id)}/continue`)).data
  },
  async retryAudit(id: string) {
    return (await axiosInstance.post<BureauProposal>(`${path(id)}/retry-audit`)).data
  },
}
