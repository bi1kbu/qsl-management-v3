import { axiosInstance } from '@halo-dev/api-client'
import type { EyeballActivitySnapshot, EyeballFields, EyeballKind } from './eyeball-api'
import type { api, CallsignInstance, Qso, QsoInput } from './api'
import type { OrderDirection } from './table-order'

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`

export interface Page<T> {
  items: T[]
  page: number
  size: number
  total: number
}

export type CardType = 'QSL' | 'EYEBALL_ONLINE' | 'EYEBALL_OFFLINE'

export interface CardFilters {
  idOrder?: OrderDirection
  keyword?: string
  type?: CardType
  eyeballOnly?: boolean
  exchangeId?: string
  cardDesignId?: string
  stage?: 'CREATION' | 'MADE'
  released?: boolean
  delivery?:
    | 'UNPACKED'
    | 'AWAITING_DISPATCH'
    | 'DISPATCHED'
    | 'RECEIVED'
    | 'OPERATION_PENDING'
    | 'WAITING_RESEND'
    | 'VOIDED'
    | 'OFFLINE_PENDING'
    | 'OFFLINE_UNKNOWN'
    | 'HANDED_OVER'
}

export interface CardListItem extends CardSummary {
  delivery: NonNullable<CardFilters['delivery']>
  identity: {
    calls: string[]
    stationCallsigns: string[]
    activities: { activityId: string; activityName: string | null }[]
    occasion: string | null
    qso: {
      qsoDate: string | null
      timeOn: string | null
      band: string | null
      mode: string | null
    } | null
    qsoDateRange: { firstDate: string | null; lastDate: string | null; datedCount: number } | null
    exchange: { exchangeDate: string | null; exchangeTime: string | null } | null
  }
}

export interface DesignInventory {
  cardDesignId: string
  totalQuantity: number
  occupied: number
  qslOccupied: number
  onlineEyeballOccupied: number
  offlineEyeballOccupied: number
  reserved: number
  available: number
  creatable: number
  anomaly: boolean
}

export interface CardUsages {
  qsl: boolean
  eyeballOnline: boolean
  eyeballOffline: boolean
}

export type CardSide = 'FRONT' | 'BACK'

export interface CardDesignInput {
  name: string
  qsoCapacity: number
  totalQuantity: number
  usages: CardUsages
  designVersion: string | null
  enabled: boolean
  frontImageAttachmentName: string | null
  backImageAttachmentName: string | null
  displaySide: CardSide
  printSide: CardSide
}

export interface CardDesign {
  cardDesignId: string
  callsignId: string
  version: number
  name: string
  qsoCapacity: number
  totalQuantity: number
  usages: CardUsages
  designVersion: string | null
  enabled: boolean
  deleted: boolean
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
  auditPending: boolean
  designLayoutKey: string
  frontImage: CardImage | null
  backImage: CardImage | null
  displaySide: CardSide
  printSide: CardSide
  printImage: CardImage | null
  image: CardImage | null
}

export interface CardImage {
  attachmentName: string
  path: string
  url: string | null
  unavailableReason: string | null
}

export interface CardDesignOrder {
  version: number
  items: { cardDesignId: string; name: string; enabled: boolean }[]
  auditPending: boolean
}

export type QsoSnapshot = Omit<
  Qso,
  | 'callsignId'
  | 'deleted'
  | 'cardSuppressed'
  | 'cardSuppressionPending'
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
  method: ProductionMethod | null
  actor: string | null
  at: string | null
}

export interface CardPostalDelivery {
  dispatchedAt: string | null
  receipt: { actor: string | null; at: string | null } | null
  recalls: {
    requestId: string
    actor: string
    at: string
    note: string | null
    cancellation: { reason: string; actor: string; at: string } | null
  }[]
}

export interface CardSummary {
  postalDelivery?: CardPostalDelivery | null
  handover?: CardHandover | null
  type?: CardType
  cardId: string
  version: number
  callsignId: string
  cardDesignId: string
  designName: string
  stage: 'CREATION' | 'MADE'
  voiding: { version: number; reason: string; actor: string; at: string } | null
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
  | 'EDIT_NOTE'
  | 'COMPLETE'
  | 'VOID'
  | 'REMOVE_FROM_PARCEL'
  | 'RECALL_CARD'
  | 'RELEASE'
  | 'SOFT_DELETE'
  | 'PACK'
  | 'MARK_HANDOVER_UNKNOWN'
  | 'VERIFY_NOT_HANDED_OVER'
  | 'CONFIRM_HANDOVER'
  | 'CONFIRM_POSTAL_RECEIPT'
  | 'RECALL_POSTAL_DELIVERY'
  | 'CANCEL_POSTAL_RECALL'

export interface CardActions {
  cardId: string
  version: number
  allowed: CardAction[]
  blocking: string | null
  parcelId: string | null
  operationPending: boolean
}

export interface CardNote {
  cardId: string
  version: number
  text: string | null
  updatedBy: string | null
  updatedAt: string | null
  auditPending: boolean
}

export type HandoverStatus = 'NOT_HANDED_OVER' | 'HANDED_OVER' | 'UNKNOWN'
export interface CardHandover {
  status: HandoverStatus
  date: string | null
  time: string | null
  actor: string
  at: string
}
export interface CardPreissue {
  requestId: string
  digest: string
  quantity: number
  index: number
  issue: { requestId: string; digest: string; actor: string; at: string } | null
}

export interface Card extends Omit<CardSummary, 'qsoCount'> {
  preissue?: CardPreissue | null
  image: CardImage | null
  eyeball?: {
    exchangeId: string | null
    fields: EyeballFields
    kind: EyeballKind
    occasion: string | null
    activity?: EyeballActivitySnapshot | null
  } | null
  currentExchangeId?: string | null
  currentQsoIds: string[]
  qsoSnapshots: QsoSnapshot[]
  release: { actor: string; at: string } | null
  deletion: { actor: string; at: string } | null
}

export const cardApi = {
  async instances() {
    return (
      await axiosInstance.get<Awaited<ReturnType<typeof api.instances>>>(
        '/apis/console.api.qsl.halo.run/v1alpha1/card-instances',
      )
    ).data
  },
  async context(callsignId: string) {
    return (
      await axiosInstance.get<CallsignInstance>(
        `/apis/console.api.qsl.halo.run/v1alpha1/card-instances/${encodeURIComponent(callsignId)}`,
      )
    ).data
  },
  async stockSummary(callsignId: string, cardDesignIds: string[]) {
    const params = new URLSearchParams()
    cardDesignIds.forEach((id) => params.append('cardDesignId', id))
    return (
      await axiosInstance.get<{ items: DesignInventory[] }>(
        `${scope(callsignId)}/stock-summary?${params.toString()}`,
      )
    ).data
  },
  async designInventory(callsignId: string, cardDesignId: string): Promise<DesignInventory> {
    const result = await cardApi.stockSummary(callsignId, [cardDesignId])
    const inventory = result.items.find((item) => item.cardDesignId === cardDesignId)
    if (!inventory) throw new Error('卡款库存结果缺失，请重新读取后核对。')
    return inventory
  },
  async designOrder(callsignId: string) {
    return (await axiosInstance.get<CardDesignOrder>(`${scope(callsignId)}/carddesign-order`)).data
  },
  async updateDesignOrder(callsignId: string, input: { version: number; designIds: string[] }) {
    return (
      await axiosInstance.put<CardDesignOrder>(`${scope(callsignId)}/carddesign-order`, input)
    ).data
  },
  async retryDesignOrderAudit(callsignId: string) {
    return (
      await axiosInstance.post<CardDesignOrder>(`${scope(callsignId)}/carddesign-order/retry-audit`)
    ).data
  },
  async designs(
    callsignId: string,
    page = 1,
    options: { deleted?: boolean; selectable?: boolean; usage?: CardType } = {},
  ) {
    return (
      await axiosInstance.get<Page<CardDesign>>(`${scope(callsignId)}/carddesigns`, {
        params: { page, size: 20, ...options },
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
  async createDesign(callsignId: string, input: CardDesignInput & { requestId: string }) {
    return (await axiosInstance.post<CardDesign>(`${scope(callsignId)}/carddesigns`, input)).data
  },
  async updateDesign(
    callsignId: string,
    designId: string,
    input: CardDesignInput & { version: number },
  ) {
    return (
      await axiosInstance.put<CardDesign>(
        `${scope(callsignId)}/carddesigns/${encodeURIComponent(designId)}`,
        input,
      )
    ).data
  },
  async softDeleteDesign(callsignId: string, designId: string, version: number) {
    return (
      await axiosInstance.post<CardDesign>(
        `${scope(callsignId)}/carddesigns/${encodeURIComponent(designId)}/soft-delete`,
        { version },
      )
    ).data
  },
  async retryDesignAudit(callsignId: string, designId: string) {
    return (
      await axiosInstance.post<CardDesign>(
        `${scope(callsignId)}/carddesigns/${encodeURIComponent(designId)}/retry-audit`,
      )
    ).data
  },
  async cards(callsignId: string, page = 1, filters: CardFilters = {}) {
    return (
      await axiosInstance.get<Page<CardListItem>>(`${scope(callsignId)}/cards`, {
        params: { ...filters, page, size: 20 },
      })
    ).data
  },
  async deletedCards(callsignId: string, page = 1, filters: CardFilters = {}) {
    return (
      await axiosInstance.get<Page<CardListItem>>(`${scope(callsignId)}/cards/deleted`, {
        params: { ...filters, page, size: 20 },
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
  async note(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<CardNote>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/note`,
      )
    ).data
  },
  async updateNote(
    callsignId: string,
    cardId: string,
    input: { version: number; text: string | null },
  ) {
    return (
      await axiosInstance.put<CardNote>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/note`,
        input,
      )
    ).data
  },
  async confirmPostalReceipt(
    callsignId: string,
    cardId: string,
    input: { requestId: string; version: number },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/postal-receipt`,
        input,
      )
    ).data
  },
  async recallPostalDelivery(
    callsignId: string,
    cardId: string,
    input: { requestId: string; version: number; note: string | null },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/postal-recall`,
        input,
      )
    ).data
  },
  async cancelPostalRecall(
    callsignId: string,
    cardId: string,
    input: { requestId: string; version: number; recallId: string; reason: string },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/cancel-postal-recall`,
        input,
      )
    ).data
  },
  async voidCard(callsignId: string, cardId: string, input: { version: number; reason: string }) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/void`,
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
  async pendingCards(callsignId: string, page = 1, filters: CardFilters = {}) {
    return (
      await axiosInstance.get<Page<CardListItem>>(`${scope(callsignId)}/audit-pending`, {
        params: { ...filters, page, size: 20 },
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
  async updateCardQso(
    callsignId: string,
    cardId: string,
    qsoId: string,
    input: QsoInput & { version: number; confirmIncomplete?: boolean },
  ) {
    return (
      await axiosInstance.put<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/qsos/${encodeURIComponent(qsoId)}`,
        input,
      )
    ).data
  },
  async handover(
    callsignId: string,
    cardId: string,
    input: { version: number; status: HandoverStatus; date: string | null; time: string | null },
  ) {
    return (
      await axiosInstance.post<Card>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/handover`,
        input,
      )
    ).data
  },
  async completeCard(
    callsignId: string,
    cardId: string,
    input: { version: number; method: ProductionMethod; notificationEmail?: string | null },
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
    input: {
      requestId: string
      cardDesignId: string
      qsoIds: string[]
      qsoVersions?: Record<string, number>
      designVersion?: number
    },
  ) {
    return (await axiosInstance.post<Card>(`${scope(callsignId)}/cards`, input)).data
  },
}
