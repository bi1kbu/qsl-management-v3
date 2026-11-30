import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import type { Qso, QsoPage } from './api'
import type { ElectronicCardRecord } from './card-records-api'
import type { QsoOrder } from './qso-query'
import type { EqslLayout } from './eqsl-template-api'

const base = (callsignId: string) =>
  `/apis/console.api.qsl.halo.run/v1alpha1/instances/${encodeURIComponent(callsignId)}`
const taskPath = (callsignId: string, id: string) =>
  `${base(callsignId)}/eqsl-send-tasks/${encodeURIComponent(id)}`
const cardPath = (callsignId: string, id: string) =>
  `${base(callsignId)}/eqsl-cards/${encodeURIComponent(id)}`
export interface EqslVersion {
  version: number
  businessRevision: string
}
export interface EqslPage<T> {
  items: T[]
  page: number
  size: number
  total: number
}
export interface EqslImage {
  url: string | null
  unavailableReason: string | null
}
export interface EqslQsoSummary {
  qsoId: string
  stationCallsign: string | null
  call: string | null
  qsoDate: string | null
  timeOn: string | null
  band: string | null
  mode: string | null
  freq: string | null
}
export interface EqslTask extends EqslVersion {
  taskId: string
  callsignId: string
  state: 'DRAFT' | 'RUNNING' | 'PAUSED' | 'COMPLETED' | 'CANCELLED'
  kind: 'BUILD' | 'SEND' | 'LEGACY'
  reason: string | null
  createdBy: string
  createdAt: string
  runner: string | null
  confirmedAt: string | null
  counts: {
    total: number
    waiting: number
    generated: number
    sending: number
    accepted: number
    failed: number
    unknown: number
    skipped: number
  }
  auditPending: boolean
  canConfirm: boolean
  canContinue: boolean
  canPause: boolean
  canCancel: boolean
}
export interface EqslTaskItem {
  number: number
  qso: EqslQsoSummary
  recipientAddress: string | null
  subject: string | null
  body: string | null
  missingFields: string[]
  imageTemplateName: string
  mailTemplateName: string | null
  state: 'WAITING' | 'GENERATED' | 'SENDING' | 'ACCEPTED' | 'FAILED' | 'UNKNOWN' | 'SKIPPED'
  reason: string | null
  cardId: string | null
  attemptId: string | null
  image: EqslImage | null
}
export interface EqslPendingBuild {
  taskId: string
  state: Extract<EqslTask['state'], 'DRAFT' | 'RUNNING' | 'PAUSED'>
}
export interface EqslBuildPage extends QsoPage {
  builtCards: Record<string, string>
  pendingBuilds: Record<string, EqslPendingBuild>
}
export interface EqslBuildCandidate {
  qso: Qso
  cardId?: string | null
  pendingBuild?: EqslPendingBuild | null
}
export interface EqslBuildInput {
  requestId: string
  imageTemplateId: string
  qsoIds: string[]
}
export interface EqslSendInput {
  requestId: string
  mailTemplateId: string
  items: (EqslVersion & {
    cardId: string
    recipientAddress: string
    confirmDuplicateRisk: boolean
  })[]
}
export interface EqslSendCandidate {
  card: ElectronicCardRecord
  selection?:
    | (EqslVersion & {
        suggestedRecipientAddress?: string | null
        duplicateRiskRequired: boolean
        unavailableReason?: string | null
        recipientSubject?: string | null
        recipientProfileId?: string | null
      })
    | null
}
export interface EqslAttempt {
  attemptId: string
  taskId: string
  itemNumber: number
  cardSnapshotId: string
  state: 'SENDING' | 'ACCEPTED' | 'FAILED' | 'UNKNOWN'
  recipientAddress: string
  subject: string
  body: string
  senderAddress: string
  senderDisplayName: string
  startedAt: string
  completedAt: string | null
  acceptedAt: string | null
  smtpCode: number | null
  reason: string | null
  closeFailed: boolean
  image: EqslImage | null
  actor: string
}
export interface EqslCard extends EqslVersion {
  cardId: string
  callsignId: string
  deliveryForm: 'ELECTRONIC'
  qso: EqslQsoSummary
  currentSnapshot: {
    snapshotId: string
    imageTemplateId: string
    imageTemplateName: string
    imageTemplateRevision: string
    layout: EqslLayout
    image: EqslImage
  }
  voided: boolean
  voidReason: string | null
  voidedBy: string | null
  voidedAt: string | null
  createdBy: string
  createdAt: string
  auditPending: boolean
  attempts: EqslAttempt[]
  canRebuild: boolean
  canSend: boolean
  canVoid: boolean
  suggestedRecipientAddress?: string | null
}

