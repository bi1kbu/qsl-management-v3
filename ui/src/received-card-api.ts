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
  pendingMove: { requestId: string } | null
}
export interface CardReceivedLinks {
  cardId: string
  cardVersion: number
  items: ReceivedLinkView[]
  source: ReceivedReplySource | null
  matchPending: boolean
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
export interface ReceivedMoveInput {
  requestId: string
  sourceCardVersion: number
  targetCardId: string
  targetCardVersion: number
  receivedVersion: number
  reason: string
}
export interface ReceivedMoveResult {
  requestId: string
  sourceCardId: string
  targetCardId: string
  completedAt: string
}
export interface ReceivedMatching {
  status: 'PENDING' | 'LINKED' | 'UNMATCHED' | 'CANDIDATES' | 'MANUAL' | 'UNAVAILABLE'
  receivedVersion: number
  candidates: ReceivedCardCandidate[]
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
  async matching(callsignId: string, id: string) {
    return (await axiosInstance.get<ReceivedMatching>(`${received(callsignId, id)}/matching`)).data
  },
  async rematch(callsignId: string, id: string, receivedVersion: number) {
    return (
      await axiosInstance.post<ReceivedMatching>(`${received(callsignId, id)}/matching`, {
        receivedVersion,
      })
    ).data
  },
  async resumeCardMatching(callsignId: string, cardId: string) {
    await axiosInstance.post(
      `${scope(callsignId)}/cards/${encodeURIComponent(cardId)}/received-matching`,
    )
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
  async move(callsignId: string, id: string, sourceCardId: string, input: ReceivedMoveInput) {
    return (
      await axiosInstance.post<ReceivedMoveResult>(
        `${received(callsignId, id)}/card-links/${encodeURIComponent(sourceCardId)}/move`,
        input,
      )
    ).data
  },
  async resumeMove(callsignId: string, id: string, requestId: string) {
    return (
      await axiosInstance.post<ReceivedMoveResult>(
        `${received(callsignId, id)}/card-links/resume-move`,
        {
          requestId,
        },
      )
    ).data
  },
}
