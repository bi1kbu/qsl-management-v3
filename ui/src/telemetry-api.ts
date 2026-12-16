import { axiosInstance } from '@halo-dev/api-client'

const base = '/apis/console.api.qsl.halo.run/v1alpha1/telemetry'

export interface TelemetryCounts {
  qsoTotal: number
  qsoDeleted: number
  paperTotal: number
  paperDeleted: number
  paperVoided: number
  eqslTotal: number
  eqslVoided: number
}

export interface TelemetryPreview {
  requestBody: string
  pluginVersion: string
  siteUrl: string
  startedAt: string
  completedAt: string
  counts: TelemetryCounts
}

export type TelemetryOutcome =
  | 'NOT_ATTEMPTED'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'UNKNOWN'
  | 'PAUSED'
  | 'CANCELLED'

export interface TelemetrySettings {
  consentProtocolVersion: number | null
  version: number
  receiverUrl: string | null
  receiverConfigured: boolean
  siteUrl: string | null
  currentSiteUrl: string
  siteId: string | null
  enabled: boolean
  included: boolean
  revision: number
  participationPending: boolean
  urlChanged: boolean
  auditPending: boolean
  pendingReportId: string | null
  pendingReportNextRetryAt: string | null
  pendingReportAttemptCount: number
  scheduleTimeZone: string
  nextScheduledAt: string | null
  lastScheduledDate: string | null
  lastResult: {
    operation: string
    outcome: TelemetryOutcome
    at: string | null
    message: string
    reportId: string | null
  }
  remoteState: 'UNKNOWN' | 'ENABLED' | 'STOPPED' | 'EXCLUDED'
}

export interface TelemetryParticipation {
  consentProtocolVersion?: 2
  version: number
  enabled: boolean
  included: boolean
  confirmSiteUrl?: string
}

export interface TelemetryReportLog {
  reportId: string
  siteId: string
  receiverUrl: string
  siteUrl: string
  report: {
    protocolVersion: number
    pluginVersion: string
    reportId: string
    revision: number
    startedAt: string
    completedAt: string
    counts: TelemetryCounts
  }
  trigger: 'AUTOMATIC' | 'STARTUP'
  createdAt: string
  outcome: 'UNKNOWN' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  finishedAt: string | null
  message: string
  attemptCount: number
  lastAttemptAt: string | null
  nextRetryAt: string | null
}

export interface TelemetryReportDetail extends TelemetryReportLog {
  requestBody: string
}

export interface TelemetryLogPage {
  items: TelemetryReportLog[]
  page: number
  size: number
  total: number
  hasNext: boolean
  hasPrevious: boolean
}

export const telemetryTriggerLabels: Record<TelemetryReportLog['trigger'], string> = {
  AUTOMATIC: '每日上报',
  STARTUP: '启动上报',
}

export const telemetryOutcomeLabels: Record<TelemetryOutcome, string> = {
  NOT_ATTEMPTED: '尚未执行',
  SUCCEEDED: '已完成',
  FAILED: '执行失败',
  UNKNOWN: '结果尚未确认',
  PAUSED: '已暂停',
  CANCELLED: '已停止重试',
}

export const telemetryApi = {
  async get() {
    return (await axiosInstance.get<TelemetrySettings>(base)).data
  },
  async preview() {
    return (await axiosInstance.post<TelemetryPreview>(`${base}/preview`)).data
  },
  async participation(input: TelemetryParticipation) {
    return (await axiosInstance.post<TelemetrySettings>(`${base}/participation`, input)).data
  },
  async retry(version: number) {
    return (await axiosInstance.post<TelemetrySettings>(`${base}/retry`, { version })).data
  },
  async retryAudit(version: number) {
    return (await axiosInstance.post<TelemetrySettings>(`${base}/audit-retry`, { version })).data
  },
  async logs(page: number, size = 20) {
    return (await axiosInstance.get<TelemetryLogPage>(`${base}/logs`, { params: { page, size } }))
      .data
  },
  async log(reportId: string) {
    return (
      await axiosInstance.get<TelemetryReportDetail>(`${base}/logs/${encodeURIComponent(reportId)}`)
    ).data
  },
}
