import { axiosInstance } from '@halo-dev/api-client'
import type { ReceivingMethod } from './self-profile-api'
import type { OrderDirection } from './table-order'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'
const profilePath = (id: string) => `${base}/shared-profiles/${encodeURIComponent(id)}`
const equipmentPath = (id: string) => `${base}/equipment-models/${encodeURIComponent(id)}`

const equipmentCatalogLabels = {
  RIG: '设备',
  ANTENNA: '天线',
} as const
export const equipmentCategoryOptions = Object.entries(equipmentCatalogLabels).map(
  ([value, label]) => ({
    value,
    label,
  }),
)
export type CatalogEquipmentCategory = keyof typeof equipmentCatalogLabels
export type EquipmentCategory = CatalogEquipmentCategory | 'FEEDLINE'
export interface EquipmentEntryOptions {
  brands: { name: string; chineseName: string | null }[]
  models: {
    category: CatalogEquipmentCategory
    brand: string | null
    model: string
    chineseName: string | null
    aliases: string[]
  }[]
}
export type CandidateField = EquipmentCategory | 'POWER' | 'QTH' | 'GRID'
export const candidateLabels: Record<CandidateField, string> = {
  RIG: '设备',
  ANTENNA: '天线',
  FEEDLINE: '馈线',
  POWER: '功率（W）',
  QTH: 'QTH',
  GRID: '网格',
}
export const equipmentLabels: Record<EquipmentCategory, string> = {
  ...equipmentCatalogLabels,
  FEEDLINE: '馈线',
}
export interface ReferenceHistory {
  createdBy: string | null
  createdAt: string | null
  updatedBy: string | null
  updatedAt: string | null
}
export interface ProfileCandidate extends ReferenceHistory {
  id: string
  field: CandidateField
  value: string
  modelId: string | null
  source: string | null
  deleted: boolean
}
export interface AddressInput {
  recipient: string
  country: string | null
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  phone: string | null
  email: string | null
  instructions: string | null
  source: string | null
  verifiedAt: string | null
}
export interface ProfileAddress
  extends Omit<AddressInput, 'recipient' | 'addressLine2'>, ReferenceHistory {
  id: string
  recipient: string | null
  addressLine2: string | null
  deleted: boolean
}
export interface SharedProfile extends ReferenceHistory {
  id: string
  subject: string
  note: string | null
  email: string | null
  phone?: string | null
  receivingMethod?: ReceivingMethod | null
  receivingBureauId?: string | null
  deleted: boolean
  version: number
  auditPending: boolean
  claimed: boolean
  canDelete: boolean
  canRetryAudit: boolean
  candidates: ProfileCandidate[]
  addresses: ProfileAddress[]
  defaultAddressId: string | null
}
export interface EquipmentInput {
  category: EquipmentCategory
  brand: string | null
  model: string
  chineseName: string | null
  aliases: string[]
  source: string | null
}
export interface EquipmentBrand {
  id: string
  version: number
  name: string
  chineseName?: string | null
  label: string
  auditPending: boolean
}
export interface EquipmentModel extends EquipmentInput, ReferenceHistory {
  displayName: string
  chineseBrand: string | null
  id: string
  version: number
  deleted: boolean
  auditPending: boolean
}
export interface ReferencePage<T> {
  items: T[]
  page: number
  size: number
  total: number
}
export interface ProfileContactFollowUp {
  subject: string
  profileId: string | null
  deleted: boolean
  missingEmail: boolean
  missingAddress: boolean
}
export type ProfileContactFollowUps = ReferencePage<ProfileContactFollowUp>
export type ProfileContactFollowUpStatus =
  | 'MISSING_PROFILE'
  | 'MISSING_EMAIL'
  | 'MISSING_ADDRESS'
  | 'DELETED'