export const eqslDeliveryApi = {
  async buildCandidates(
    callsignId: string,
    params: {
      page: number
      size: number
      keyword?: string
      includeBuilt: boolean
    } & Partial<QsoOrder>,
  ) {
    return (
      await axiosInstance.get<EqslBuildPage>(
        `${base(callsignId)}/eqsl-send-tasks/build-candidates`,
        {
          params,
        },
      )
    ).data
  },
  async buildCandidate(callsignId: string, qsoId: string) {
    return (
      await axiosInstance.get<EqslBuildCandidate>(
        `${base(callsignId)}/qsos/${encodeURIComponent(qsoId)}/eqsl-build-candidate`,
      )
    ).data
  },
  async prepareBuild(callsignId: string, input: EqslBuildInput) {
    return (
      await axiosInstance.post<EqslTask>(`${base(callsignId)}/eqsl-send-tasks`, input, {
        params: { kind: 'BUILD' },
      })
    ).data
  },
  async sendCandidates(
    callsignId: string,
    params: { page: number; size: number; keyword?: string; includeSent: boolean },
  ) {
    return (
      await axiosInstance.get<EqslPage<EqslSendCandidate>>(
        `${base(callsignId)}/eqsl-send-tasks/send-candidates`,
        { params },
      )
    ).data
  },
  async prepareSend(callsignId: string, input: EqslSendInput) {
    return (await axiosInstance.post<EqslTask>(`${base(callsignId)}/eqsl-send-tasks`, input)).data
  },
  async tasks(callsignId: string, page: number, kind: 'BUILD' | 'SEND') {
    return (
      await axiosInstance.get<EqslPage<EqslTask>>(`${base(callsignId)}/eqsl-send-tasks`, {
        params: { page, size: 20, kind },
      })
    ).data
  },
  async task(callsignId: string, id: string) {
    return (await axiosInstance.get<EqslTask>(taskPath(callsignId, id))).data
  },
  async items(callsignId: string, id: string, page = 1) {
    return (
      await axiosInstance.get<EqslPage<EqslTaskItem>>(`${taskPath(callsignId, id)}/items`, {
        params: { page, size: 100 },
      })
    ).data
  },
  async taskAction(
    callsignId: string,
    id: string,
    action: 'confirm' | 'continue' | 'pause' | 'cancel' | 'retry-audit',
    input: EqslVersion & { selectedItemNumbers?: readonly number[] },
  ) {
    return (await axiosInstance.post<EqslTask>(`${taskPath(callsignId, id)}/${action}`, input)).data
  },
  async preview(callsignId: string, id: string, number: number, signal: AbortSignal) {
    try {
      return (
        await axiosInstance.get<Blob>(`${taskPath(callsignId, id)}/items/${number}/preview`, {
          responseType: 'blob',
          signal,
        })
      ).data
    } catch (error) {
      if (isAxiosError(error) && error.response?.data instanceof Blob) {
        try {
          const parsed: unknown = JSON.parse(await error.response.data.text())
          error.response.data =
            parsed &&
            typeof parsed === 'object' &&
            'message' in parsed &&
            typeof parsed.message === 'string'
              ? parsed
              : { message: '预览未能打开，请稍后重试。' }
        } catch {
          error.response.data = { message: '预览未能打开，请稍后重试。' }
        }
      }
      throw error
    }
  },
  async card(callsignId: string, id: string) {
    return (await axiosInstance.get<EqslCard>(cardPath(callsignId, id))).data
  },
  async voidCard(callsignId: string, id: string, input: EqslVersion & { reason: string }) {
    return (await axiosInstance.post<EqslCard>(`${cardPath(callsignId, id)}/void`, input)).data
  },
  async rebuild(
    callsignId: string,
    id: string,
    input: EqslVersion & { requestId: string; imageTemplateId: string },
  ) {
    return (await axiosInstance.post<EqslCard>(`${cardPath(callsignId, id)}/rebuild`, input)).data
  },
  async send(
    callsignId: string,
    id: string,
    input: EqslVersion & {
      requestId: string
      mailTemplateId: string
      recipientAddress: string
      confirmDuplicateRisk: boolean
    },
  ) {
    return (await axiosInstance.post<EqslTask>(`${cardPath(callsignId, id)}/send`, input)).data
  },
  async retryCardAudit(callsignId: string, id: string) {
    return (await axiosInstance.post<EqslCard>(`${cardPath(callsignId, id)}/retry-audit`)).data
  },
}

export const eqslTaskLabels: Record<EqslTask['state'], string> = {
  DRAFT: '待确认',
  RUNNING: '执行中',
  PAUSED: '已暂停',
  COMPLETED: '处理完成',
  CANCELLED: '已取消',
}
export const eqslItemLabels: Record<EqslTaskItem['state'], string> = {
  WAITING: '待制卡',
  GENERATED: '已制卡待发送',
  SENDING: '正在发送',
  ACCEPTED: 'SMTP 已接受',
  FAILED: '发送失败',
  UNKNOWN: '发送结果未知',
  SKIPPED: '已跳过',
}
