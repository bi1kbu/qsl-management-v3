import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'

const scope = (callsignId: string | undefined) =>
  `/apis/console.api.qsl.halo.run/v1alpha1${callsignId ? `/instances/${encodeURIComponent(callsignId)}` : ''}`

export type ParcelRoute = 'DIRECT' | 'BUREAU'
export interface ParcelFilters {
  eyeballOnly?: boolean
  keyword?: string
  senderId?: string
  recipientCallsign?: string
  route?: ParcelRoute
  dispatched?: boolean
  received?: string
  from?: string
  to?: string
}
export interface ParcelGroupInput {
  callsignId: string
  recipientCallsign: string
  email: string | null
  cards: { cardId: string; cardVersion: number }[]
}
export interface ParcelContactInput {
  route: ParcelRoute
  bureauId: string | null
  bureauVersion: number | null
  recipient: string
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  country: string | null
  phone: string | null
}

export interface PostalContact {
  recipient: string
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  country: string | null
  phone: string | null
  email: string | null
}

export interface Receipt {
  method: string
  at: string
}

export interface ConfirmationGroup {
  groupId: string
  callsignId: string
  senderCallsign: string
  recipientCallsign: string
  cardIds: string[]
  receipt: Receipt | null
  email: string | null
  active: boolean
}

export interface ParcelMovement {
  requestId: string
  cardId: string
  version: number
  cardVersion: number
  actor: string
  at: string
}
export interface ParcelRecall extends ParcelMovement {
  note: string | null
  cancellation: {
    requestId: string
    version: number
    reason: string
    actor: string
    at: string
  } | null
}

export interface ParcelSummary {
  parcelId: string
  version: number
  groups: ConfirmationGroup[]
  route: ParcelRoute
  bureauId: string | null
  bureauName: string | null
  bureauVersion: number | null
  partial: boolean
  canManage: boolean
  canRetryAudit: boolean
  dispatch: { method: string; trackingNumber: string | null; actor: string; at: string } | null
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  terminated: boolean
  canCancelRecall: boolean
  recalls: ParcelRecall[]
  removals: ParcelMovement[]
  resendOrigins: { cardId: string; parcelId: string; recallId: string }[]
}

export interface Parcel extends ParcelSummary, Omit<PostalContact, 'email'> {
  email?: string | null
}

export interface CreateParcel extends ParcelContactInput {
  requestId: string
  groups: ParcelGroupInput[]
}
export interface EditParcel extends ParcelContactInput {
  version: number
  groupEmails: { groupId: string; email: string | null }[]
}
export interface AddParcelCards {
  requestId: string
  version: number
  groups: ParcelGroupInput[]
}

export const parcelApi = {
  async list(
    callsignId: string | undefined,
    page = 1,
    pending = false,
    filters: ParcelFilters = {},
    idOrder?: OrderDirection,
  ) {
    return (
      await axiosInstance.get<Page<ParcelSummary>>(
        `${scope(callsignId)}/parcels${pending ? '/audit-pending' : ''}`,
        { params: { page, size: 20, ...filters, idOrder } },
      )
    ).data
  },
  async get(callsignId: string | undefined, parcelId: string) {
    return (
      await axiosInstance.get<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}`,
      )
    ).data
  },
  async status(callsignId: string | undefined, parcelId: string) {
    return (
      await axiosInstance.get<ParcelSummary>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/status`,
      )
    ).data
  },
  async forCard(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<{
        parcel: ParcelSummary | null
        history: ParcelSummary[]
        recipientCallsign: string | null
      }>(`${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/delivery`)
    ).data
  },
  async create(callsignId: string | undefined, input: CreateParcel) {
    return (await axiosInstance.post<Parcel>(`${scope(callsignId)}/parcels`, input)).data
  },
  async edit(callsignId: string | undefined, parcelId: string, input: EditParcel) {
    return (
      await axiosInstance.put<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}`,
        input,
      )
    ).data
  },
  async dispatch(
    callsignId: string | undefined,
    parcelId: string,
    input: { version: number; method: string; trackingNumber: string | null },
  ) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/dispatch`,
        input,
      )
    ).data
  },
  async removeCard(
    callsignId: string | undefined,
    parcelId: string,
    input: Pick<ParcelMovement, 'requestId' | 'version' | 'cardId' | 'cardVersion'>,
  ) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/remove-card`,
        input,
      )
    ).data
  },
  async recallCard(
    callsignId: string | undefined,
    parcelId: string,
    input: Pick<ParcelMovement, 'requestId' | 'version' | 'cardId' | 'cardVersion'> & {
      note: string | null
    },
  ) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/recall-card`,
        input,
      )
    ).data
  },
  async cancelRecall(
    callsignId: string | undefined,
    parcelId: string,
    input: { requestId: string; version: number; recallId: string; reason: string },
  ) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/cancel-recall`,
        input,
      )
    ).data
  },
  async retryAudit(callsignId: string | undefined, parcelId: string) {
    return (
      await axiosInstance.post<ParcelSummary>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/retry-audit`,
      )
    ).data
  },
  async addCards(callsignId: string | undefined, parcelId: string, input: AddParcelCards) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/add-cards`,
        input,
      )
    ).data
  },
  async link(callsignId: string | undefined, parcelId: string, groupId: string) {
    return (
      await axiosInstance.get<{ path: string }>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/receipt-link`,
        { params: { groupId } },
      )
    ).data
  },
}