export interface QrzProfileDetails {
  recipient: string | null
  country: string | null
  address: string | null
  postalCode: string | null
  phone: string | null
  instructions: string | null
  source: string | null
  rawText: string | null
  notices: string[]
}
export interface BasicProfileContact {
  status:
    | 'CREATED'
    | 'UPDATED'
    | 'ALREADY_HAS_EMAIL'
    | 'DELETED'
    | 'AUDIT_PENDING'
    | 'NOT_ELIGIBLE'
    | 'QRZ_NOT_FOUND'
    | 'NO_EMAIL'
    | 'REVIEW_REQUIRED'
    | 'WEB_SESSION_EXPIRED'
  profileId: string | null
  email: string | null
  profile?: QrzProfileDetails | null
}
export interface CompleteProfileContactInput {
  requestId: string
  subject: string
  profileId: string | null
  address: AddressInput & { version: number | null }
}
export type ProposalStatus = 'PENDING' | 'IGNORED' | 'LINKED' | 'APPROVED'
export interface EquipmentProposal extends ReferenceHistory {
  id: string
  category: EquipmentCategory
  name: string
  status: ProposalStatus
  linkedModelId: string | null
  version: number
  auditPending: boolean
}
const proposalPath = (id: string) => `${base}/equipment-proposals/${encodeURIComponent(id)}`
export const referenceApi = {
  async lookupProfile(subject: string) {
    return (
      await axiosInstance.get<SharedProfile>(`${base}/shared-profiles/lookup`, {
        params: { subject },
      })
    ).data
  },
  async proposals(params: { query: string; status: ProposalStatus; page: number; size: number }) {
    return (
      await axiosInstance.get<ReferencePage<EquipmentProposal>>(`${base}/equipment-proposals`, {
        params,
      })
    ).data
  },
  async adoptProposal(id: string, input: EquipmentInput & { version: number }) {
    return (await axiosInstance.post<EquipmentModel>(`${proposalPath(id)}/adopt`, input)).data
  },
  async linkProposal(id: string, version: number, modelId: string) {
    return (
      await axiosInstance.post<EquipmentProposal>(`${proposalPath(id)}/link`, { version, modelId })
    ).data
  },
  async proposalState(id: string, version: number, ignored: boolean) {
    return (
      await axiosInstance.post<EquipmentProposal>(`${proposalPath(id)}/state`, { version, ignored })
    ).data
  },
  async retryProposalAudit(id: string) {
    return (await axiosInstance.post<EquipmentProposal>(`${proposalPath(id)}/retry-audit`)).data
  },
  async profiles(params: {
    query: string
    deleted: boolean
    page: number
    size: number
    order: OrderDirection
  }) {
    return (
      await axiosInstance.get<ReferencePage<SharedProfile>>(`${base}/shared-profiles`, { params })
    ).data
  },
  async profileContactFollowUps(params: {
    query: string
    status?: ProfileContactFollowUpStatus
    page: number
    size: number
  }) {
    return (
      await axiosInstance.get<ProfileContactFollowUps>(
        `${base}/shared-profiles/contact-follow-ups`,
        {
          params,
        },
      )
    ).data
  },
  async saveBasicProfileContact(subject: string) {
    return (
      await axiosInstance.post<BasicProfileContact>(`${base}/shared-profile-basic-contacts`, {
        subject,
      })
    ).data
  },
  async completeProfileContact(input: CompleteProfileContactInput) {
    return (
      await axiosInstance.post<SharedProfile>(`${base}/shared-profile-complete-contacts`, input)
    ).data
  },
  async createProfile(input: {
    requestId: string
    subject: string
    note: string | null
    email: string | null
  }) {
    return (await axiosInstance.post<SharedProfile>(`${base}/shared-profiles`, input)).data
  },
  async profile(id: string) {
    return (await axiosInstance.get<SharedProfile>(profilePath(id))).data
  },
  async updateProfile(
    id: string,
    input: { version: number; note: string | null; email: string | null },
  ) {
    return (await axiosInstance.put<SharedProfile>(profilePath(id), input)).data
  },
  async profileState(id: string, version: number, deleted: boolean) {
    return (
      await axiosInstance.post<SharedProfile>(`${profilePath(id)}/state`, { version, deleted })
    ).data
  },
  async retryProfileAudit(id: string) {
    return (await axiosInstance.post<SharedProfile>(`${profilePath(id)}/retry-audit`)).data
  },
  async saveCandidate(
    profileId: string,
    id: string | undefined,
    input: { version: number; field: CandidateField; value: string; source: string | null },
  ) {
    const path = `${profilePath(profileId)}/candidates`
    return id
      ? (
          await axiosInstance.put<SharedProfile>(`${path}/${encodeURIComponent(id)}`, {
            version: input.version,
            value: input.value,
            source: input.source,
          })
        ).data
      : (await axiosInstance.post<SharedProfile>(path, input)).data
  },
  async candidateState(profileId: string, id: string, version: number, deleted: boolean) {
    return (
      await axiosInstance.post<SharedProfile>(
        `${profilePath(profileId)}/candidates/${encodeURIComponent(id)}/state`,
        { version, deleted },
      )
    ).data
  },
  async saveAddress(
    profileId: string,
    id: string | undefined,
    input: AddressInput & { version: number },
  ) {
    const path = `${profilePath(profileId)}/addresses`
    return id
      ? (await axiosInstance.put<SharedProfile>(`${path}/${encodeURIComponent(id)}`, input)).data
      : (await axiosInstance.post<SharedProfile>(path, input)).data
  },
  async addressState(profileId: string, id: string, version: number, deleted: boolean) {
    return (
      await axiosInstance.post<SharedProfile>(
        `${profilePath(profileId)}/addresses/${encodeURIComponent(id)}/state`,
        { version, deleted },
      )
    ).data
  },
  async defaultAddress(profileId: string, version: number, addressId: string | null) {
    return (
      await axiosInstance.put<SharedProfile>(`${profilePath(profileId)}/default-address`, {
        version,
        addressId,
      })
    ).data
  },
  async equipment(params: {
    query: string
    brand?: string
    category?: EquipmentCategory
    deleted: boolean
    page: number
    size: number
  }) {
    return (
      await axiosInstance.get<ReferencePage<EquipmentModel>>(`${base}/equipment-models`, { params })
    ).data
  },
  async brands(params: { query: string; page: number; size: number }) {
    return (
      await axiosInstance.get<ReferencePage<EquipmentBrand>>(`${base}/equipment-brands`, { params })
    ).data
  },
  async saveBrand(input: { name: string; chineseName: string | null; version: number | null }) {
    return (await axiosInstance.post<EquipmentBrand>(`${base}/equipment-brands`, input)).data
  },
  async model(id: string) {
    return (await axiosInstance.get<EquipmentModel>(equipmentPath(id))).data
  },
  async createModel(input: EquipmentInput & { requestId: string }) {
    return (await axiosInstance.post<EquipmentModel>(`${base}/equipment-models`, input)).data
  },
  async equipmentEntryOptions() {
    return (await axiosInstance.get<EquipmentEntryOptions>(`${base}/equipment-entry-options`)).data
  },
  async updateModel(id: string, input: EquipmentInput & { version: number }) {
    return (await axiosInstance.put<EquipmentModel>(equipmentPath(id), input)).data
  },
  async modelState(id: string, version: number, deleted: boolean) {
    return (
      await axiosInstance.post<EquipmentModel>(`${equipmentPath(id)}/state`, { version, deleted })
    ).data
  },
  async retryModelAudit(id: string) {
    return (await axiosInstance.post<EquipmentModel>(`${equipmentPath(id)}/retry-audit`)).data
  },
}
