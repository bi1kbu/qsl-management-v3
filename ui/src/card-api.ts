import { axiosInstance } from '@halo-dev/api-client'
import type { Qso, QsoInput } from './api'

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`

export interface Page<T> {
  items: T[]
  page: number
  size: number
  total: number
}

export interface CardDesign {
  cardDesignId: string
  callsignId: string
  version: number
  name: string
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  image: CardImage | null
}

export interface CardImage {
  attachmentName: string
  path: string
  url: string | null
  unavailableReason: string | null
}

export interface CardBatch {
  batchId: string
  callsignId: string
  version: number
  cardDesignId: string
  name: string
  totalQuantity: number
  initialAvailable: number
  occupied: number
  available: number
  anomaly: boolean
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
}

export type QsoSnapshot = Omit<
  Qso,
  | 'callsignId'
  | 'deleted'
  | 'version'
  | 'createdBy'
  | 'createdAt'
  | 'updatedBy'
  | 'updatedAt'
  | 'auditPending'
  | 'referencePending'
  | 'referenceWarnings'
  | 'contactProfileId'
  | 'importOrigin'
>

export type ProductionMethod = 'HANDWRITTEN' | 'EXTERNAL_PRINT'

export interface CardProduction {
  method: ProductionMethod
  actor: string
  at: string
}

export interface CardSummary {
  cardId: string
  version: number
  callsignId: string
  cardDesignId: string
  batchId: string
  designName: string
  stage: 'CREATION' | 'REWORK' | 'MADE'
  released: boolean
  deleted: boolean
  qsoCount: number
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  production: CardProduction | null
}

export type CardAction =
  | 'EDIT'
  | 'COMPLETE'
  | 'RETURN_TO_PRODUCTION'
  | 'RETURN_TO_CREATION'
  | 'RELEASE'
  | 'SOFT_DELETE'
  | 'PACK'
  | 'RESUME_RETURN'

export interface CardActions {
  cardId: string
  version: number
  allowed: CardAction[]
  blocking: string | null
  parcelId: string | null
  returnPending: boolean
}

export interface Card extends Omit<CardSummary, 'qsoCount'> {
  image: CardImage | null
  currentQsoIds: string[]
  qsoSnapshots: QsoSnapshot[]
  release: { actor: string; at: string } | null
  deletion: { actor: string; at: string } | null
}

export const cardApi = {
  async designs(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<Page<CardDesign>>(`${scope(callsignId)}/carddesigns`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async design(callsignId: string, designId: string) {
    return (
      await axiosInstance.get<CardDesign>(
        `${scope(callsignId)}/carddesigns/${encodeURIComponent(designId)}`,
      )
    ).data
  },
  async createDesign(
    callsignId: string,
    input: { requestId: string; name: string; imageAttachmentName: string | null },
  ) {
    return (await axiosInstance.post<CardDesign>(`${scope(callsignId)}/carddesigns`, input)).data
  },
  async retryDesignAudit(callsignId: string, designId: string) {
    return (
      await axiosInstance.post<CardDesign>(
        `${scope(callsignId)}/carddesigns/${encodeURIComponent(designId)}/retry-audit`,
      )
    ).data
  },
  async batches(callsignId: string, designId: string, page = 1) {
    return (
      await axiosInstance.get<Page<CardBatch>>(`${scope(callsignId)}/cardbatches`, {
        params: { page, size: 20, cardDesignId: designId },
      })
    ).data
  },
  async batch(callsignId: string, batchId: string) {
    return (
      await axiosInstance.get<CardBatch>(
        `${scope(callsignId)}/cardbatches/${encodeURIComponent(batchId)}`,
      )
    ).data
  },
  async createBatch(
    callsignId: string,
    input: {
      requestId: string
      cardDesignId: string
      name: string
      totalQuantity: number
      initialAvailable: number
    },
  ) {
    return (await axiosInstance.post<CardBatch>(`${scope(callsignId)}/cardbatches`, input)).data
  },
  async retryBatchAudit(callsignId: string, batchId: string) {
    return (
      await axiosInstance.post<CardBatch>(
        `${scope(callsignId)}/cardbatches/${encodeURIComponent(batchId)}/retry-audit`,
      )
    ).data
  },
  async cards(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<Page<CardSummary>>(`${scope(callsignId)}/cards`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async deletedCards(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<Page<CardSummary>>(`${scope(callsignId)}/cards/deleted`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async actions(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<CardActions>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/actions`,
      )
    ).data
  },
  async returnCard(
    callsignId: string,
    cardId: string,
    target: 'production' | 'creation',
    input: { requestId: string; version: number },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/return-to-${target}`,
        input,
      )
    ).data
  },
  async release(callsignId: string, cardId: string, version: number) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/release`,
        { version },
      )
    ).data
  },
  async softDelete(callsignId: string, cardId: string, version: number) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/soft-delete`,
        { version },
      )
    ).data
  },
  async pendingCards(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<Page<CardSummary>>(`${scope(callsignId)}/audit-pending`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async card(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<Card>(`${scope(callsignId)}/cards/${encodeURIComponent(cardId)}`)
    ).data
  },
  async updateCard(
    callsignId: string,
    cardId: string,
    input: QsoInput & { version: number; confirmIncomplete?: boolean },
  ) {
    return (
      await axiosInstance.put<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}`,
        input,
      )
    ).data
  },
  async completeCard(
    callsignId: string,
    cardId: string,
    input: { version: number; method: ProductionMethod },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/complete`,
        input,
      )
    ).data
  },
  async cardStatus(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<CardSummary>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/status`,
      )
    ).data
  },
  async retryCardAudit(callsignId: string, cardId: string) {
    return (
      await axiosInstance.post<CardSummary>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/retry-audit`,
      )
    ).data
  },
  async createCard(
    callsignId: string,
    input: { requestId: string; batchId: string; qsoIds: string[] },
  ) {
    return (await axiosInstance.post<Card>(`${scope(callsignId)}/cards`, input)).data
  },
}
