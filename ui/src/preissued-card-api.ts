import { axiosInstance } from '@halo-dev/api-client'
import type { Card, CardPreissue, Page, ProductionMethod } from './card-api'
import type { EyeballActivitySnapshot } from './eyeball-api'

export interface PreissuedCard extends Card {
  preissue: CardPreissue | null
}

export interface PreissueInput {
  requestId: string
  cardDesignId: string
  designVersion: number
  quantity: number
}

export interface PreissueResult {
  items: PreissuedCard[]
  quantity: number
  complete: boolean
  failure: { cardId: string; index: number; status: number; message: string } | null
}

export interface PreissueInspection {
  quantity: number
  complete: boolean
  items: {
    cardId: string
    index: number
    exists: boolean
    stage: 'CREATION' | 'MADE' | null
    released: boolean
    deleted: boolean
    issued: boolean
    auditPending: boolean
  }[]
}

export interface IssuePreissuedInput {
  requestId: string
  version: number
  call: string
  activityId: string | null
  date: string | null
  time: string | null
  location: string | null
  myCity: string | null
  myCityIntl: string | null
  message: string | null
  method: ProductionMethod
}

export interface PreissueActivityMatch {
  date: string
  activity: EyeballActivitySnapshot | null
  candidates: EyeballActivitySnapshot[]
}

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/preissued-cards`
const item = (callsignId: string, cardId: string) =>
  `${scope(callsignId)}/${encodeURIComponent(cardId)}`

export const preissuedCardApi = {
  async list(callsignId: string, page = 1) {
    return (
      await axiosInstance.get<Page<PreissuedCard>>(scope(callsignId), {
        params: { page, size: 20 },
      })
    ).data
  },
  async get(callsignId: string, cardId: string) {
    return (await axiosInstance.get<PreissuedCard>(item(callsignId, cardId))).data
  },
  async create(callsignId: string, input: PreissueInput) {
    return (await axiosInstance.post<PreissueResult>(scope(callsignId), input)).data
  },
  async inspectBatch(callsignId: string, input: PreissueInput) {
    return (
      await axiosInstance.post<PreissueInspection>(`${scope(callsignId)}/inspect-batch`, input)
    ).data
  },
  async issue(callsignId: string, cardId: string, input: IssuePreissuedInput) {
    return (await axiosInstance.post<PreissuedCard>(`${item(callsignId, cardId)}/issue`, input))
      .data
  },
  async activityMatch(callsignId: string, date: string | null) {
    return (
      await axiosInstance.get<PreissueActivityMatch>(`${scope(callsignId)}/activity-match`, {
        params: { date: date || undefined },
      })
    ).data
  },
}

/** Only the assigned card identifier is encoded; a scan never grants access. */
export function scannedPreissuedCardId(raw: string): string {
  const value = raw.trim()
  if (!/^eye-blank-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)) {
    throw new Error('请扫描预制卡的卡号二维码，或填写完整预制卡号。')
  }
  return value
}

export function preissuedCardNumbers(cards: Pick<Card, 'cardId'>[]): string {
  return cards.map((card) => scannedPreissuedCardId(card.cardId)).join('\n') + '\n'
}
