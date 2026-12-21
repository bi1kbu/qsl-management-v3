import { axiosInstance } from '@halo-dev/api-client'
import type { Qso } from './api'

const base = '/apis/console.api.qsl.halo.run/v1alpha1'

export type ImportFormat = 'ADI' | 'ADI_UTF8' | 'ADX' | 'CABRILLO_RST' | 'CABRILLO_GRID'

export interface AdifField {
  name: string
  value: string
  type: string | null
  attributes: Record<string, string>
}

export interface AdifDefinition {
  fieldId: string
  name: string
  type: string
  enumeration: string | null
  range: string | null
  attributes: Record<string, string>
  sourceField: AdifField
}

export interface AdifIssue {
  code: string
  message: string
  fieldName: string | null
  offset: number | null
}

export interface QsoImportOrigin {
  batchId: string
  recordNumber: number
  fileSha256: string
  filename: string
  sourceSoftware: string | null
  fields: AdifField[]
  definitions: AdifDefinition[]
}

export interface SourceIdentity {
  library: string
  field: string
  recordId: string
}

export interface RetainedValue {
  field: AdifField
  definition: AdifDefinition | null
  effectiveType: string | null
}

export interface RetainedDifference {
  name: string
  before: RetainedValue | null
  incoming: RetainedValue
  kind: 'ADD' | 'CONFLICT'
}

export interface FieldDifference {
  field: string
  before: string | null
  incoming: string | null
  kind: 'FILL' | 'CONFLICT'
}

export interface ImportReview {
  number: number
  version: number
  state: string
  error: string | null
  decisionPending: boolean
  sourceIdentity: SourceIdentity | null
  bound: boolean
  deletedTarget: boolean
  deletedQso: Qso | null
  preview: {
    qso: Qso
    fields: FieldDifference[]
    retained: RetainedDifference[]
    sameSourceVersion: boolean
    validationError: string | null
  } | null
  candidates: { items: Qso[]; page: number; size: number; total: number }
}

export interface QsoSources {
  origins: QsoImportOrigin[]
  identities: SourceIdentity[]
  retainedValues: RetainedValue[]
}

export type ImportReviewAction = 'MERGE' | 'NEW' | 'SKIP'
export type ImportConflictChoice = 'EXISTING' | 'INCOMING'

export interface ImportedQsoFacts {
  qsoDate: string | null
  timeOn: string | null
  stationCallsign: string | null
  call: string | null
  mode: string | null
  band: string | null
  freq: string | null
  myCity: string | null
  myGridsquare: string | null
  qth: string | null
  address: string | null
  gridsquare: string | null
  [key: string]: string | null | Record<string, unknown>
}

export interface ImportMapping {
  fields: ImportedQsoFacts | null
  issues: AdifIssue[]
  missing: string[]
  sourceFields: AdifField[]
  definitions: AdifDefinition[]
  valid?: boolean
}

export interface ImportBatch {
  id: string
  version: number
  callsignId: string
  filename: string
  sha256: string
  attachmentName?: string | null
  format: ImportFormat | 'STRUCTURED' | null
  sourceMetadata?: AdifField[] | null
  state: string
  reason: string | null
  activityId: string | null
  sourceLabel: string | null
  sourceLibrary: string | null
  sourceIdField: string | null
  createdBy: string
  createdAt: string
  runner: string | null
  confirmedAt: string | null
  total: number
  prepared: boolean
  auditPending: boolean
  counts: Record<string, number>
}

export interface ImportBatches {
  items: ImportBatch[]
  page: number
  size: number
  total: number
}

export interface ImportPreviewRow {
  number: number
  mapping: ImportMapping
  cannotCheckDuplicates: boolean
}

export interface ImportPreview {
  items: ImportPreviewRow[]
  page: number
  size: number
  total: number
  issues: AdifIssue[]
  headerFields: AdifField[]
  definitions: AdifDefinition[]
  invalid: number
  missingIdentity: number
  sourceFieldNames: string[]
}

export interface ImportEntry {
  number: number
  state: string
  qsoId: string | null
  error: string | null
  attemptedAt: string | null
  mapping: ImportMapping
  version: number
  decisionPending: boolean
  sourceIdentity: SourceIdentity | null
}

export interface ImportEntries {
  items: ImportEntry[]
  page: number
  size: number
  total: number
}

export interface ImportOriginalInfo {
  attachmentName: string
  attachmentExists: boolean
  fileExists: boolean
  fileSize: number | null
  permalink: string | null
}

export const importApi = {
  async list(callsignId: string, page = 1, size = 20) {
    return (
      await axiosInstance.get<ImportBatches>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports`,
        {
          params: { page, size },
        },
      )
    ).data
  },
  async upload(callsignId: string, file: File, format: ImportFormat) {
    const body = new FormData()
    body.append('file', file)
    body.append('format', format)
    return (
      await axiosInstance.post<ImportBatch>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports`,
        body,
      )
    ).data
  },
  async get(callsignId: string, batchId: string) {
    return (
      await axiosInstance.get<ImportBatch>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}`,
      )
    ).data
  },
  async preview(callsignId: string, batchId: string, format: ImportFormat, page = 1, size = 20) {
    return (
      await axiosInstance.get<ImportPreview>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/preview`,
        { params: { format, page, size } },
      )
    ).data
  },
  async entries(callsignId: string, batchId: string, page = 1, size = 20) {
    return (
      await axiosInstance.get<ImportEntries>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/entries`,
        { params: { page, size } },
      )
    ).data
  },
  async original(callsignId: string, batchId: string) {
    return (
      await axiosInstance.get<ImportOriginalInfo>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/original`,
      )
    ).data
  },
  async confirm(
    callsignId: string,
    batchId: string,
    input: {
      version: number
      format: ImportFormat
      activityId: string | null
      sourceLabel: string
      acknowledgeMissingIdentity: boolean
      sourceLibrary: string | null
      sourceIdField: string | null
    },
  ) {
    return (
      await axiosInstance.post<ImportBatch>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/confirm`,
        input,
      )
    ).data
  },
  async continue(callsignId: string, batchId: string, version: number) {
    return (
      await axiosInstance.post<ImportBatch>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/continue`,
        { version },
      )
    ).data
  },
  async review(
    callsignId: string,
    batchId: string,
    number: number,
    targetId?: string,
    page = 1,
    size = 20,
  ) {
    return (
      await axiosInstance.get<ImportReview>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/entries/${number}/review`,
        { params: { targetId: targetId || undefined, page, size } },
      )
    ).data
  },
  async resolve(
    callsignId: string,
    batchId: string,
    number: number,
    input: {
      version: number
      action: ImportReviewAction
      targetId: string | null
      targetVersion: number | null
      fieldChoices: Record<string, ImportConflictChoice>
      retainedChoices: Record<string, ImportConflictChoice>
      confirmFrequencyConflict: boolean
    },
  ) {
    return (
      await axiosInstance.post<ImportEntry>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/entries/${number}/resolve`,
        input,
      )
    ).data
  },
  async continueEntry(callsignId: string, batchId: string, number: number, version: number) {
    return (
      await axiosInstance.post<ImportEntry>(
        `${base}/instances/${encodeURIComponent(callsignId)}/imports/${encodeURIComponent(batchId)}/entries/${number}/continue`,
        { version },
      )
    ).data
  },
  async sources(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.get<QsoSources>(
        `${base}/instances/${encodeURIComponent(callsignId)}/qsos/${encodeURIComponent(qsoId)}/sources`,
      )
    ).data
  },
}
