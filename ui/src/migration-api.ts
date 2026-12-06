import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { CardUsages } from './card-api'

export type MigrationState = 'PREVIEWING' | 'READY' | 'RUNNING' | 'PAUSED' | 'COMPLETED' | 'FAILED'
export type MigrationStage =
  | 'SOURCE'
  | 'ATTACHMENTS'
  | 'REVIEW'
  | 'PREFLIGHT'
  | 'PREPARE'
  | 'WRITE'
  | 'VERIFY'
  | 'AUDIT'
  | 'COMPLETE'

export interface MigrationJob {
  id: string
  version: number
  state: MigrationState
  stage: MigrationStage
  actor: string
  createdAt: string
  reason: string | null
  completed: number
  total: number
  callsignId: string | null
}

export interface MigrationIssue {
  kind: string
  sourceId: string | null
  sourcePosition: number | null
  path: string
  code: string
}

export interface MigrationCard {
  previewKey: string
  sourceCardId: string
  cardVersion: string
  sourceDesignId: string
}

export interface MigrationLinkChoice {
  /** Saved reviews before multiple linking used a single cardId. */
  cardId?: string | null
  cardIds?: string[] | null
}

export interface MigrationReceivedLink {
  sourceReceivedId: string
  candidates: MigrationCard[]
  nonPhysicalReferences: string[]
  /** Halo may omit a null initial choice; an explicit choice object remains a decision. */
  initialChoice?: MigrationLinkChoice | null
  pendingReason: string | null
  issues: MigrationIssue[]
}

export interface MigrationDesign {
  sourceId: string
  cardVersion: string
  sortOrder: number | null
  usages: CardUsages
  sourceBase: number | null
  occupiedCards: number | null
  reservedCards: number | null
  stock: {
    sourceBase: number | null
    occupiedCards: number
    reservedCards: number
    blankCards: number | null
    targetTotal: number | null
    availableCards: number | null
    problem: string | null
    basis: 'SOURCE_TOTAL' | 'COUNTED_BLANK_CARDS' | 'RAISED_TO_OCCUPIED' | null
  } | null
}

export interface MigrationPreview {
  browserTimeZone: string
  serverTimeZone: string
  sourceCounts: Record<string, number>
  stationProfiles: { sourceId: string; sourceCallsign: string | null }[]
  sourceQsoCallsign: string | null
  counts: {
    sourceQsoRecords: number
    sourceCardRecords: number
    physicalCards: number | null
    ignoredCardRecords: number | null
    nonPhysicalCardRecords: number | null
    classificationComplete: boolean
  }
  designRows: MigrationDesign[]
  physicalCards: MigrationCard[]
  receivedLinks: MigrationReceivedLink[]
  issues: MigrationIssue[]
}

export interface MigrationDetail {
  job: MigrationJob
  preview: MigrationPreview | null
  receivedInfo: Record<
    string,
    { number: string | null; call: string | null; receivedDate: string | null }
  >
  cardInfo: Record<string, { call: string | null; date: string | null; time: string | null }>
  draft?: MigrationDraft | null
  reviewedStock?: Record<string, NonNullable<MigrationDesign['stock']>>
}

export type MigrationReviewStep = 'SCOPE' | 'TARGET' | 'DESIGNS' | 'LINKS' | 'FINAL'

export interface MigrationDraftValues {
  callsign?: string | null
  confirmedQsoStationCallsign?: string | null
  designs?: MigrationConfirmation['designs'] | null
  receivedLinks?: Record<string, MigrationLinkChoice> | null
  confirmIgnored?: boolean
  confirmSnapshots?: boolean
}

export interface MigrationDraft {
  values: MigrationDraftValues
  confirmedSteps: MigrationReviewStep[]
  nextStep: MigrationReviewStep
}

export interface MigrationOverview {
  maintaining: boolean
  jobs: MigrationJob[]
  timeZoneIds: string[]
}

export interface MigrationConfirmation {
  version: number
  callsign: string
  confirmedQsoStationCallsign: string | null
  designs: Record<string, { usages: CardUsages; countedBlankCards: number | null; order: number }>
  receivedLinks: Record<string, MigrationLinkChoice>
  confirmSnapshots: boolean
}

export interface MigrationArchiveItem {
  ordinal: number
  kind: string
  name: string
}

export interface MigrationArchivePage {
  page: number
  total: number
  kinds: string[]
  items: MigrationArchiveItem[]
}

export interface MigrationArchivedSource extends MigrationArchiveItem {
  originalJson: string
}

const base = '/apis/console.api.qsl.halo.run/v1alpha1/v2-migration'
const path = (id: string) => `${base}/${encodeURIComponent(id)}`

export const migrationApi = {
  async list() {
    return (await axiosInstance.get<MigrationOverview>(base)).data
  },
  async preview(input: { browserTimeZone: string; serverTimeZone: string }) {
    return (await axiosInstance.post<MigrationJob>(`${base}/preview`, input)).data
  },
  async get(id: string) {
    return (await axiosInstance.get<MigrationDetail>(path(id))).data
  },
  async confirm(id: string, input: MigrationConfirmation) {
    return (await axiosInstance.post<MigrationJob>(`${path(id)}/confirm`, input)).data
  },
  async saveDraft(
    id: string,
    input: { version: number; step: MigrationReviewStep; values: MigrationDraftValues },
  ) {
    return (await axiosInstance.post<MigrationDetail>(`${path(id)}/draft`, input)).data
  },
  async continue(id: string, version: number) {
    return (await axiosInstance.post<MigrationJob>(`${path(id)}/continue`, { version })).data
  },
  async archive(id: string, page: number, kind = '', order?: OrderDirection) {
    return (
      await axiosInstance.get<MigrationArchivePage>(`${path(id)}/archive`, {
        params: { page, kind: kind || undefined, order },
      })
    ).data
  },
  async archivedSource(id: string, ordinal: number) {
    return (await axiosInstance.get<MigrationArchivedSource>(`${path(id)}/archive/${ordinal}`)).data
  },
}
