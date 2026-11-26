import { axiosInstance } from '@halo-dev/api-client'
import type { CardFilters, CardListItem, Page } from './card-api'

export interface ElectronicCardRecord {
  cardId: string
  callsignId: string
  qsoId: string
  createdBy: string
  createdAt: string
  auditPending: boolean
  identity: CardListItem['identity']
  electronic: {
    sent: boolean
    lastAttempt: 'SENDING' | 'ACCEPTED' | 'FAILED' | 'UNKNOWN' | null
    acceptedAt: string | null
    voided: boolean
    templateName: string
  }
}
export type CardRecord = CardListItem | ElectronicCardRecord
export const isElectronicCard = (card: CardRecord): card is ElectronicCardRecord =>
  'electronic' in card
export function electronicCardStatus(card: ElectronicCardRecord) {
  if (card.electronic.voided) return card.electronic.sent ? '已作废 · 原已发卡（eQSL）' : '已作废'
  if (card.electronic.sent) return '已发卡（eQSL）'
  return '已制卡待发送'
}
export function electronicAttemptStatus(card: ElectronicCardRecord) {
  const state = card.electronic.lastAttempt
  return state === 'SENDING'
    ? '正在发送'
    : state === 'FAILED'
      ? '最近一次发送失败'
      : state === 'UNKNOWN'
        ? '最近一次发送结果未知'
        : state === 'ACCEPTED'
          ? '邮件服务器已接受'
          : ''
}
const scope = (id: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(id)}`
export const cardRecordsApi = {
  async list(
    callsignId: string,
    page: number,
    filters: CardFilters,
    options: {
      deliveryForm?: 'PAPER' | 'ELECTRONIC'
      deleted?: boolean
      pending?: boolean
      unsentOnly?: boolean
    } = {},
  ) {
    return (
      await axiosInstance.get<Page<CardRecord>>(`${scope(callsignId)}/card-records`, {
        params: { ...filters, ...options, page, size: 20 },
      })
    ).data
  },
  async forQso(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.get<{ items: ElectronicCardRecord[] }>(
        `${scope(callsignId)}/qsos/${encodeURIComponent(qsoId)}/electronic-cards`,
      )
    ).data
  },
}
