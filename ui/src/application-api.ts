import type { OrderDirection } from './table-order'
import { axiosInstance } from '@halo-dev/api-client'
import type { CardDesign, Page } from './card-api'
import type { CardBuildQsoHint } from './card-build-api'

const scope = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}/applications`
const path = (callsignId: string, applicationId: string) =>
  `${scope(callsignId)}/${encodeURIComponent(applicationId)}`

export type ApplicationKind = 'QSL' | 'EYEBALL'
export type ApplicationState =
  | 'PENDING'
  | 'WAITING_CORRECTION'
  | 'APPROVED'
  | 'REJECTED'
  | 'COMPLETED'
export type ApplicationRoute = 'DIRECT' | 'BUREAU' | 'PROPOSED_BUREAU'
export const applicationKinds: Record<ApplicationKind, string> = {
  QSL: 'QSL 卡申请',
  EYEBALL: '眼球卡申请',
}
export const applicationStates: Record<ApplicationState, string> = {
  PENDING: '待审核',
  WAITING_CORRECTION: '待补正',
  APPROVED: '审核通过',
  REJECTED: '已拒绝',
  COMPLETED: '已办理完成',
}
export const applicationRoutes: Record<ApplicationRoute, string> = {
  DIRECT: '个人直邮',
  BUREAU: '正式卡片局中转',
  PROPOSED_BUREAU: '提报新卡片局',
}

export interface ApplicationContact {
  recipient: string | null
  addressLine1: string | null
  addressLine2: string | null
  country: string | null
  postalCode: string | null
  phone: string | null
}
export interface ApplicationBureau {
  name: string
  country: string
  recipient: string
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  phone: string | null
  email: string | null
  instructions: string | null
}
export interface ApplicationDelivery {
  route: ApplicationRoute
  contact: ApplicationContact | null
  bureauId: string | null
  proposedBureau: ApplicationBureau | null
}
export interface ApplicationSummary {
  id: string
  callsignId: string
  version: number
  kind: ApplicationKind
  stationCallsign: string
  call: string
  submittedAt: string | null
  state: ApplicationState
  route: ApplicationRoute
  selectionCount: number
  preparationPending: boolean
  auditPending: boolean
}
export interface ApplicationSelection {
  qsoId: string | null
  qsoRevision: string | null
  qso: {
    stationCallsign: string
    call: string
    qsoDate: string | null
    timeOn: string | null
    mode: string | null
    band: string | null
    freq: string | null
    qth: string | null
  } | null
  designId: string
  designName: string
  designVersion: string | null
}
export interface ApplicationDecision {
  result: 'APPROVED' | 'REJECTED'
  actor: string | null
  at: string | null
  reason: string | null
}
// This system actor's APPROVED decision is the server's automatic-approval contract.
export function applicationDecisionActor(
  decision: Pick<ApplicationDecision, 'result' | 'actor'>,
): string {
  if (decision.actor === 'system:qsl-applications') {
    return decision.result === 'APPROVED' ? '系统自动批准' : '系统自动处理'
  }
  return decision.actor || '未记录'
}

export interface ApplicationCorrection {
  id: string
  requestedBy: string
  requestedAt: string
  deadline: string
  instructions: string
  submittedBy: string | null
  submittedAt: string | null
  delivery: ApplicationDelivery | null
  explanation: string | null
}
export type ApplicationNotificationState =
  | 'WAITING_BUSINESS'
  | 'NOT_STARTED'
  | 'STARTED'
  | 'SUBMITTED_TO_HALO'
  | 'FAILED'
  | 'SKIPPED'
export type ApplicationSubscriptionState = 'NOT_STARTED' | 'STARTED' | 'SUBSCRIBED' | 'FAILED'
export type ApplicationNotificationStatus =
  | 'ACCEPTED'
  | 'APPROVED'
  | 'REJECTED'
  | 'CORRECTION_REQUIRED'
  | 'CORRECTION_EXPIRED'
export const notificationStates: Record<ApplicationNotificationState, string> = {
  WAITING_BUSINESS: '未提交',
  NOT_STARTED: '未提交',
  STARTED: '结果未知',
  SUBMITTED_TO_HALO: '已提交 Halo',
  FAILED: '提交失败',
  SKIPPED: '未提交',
}
export const subscriptionStates: Record<ApplicationSubscriptionState, string> = {
  NOT_STARTED: '未订阅',
  STARTED: '结果未知',
  SUBSCRIBED: '订阅完成',
  FAILED: '订阅失败',
}
export const notificationStatuses: Record<ApplicationNotificationStatus, string> = {
  ACCEPTED: '已受理',
  APPROVED: '审核通过',
  REJECTED: '审核拒绝',
  CORRECTION_REQUIRED: '需要补正',
  CORRECTION_EXPIRED: '补正超期拒绝',
}
export interface ApplicationSubscription {
  state: ApplicationSubscriptionState
  startedAt: string | null
  finishedAt: string | null
  failure: string | null
}
export interface ApplicationNotification {
  status: ApplicationNotificationStatus
  occurredAt: string
  state: ApplicationNotificationState
  startedAt: string | null
  finishedAt: string | null
  failure: string | null
}
export interface ApplicationStationNotification {
  recipientEmail: string | null
  approvedAt: string
  state: 'NOT_STARTED' | 'UNKNOWN' | 'SUBMITTED_TO_HALO' | 'FAILED' | 'SKIPPED'
  startedAt: string | null
  finishedAt: string | null
  failure: string | null
}
export const stationNotificationStates: Record<ApplicationStationNotification['state'], string> = {
  NOT_STARTED: '未提交（不自动补发）',
  UNKNOWN: '结果未知',
  SUBMITTED_TO_HALO: '已提交 Halo',
  FAILED: '提交失败',
  SKIPPED: '未提交',
}
export function stationNotificationFailure(reason: string): string {
  const explanations: Record<string, string> = {
    POLICY_DISABLED: '本次自动批准未启用本台通知。',
    NO_STATION_EMAIL: '自动批准时本台基本资料未填写邮箱，本次未提交且不补发。',
    NOTIFICATION_AUTHOR_UNAVAILABLE: '本台通知主体不可用，本次未提交且不补发。',
    CONSOLE_LINK_UNAVAILABLE: '后台申请链接未就绪，本次未提交且不补发。',
    HALO_SUBSCRIPTION_FAILED: '本台邮箱订阅未确认完成，本次不再提交。',
    HALO_SUBMISSION_FAILED: '向 Halo 提交本台通知失败，结果可能未知，不再提交。',
  }
  return Object.prototype.hasOwnProperty.call(explanations, reason)
    ? explanations[reason]
    : '未记录详细原因，请核对通知状态。'
}

export interface ApplicationDetail {
  summary: ApplicationSummary
  callSubject: string | null
  selections: ApplicationSelection[]
  delivery: ApplicationDelivery
  originalDelivery: ApplicationDelivery
  email: string | null
  message: string | null
  decision: ApplicationDecision | null
  decisions: ApplicationDecision[]
  corrections: ApplicationCorrection[]
  notificationSubscription: ApplicationSubscription | null
  notifications: ApplicationNotification[]
  stationNotification: ApplicationStationNotification | null
  publicAccessAvailable: boolean
}
export interface ApplicationBuild {
  application: ApplicationSummary
  runner: string | null
  startedAt: string | null
  state: 'RUNNING' | 'PAUSED' | 'COMPLETED' | null
  reason: string | null
  endPending: boolean
  hasCreatedCards: boolean
  reservationPlan: { reservedCards: number; plannedCards: number } | null
  items: {
    plan: { number: number; cardDesignId: string; qsos: CardBuildQsoHint[] }
    result: {
      number: number
      state: 'CREATED' | 'ENDED'
      cardId: string | null
      reason: string | null
      actor: string | null
      at: string | null
    } | null
  }[]
  designs: CardDesign[]
}
export interface ApplicationFilters {
  kind?: ApplicationKind
  state?: ApplicationState
  call?: string
}
export interface CorrectionContent {
  requestId: string
  delivery: ApplicationDelivery
  explanation: string | null
}
export interface CorrectionRequest {
  requestId: string
  version: number
  instructions: string
  deadline: string | null
}
export interface CorrectionLink {
  applicationId: string
  correctionId: string
  token: string | null
  deadline: string
}

export const applicationApi = {
  async list(
    callsignId: string,
    page = 1,
    filters: ApplicationFilters = {},
    order?: OrderDirection,
  ) {
    return (
      await axiosInstance.get<Page<ApplicationSummary>>(scope(callsignId), {
        params: { page, size: 20, ...filters, order },
      })
    ).data
  },
  async get(callsignId: string, id: string) {
    return (await axiosInstance.get<ApplicationDetail>(path(callsignId, id))).data
  },
  async resumeSubmission(callsignId: string, id: string) {
    return (
      await axiosInstance.post<{
        applicationId: string
        submittedAt: string
        state: ApplicationState
        preparationPending: boolean
        auditPending: boolean
      }>(`${path(callsignId, id)}/continue-submission`)
    ).data
  },
  async approve(callsignId: string, id: string, version: number) {
    return (
      await axiosInstance.post<ApplicationSummary>(`${path(callsignId, id)}/approve`, { version })
    ).data
  },
  async reject(callsignId: string, id: string, input: { version: number; reason: string }) {
    return (await axiosInstance.post<ApplicationSummary>(`${path(callsignId, id)}/reject`, input))
      .data
  },
  async requestCorrection(callsignId: string, id: string, input: CorrectionRequest): Promise<void> {
    // Read credentials again with current authorization only when the operator chooses to copy a link.
    await axiosInstance.post(`${path(callsignId, id)}/request-correction`, input)
  },
  async correctionLink(callsignId: string, id: string) {
    return (await axiosInstance.get<CorrectionLink>(`${path(callsignId, id)}/correction-link`)).data
  },
  async submitCorrection(
    callsignId: string,
    id: string,
    input: { correctionId: string; version: number; content: CorrectionContent },
  ) {
    return (
      await axiosInstance.post<ApplicationSummary>(
        `${path(callsignId, id)}/submit-correction`,
        input,
      )
    ).data
  },
  async build(callsignId: string, id: string) {
    return (await axiosInstance.get<ApplicationBuild>(`${path(callsignId, id)}/build`)).data
  },
  async confirmBuild(
    callsignId: string,
    id: string,
    input: { version: number; designVersions: Record<string, number> },
  ) {
    return (await axiosInstance.post<ApplicationBuild>(`${path(callsignId, id)}/build`, input)).data
  },
  async endItem(
    callsignId: string,
    id: string,
    input: { version: number; number: number; reason: string },
  ) {
    return (await axiosInstance.post<ApplicationBuild>(`${path(callsignId, id)}/end-item`, input))
      .data
  },
}

export function correctionPageUrl(origin: string, link: CorrectionLink): string {
  if (link.token === null) throw new Error('本轮补正仅由后台代录，没有公开链接。')
  const url = new URL('/apis/api.qsl.halo.run/v1alpha1/application-correction', origin)
  url.hash = [link.applicationId, link.correctionId, link.token].map(encodeURIComponent).join('/')
  return url.href
}

export function notificationFailure(reason: string): string {
  const explanations: Record<string, string> = {
    PUBLIC_LINK_UNAVAILABLE: '公开访问链接未就绪，通知未提交。',
    NOTIFICATION_AUTHOR_UNAVAILABLE:
      '呼号所有者当前不可用，通知未提交且不再补发，请超管核对实例所有者。',
    HALO_SUBSCRIPTION_FAILED: '邮箱订阅提交失败，后续通知不再提交。',
    HALO_SUBMISSION_FAILED: '向 Halo 提交通知失败，结果可能未知，不再提交。',
    SUBSCRIPTION_NOT_CONFIRMED: '邮箱订阅未确认完成，本次通知未提交。',
    INTERRUPTED_NO_RETRY: '处理曾中断，结果未确认，不再提交。',
    BUSINESS_SUPERSEDED: '申请状态已经变化，本次通知未提交。',
  }
  return Object.prototype.hasOwnProperty.call(explanations, reason)
    ? explanations[reason]
    : '未记录详细原因，请核对通知状态。'
}

export function applicationFilters(query: Record<string, unknown>): ApplicationFilters {
  const kind =
    typeof query.kind === 'string' &&
    Object.prototype.hasOwnProperty.call(applicationKinds, query.kind)
      ? (query.kind as ApplicationKind)
      : undefined
  const state =
    typeof query.state === 'string' &&
    Object.prototype.hasOwnProperty.call(applicationStates, query.state)
      ? (query.state as ApplicationState)
      : undefined
  const call = typeof query.call === 'string' ? query.call.trim() : ''
  return { ...(kind ? { kind } : {}), ...(state ? { state } : {}), ...(call ? { call } : {}) }
}

/** A datetime-local control is labelled UTC here; never interpret it in the browser's local zone. */
export function correctionDeadline(value: string): string | null {
  if (!value) return null
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?$/.test(value))
    throw new Error('请填写有效的 UTC 截止日期和时间。')
  const date = new Date(`${value}Z`)
  if (!Number.isFinite(date.getTime()) || date.toISOString().slice(0, value.length) !== value)
    throw new Error('请填写有效的 UTC 截止日期和时间。')
  return date.toISOString()
}

export function buildPresentation(value: ApplicationBuild) {
  const completed = value.application.state === 'COMPLETED' || value.state === 'COMPLETED'
  const started = completed || value.state !== null || value.hasCreatedCards
  const status = completed
    ? '办理完成'
    : value.state
      ? { RUNNING: '正在办理', PAUSED: '已暂停，需人工继续', COMPLETED: '办理完成' }[value.state]
      : value.hasCreatedCards
        ? '已有卡片，剩余项待继续办理'
        : '尚未确认开始建卡'
  const runner = value.runner
    ? `原执行人：${value.runner}`
    : completed
      ? '执行人未记录'
      : value.hasCreatedCards
        ? '继续办理执行人将在确认时确定'
        : '原执行人：首次确认时确定'
  return { started, completed, status, runner }
}

export function buildConfirmation(value: ApplicationBuild) {
  return {
    version: value.application.version,
    designVersions: Object.fromEntries(
      value.designs.map((design) => [design.cardDesignId, design.version]),
    ),
  }
}
