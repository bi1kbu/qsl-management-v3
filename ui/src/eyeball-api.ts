import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { Card, Page } from './card-api'

export type EyeballKind = 'ONLINE' | 'OFFLINE'
export type GivingFact = 'GIVEN' | 'NOT_GIVEN' | 'UNKNOWN'
export interface OfflineExchange {
  occasion: string
  ownGiving: GivingFact
  partnerGiving: GivingFact
  note: string | null
}
export interface EyeballCardSummary {
  exchangeId: string
  voided: number
  unreleased: number
  notHandedOver: number
  handedOver: number
  unknown: number
  released: number
}
export interface EyeballFields {
  stationCallsign: string | null
  call: string | null
  exchangeDate: string | null
  exchangeTime: string | null
  location: string | null
  message: string | null
}
export interface EyeballSummary extends Pick<
  EyeballFields,
  'stationCallsign' | 'call' | 'exchangeDate' | 'exchangeTime'
> {
  kind: EyeballKind
  occasion: string | null
  ownGiving: GivingFact | null
  partnerGiving: GivingFact | null
  id: string
  callsignId: string
  version: number
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}
export interface EyeballExchange extends Omit<
  EyeballSummary,
  keyof EyeballFields | 'occasion' | 'ownGiving' | 'partnerGiving'
> {
  source: string | null
  offline: OfflineExchange | null
  fields: EyeballFields
}
const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`
const item = (callsignId: string, id: string) =>
  `${scope(callsignId)}/eyeball-exchanges/${encodeURIComponent(id)}`
export const eyeballApi = {
  async list(callsignId: string, page = 1, kind?: EyeballKind, idOrder?: OrderDirection) {
    return (
      await axiosInstance.get<Page<EyeballSummary>>(`${scope(callsignId)}/eyeball-exchanges`, {
        params: { page, size: 20, ...(kind ? { kind } : {}), idOrder },
      })
    ).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<EyeballExchange>(item(callsignId, id))).data
  },
  async status(callsignId: string, id: string) {
    return (await axiosInstance.get<EyeballSummary>(`${item(callsignId, id)}/status`)).data
  },
  async create(
    callsignId: string,
    input: {
      requestId: string
      source: string
      fields: EyeballFields
      kind: EyeballKind
      offline: OfflineExchange | null
    },
  ) {
    return (
      await axiosInstance.post<EyeballExchange>(`${scope(callsignId)}/eyeball-exchanges`, input)
    ).data
  },
  async update(
    callsignId: string,
    id: string,
    input: {
      version: number
      source: string
      fields: EyeballFields
      offline: OfflineExchange | null
    },
  ) {
    return (await axiosInstance.put<EyeballExchange>(item(callsignId, id), input)).data
  },
  async retryAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<EyeballSummary>(`${item(callsignId, id)}/retry-audit`)).data
  },
  async createCard(
    callsignId: string,
    input: {
      requestId: string
      cardDesignId: string
      exchangeId: string
      exchangeVersion: number
      designVersion: number
    },
  ) {
    return (await axiosInstance.post<Card>(`${scope(callsignId)}/eyeball-cards`, input)).data
  },
  async cardSummary(callsignId: string, exchangeId: string) {
    return (
      await axiosInstance.get<EyeballCardSummary>(`${scope(callsignId)}/cards/eyeball-summary`, {
        params: { exchangeId },
      })
    ).data
  },
  async updateCard(
    callsignId: string,
    id: string,
    input: { version: number; fields: EyeballFields; occasion: string | null },
  ) {
    return (
      await axiosInstance.put<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(id)}/eyeball`,
        input,
      )
    ).data
  },
}
