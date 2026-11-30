import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { CardDesign, DesignInventory, Page } from './card-api'
import type { QsoFilters } from './qso-query'

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/card-builds`

export type CardBuildScope = 'SELECTED' | 'FILTERED'
export type CardBuildState = 'DRAFT' | 'RUNNING' | 'PAUSED' | 'COMPLETED'

export interface CardBuildFilters {
  from: string | null
  to: string | null
  activityId: string
  band: string
  mode: string
  call: string
  keyword?: string
  tag?: string
}

export interface CardBuildStock {
  design: Pick<
    CardDesign,
    | 'cardDesignId'
    | 'name'
    | 'designVersion'
    | 'usages'
    | 'qsoCapacity'
    | 'enabled'
    | 'deleted'
    | 'auditPending'
    | 'image'
  > & { version: number | null }
  inventory: DesignInventory
}

export interface CardBuildTask {
  id: string
  version: number
  state: CardBuildState
  reason: string | null
  scope: CardBuildScope
  cardDesignId: string
  totalQsos: number
  totalCards: number
  createdBy: string
  createdAt: string
  runner: string | null
  confirmedAt: string | null
  auditPending: boolean
  counts: Record<string, number>
  stock: CardBuildStock
  currentStock: CardBuildStock | null
  stockIssue: string | null
}

export interface CardBuildQsoHint {
  qsoId: string
  businessRevision: string
  stationCallsign: string | null
  call: string | null
  qsoDate: string | null
  timeOn: string | null
  mode: string | null
  band: string | null
  freq: string | null
}

export interface CardBuildItem {
  number: number
  state: 'READY' | 'CREATED' | 'SKIPPED'
  qsos: CardBuildQsoHint[]
  cardId: string | null
  reason: string | null
}

export interface CardBuildCreateInput {
  requestId: string
  cardDesignId: string
  scope: CardBuildScope
  qsoIds: string[]
  filters: CardBuildFilters | null
}

export interface CardBuildContinueInput {
  version: number
  designVersion: number | null
}

export const cardBuildApi = {
  async list(callsignId: string, page = 1, size = 20, order?: OrderDirection) {
    return (
      await axiosInstance.get<Page<CardBuildTask>>(scope(callsignId), {
        params: { page, size, order },
      })
    ).data
  },
  async create(callsignId: string, input: CardBuildCreateInput) {
    return (await axiosInstance.post<CardBuildTask>(scope(callsignId), input)).data
  },
  async get(callsignId: string, taskId: string) {
    return (
      await axiosInstance.get<CardBuildTask>(`${scope(callsignId)}/${encodeURIComponent(taskId)}`)
    ).data
  },
  async items(callsignId: string, taskId: string, page = 1, size = 20) {
    return (
      await axiosInstance.get<Page<CardBuildItem>>(
        `${scope(callsignId)}/${encodeURIComponent(taskId)}/items`,
        { params: { page, size } },
      )
    ).data
  },
  async confirm(callsignId: string, taskId: string, input: CardBuildContinueInput) {
    return (
      await axiosInstance.post<CardBuildTask>(
        `${scope(callsignId)}/${encodeURIComponent(taskId)}/confirm`,
        input,
      )
    ).data
  },
  async continueTask(callsignId: string, taskId: string, input: CardBuildContinueInput) {
    return (
      await axiosInstance.post<CardBuildTask>(
        `${scope(callsignId)}/${encodeURIComponent(taskId)}/continue`,
        input,
      )
    ).data
  },
}

export function cardBuildFilters(filters: QsoFilters): CardBuildFilters {
  return {
    from: filters.from || null,
    to: filters.to || null,
    activityId: filters.activityId,
    band: filters.band,
    mode: filters.mode,
    call: filters.call.trim(),
    keyword: filters.keyword.trim() || undefined,
    tag: filters.tag?.trim() || undefined,
  }
}

export function cardBuildSelection(
  scope: CardBuildScope,
  selectedIds: string[],
  filters: QsoFilters,
): Pick<CardBuildCreateInput, 'scope' | 'qsoIds' | 'filters'> {
  return {
    scope,
    qsoIds: scope === 'SELECTED' ? [...selectedIds] : [],
    filters: scope === 'FILTERED' ? cardBuildFilters(filters) : null,
  }
}

export function canOpenCardBuild(
  p03Operate: boolean,
  blocked: boolean,
  deletedRecords: boolean,
): boolean {
  return p03Operate && !blocked && !deletedRecords
}

export function hasCardBuildCallsigns(
  stationCallsign: string | null | undefined,
  call: string | null | undefined,
): boolean {
  return Boolean(stationCallsign?.trim() && call?.trim())
}
