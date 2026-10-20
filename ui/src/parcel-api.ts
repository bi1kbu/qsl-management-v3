import { axiosInstance } from '@halo-dev/api-client'
import type { Page } from './card-api'

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`

export interface PostalContact {
  recipient: string
  address: string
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
}

export interface ParcelSummary {
  parcelId: string
  version: number
  groups: ConfirmationGroup[]
  route: 'DIRECT'
  dispatch: { method: string; trackingNumber: string | null; actor: string; at: string } | null
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  terminated: boolean
  returnTask: {
    requestId: string
    cardId: string
    actor: string
    at: string
    completed: boolean
  } | null
}

export interface Parcel extends ParcelSummary, PostalContact {}

export interface CreateParcel extends PostalContact {
  requestId: string
  cardId: string
  cardVersion: number
  recipientCallsign: string
}

export const parcelApi = {
  async list(callsignId: string, page = 1, pending = false) {
    return (
      await axiosInstance.get<Page<ParcelSummary>>(
        `${scope(callsignId)}/parcels${pending ? '/audit-pending' : ''}`,
        { params: { page, size: 20 } },
      )
    ).data
  },
  async get(callsignId: string, parcelId: string) {
    return (
      await axiosInstance.get<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}`,
      )
    ).data
  },
  async status(callsignId: string, parcelId: string) {
    return (
      await axiosInstance.get<ParcelSummary>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/status`,
      )
    ).data
  },
  async forCard(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<{ parcel: ParcelSummary | null }>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/delivery`,
      )
    ).data
  },
  async create(callsignId: string, input: CreateParcel) {
    return (await axiosInstance.post<Parcel>(`${scope(callsignId)}/parcels`, input)).data
  },
  async edit(callsignId: string, parcelId: string, input: PostalContact & { version: number }) {
    return (
      await axiosInstance.put<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}`,
        input,
      )
    ).data
  },
  async dispatch(
    callsignId: string,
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
  async returnCard(
    callsignId: string,
    parcelId: string,
    input: { requestId: string; version: number; cardId: string; cardVersion: number },
  ) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/return-card`,
        input,
      )
    ).data
  },
  async resumeReturn(callsignId: string, parcelId: string) {
    return (
      await axiosInstance.post<Parcel>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/resume-return`,
      )
    ).data
  },
  async retryAudit(callsignId: string, parcelId: string) {
    return (
      await axiosInstance.post<ParcelSummary>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/retry-audit`,
      )
    ).data
  },
  async link(callsignId: string, parcelId: string) {
    return (
      await axiosInstance.get<{ path: string }>(
        `${scope(callsignId)}/parcels/${encodeURIComponent(parcelId)}/receipt-link`,
      )
    ).data
  },
}
