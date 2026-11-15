import { axiosInstance } from '@halo-dev/api-client'
import type { cardApi, Card, CardDesign, CardType, Page } from './card-api'
import type { EyeballFields, EyeballKind } from './eyeball-api'
import type { ReceivedType } from './received-form'

export interface ReceivedLinkView {
  viewable: boolean
  current: boolean
  cardId: string | null
  cardVersion: number | null
  type: CardType | null
  designName: string | null
  voided: boolean | null
  released: boolean | null
  deleted: boolean | null
  receivedItemId: string | null
  receivedNumber: string | null
  kind: ReceivedType | null
  call: string | null
  receivedDeleted: boolean | null
  reason: string | null
  actor: string | null
  at: string | null
  unlink: {
    requestId: string
    cardVersion: number
    reason: string
    actor: string
    at: string
  } | null
}
export interface ReceivedReplySource {
  viewable: boolean
  receivedItemId: string | null
  receivedNumber: string | null
  kind: ReceivedType | null
  call: string | null
  softDeleted: boolean | null
}
export interface ReceivedCardLinks {
  receivedItemId: string
  receivedVersion: number
  items: ReceivedLinkView[]
}
export interface CardReceivedLinks {
  cardId: string
  cardVersion: number
  items: ReceivedLinkView[]
  source: ReceivedReplySource | null
}
export interface QslReplyInput {
  card: Parameters<typeof cardApi.createCard>[1]
  receivedVersion: number
  reason: string | null
}
export interface EyeballReplyInput {
  requestId: string
  cardDesignId: string
  designVersion: number
  receivedVersion: number
  kind: EyeballKind
  fields: EyeballFields
  occasion: string | null
  reason: string | null
}
export type EyeballReplyDraft = Pick<
  EyeballReplyInput,
  'kind' | 'fields' | 'occasion' | 'reason'
> & { design: CardDesign }
export function commandMustKeepOriginal(wasUncertain: boolean, status: number | undefined) {
  return wasUncertain || status === undefined || status >= 500
}

export interface ReceivedCardDifference {
  field: string
  receivedValue: string | null
  cardValue: string | null
}
export interface ReceivedCardCandidate {
  cardId: string
  cardVersion: number
  receivedVersion: number
  type: CardType
  designName: string
  stage: string
  calls: string[]
  differences: ReceivedCardDifference[]
  reasonRequired: boolean
  managementRequired: boolean
}
export interface ReceivedLinkInput {
  requestId: string
  cardId: string
  cardVersion: number
  receivedVersion: number
  reason: string | null
}
export interface ReceivedUnlinkInput {
  requestId: string
  cardVersion: number
  reason: string
}
export interface ReceivedLinkMutation {
  cardId: string
  cardVersion: number
  receivedItemId: string
  current: boolean
  released: boolean
  deleted: boolean
  auditPending: boolean
}
const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`
const received = (callsignId: string, id: string) =>
  `${scope(callsignId)}/received-items/${encodeURIComponent(id)}`
export interface ReceivedCardCandidateFilters {
  type?: CardType
  call?: string
  cardId?: string
  keyword?: string
}

export const receivedCardApi = {
  async replyQsl(callsignId: string, id: string, input: QslReplyInput) {
    return (await axiosInstance.post<Card>(`${received(callsignId, id)}/reply-qsl`, input)).data
  },
  async replyEyeball(callsignId: string, id: string, input: EyeballReplyInput) {
    return (await axiosInstance.post<Card>(`${received(callsignId, id)}/reply-eyeball`, input)).data
  },
  async forReceived(callsignId: string, id: string) {
    return (await axiosInstance.get<ReceivedCardLinks>(`${received(callsignId, id)}/card-links`))
      .data
  },
  async forCard(callsignId: string, cardId: string) {
    return (
      await axiosInstance.get<CardReceivedLinks>(
        `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/received-links`,
      )
    ).data
  },
  async candidates(
    callsignId: string,
    id: string,
    page = 1,
    filters: ReceivedCardCandidateFilters = {},
  ) {
    return (
      await axiosInstance.get<Page<ReceivedCardCandidate>>(
        `${received(callsignId, id)}/card-candidates`,
        { params: { page, size: 20, ...filters } },
      )
    ).data
  },
  async link(callsignId: string, id: string, input: ReceivedLinkInput) {
    return (
      await axiosInstance.post<ReceivedLinkMutation>(
        `${received(callsignId, id)}/card-links`,
        input,
      )
    ).data
  },
  async unlink(callsignId: string, id: string, cardId: string, input: ReceivedUnlinkInput) {
    return (
      await axiosInstance.post<ReceivedLinkMutation>(
        `${received(callsignId, id)}/card-links/${encodeURIComponent(cardId)}/unlink`,
        input,
      )
    ).data
  },
}
