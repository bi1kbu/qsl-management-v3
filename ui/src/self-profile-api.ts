import { axiosInstance } from '@halo-dev/api-client'
import { requestFailure } from './request-failure'

const uc = '/apis/uc.api.qsl.halo.run/v1alpha1'
const consoleBase = '/apis/console.api.qsl.halo.run/v1alpha1'
const encoded = encodeURIComponent
export interface SelfPage<T> {
  items: T[]
  page: number
  size: number
  total: number
}
export type ClaimState = 'PENDING' | 'APPROVED' | 'REJECTED' | 'REVOKED'
export const claimStates: Record<ClaimState, string> = {
  PENDING: '待审核',
  APPROVED: '已批准',
  REJECTED: '已拒绝',
  REVOKED: '已撤销',
}
export interface ClaimView {
  claimId: string
  subject: string
  state: ClaimState
  version: number
  businessRevision: string
  reason: string | null
  createdAt: string
  reviewedAt: string | null
  reviewReason: string | null
  auditPending: boolean
  canMaintain: boolean
  reviewEmail: string | null
  mailSubject: string
}
interface OwnClaimsPage extends SelfPage<ClaimView> {
  soleMaintainable?: { claimId: string; page: number } | null
}
export interface ClaimReview extends Omit<
  ClaimView,
  'canMaintain' | 'reviewEmail' | 'mailSubject'
> {
  username: string
  accountCreatedAt: string
  profileId: string | null
  reviewedBy: string | null
}
export interface ClaimApply {
  requestId: string
  subject: string
  reason: string | null
}
export interface ClaimDecision {
  version: number
  businessRevision: string
  reason: string | null
}
export interface SelfCandidate {
  id: string
  field: 'QTH' | 'GRID'
  value: string
  deleted: boolean
}
export interface SelfAddressInput {
  recipient: string
  country: string | null
  addressLine1: string | null
  addressLine2: string
  postalCode: string | null
  phone: string | null
  email: string | null
  instructions: string | null
}
export interface SelfAddress extends Omit<SelfAddressInput, 'recipient' | 'addressLine2'> {
  id: string
  recipient: string | null
  addressLine2: string | null
  deleted: boolean
}
export const receivingMethods = {
  DIRECT: '直邮',
  BURO: '卡片局',
  EQSL: '电子卡片',
  NONE: '无需寄送',
} as const
export type ReceivingMethod = keyof typeof receivingMethods
export interface ReceivingBureau {
  id: string
  name: string
  country: string | null
}
export interface SelfProfile {
  claimId: string
  subject: string
  version: number
  email: string | null
  phone: string | null
  receivingMethod: ReceivingMethod | null
  receivingBureauId: string | null
  receivingBureauName: string | null
  candidates: SelfCandidate[]
  addresses: SelfAddress[]
  defaultAddressId: string | null
  auditPending: boolean
}
export interface ReviewSettings {
  version: number
  reviewEmail: string | null
  auditPending: boolean
}
export async function selfWrite<T>(method: 'post' | 'put', path: string, body: unknown = {}) {
  const { data } = await axiosInstance.get<{ token: string }>(`${uc}/self-profile-session`)
  return (
    await axiosInstance[method]<T>(path, body, {
      headers: { 'Content-Type': 'application/json', 'X-QSL-Self-CSRF': data.token },
    })
  ).data
}
export function selfWriteUnknown(cause: unknown) {
  const status = requestFailure(cause).status
  return status === undefined || status >= 500
}
const profilePath = (id: string) => `${uc}/profiles/${encoded(id)}`
export const selfProfileApi = {
  async settings() {
    return (
      await axiosInstance.get<{ reviewEmail: string | null; configured: boolean }>(
        `${uc}/self-profile-settings`,
      )
    ).data
  },
  async claims(page = 1) {
    return (
      await axiosInstance.get<OwnClaimsPage>(`${uc}/profile-claims`, {
        params: { page, size: 20 },
      })
    ).data
  },
  async claim(id: string) {
    return (await axiosInstance.get<ClaimView>(`${uc}/profile-claims/${encoded(id)}`)).data
  },
  apply: (input: ClaimApply) => selfWrite<ClaimView>('post', `${uc}/profile-claims`, input),
  retryClaim: (id: string) =>
    selfWrite<ClaimView>('post', `${uc}/profile-claims/${encoded(id)}/retry-audit`),
  async profile(id: string) {
    return (await axiosInstance.get<SelfProfile>(profilePath(id))).data
  },
  email: (id: string, version: number, email: string | null) =>
    selfWrite<SelfProfile>('put', `${profilePath(id)}/email`, { version, email }),
  contact: (id: string, version: number, phone: string | null, email: string | null) =>
    selfWrite<SelfProfile>('put', `${profilePath(id)}/contact`, { version, phone, email }),
  receiving: (
    id: string,
    version: number,
    input: {
      method: ReceivingMethod
      addressId?: string
      address?: SelfAddressInput
      bureauId?: string
    },
  ) => selfWrite<SelfProfile>('put', `${profilePath(id)}/receiving`, { version, ...input }),
  async bureaus(id: string, query: string, page: number) {
    return (
      await axiosInstance.get<SelfPage<ReceivingBureau>>(`${profilePath(id)}/bureaus`, {
        params: { query, page, size: 20 },
      })
    ).data
  },
  candidate: (
    id: string,
    entry: string | undefined,
    version: number,
    field: 'QTH' | 'GRID',
    value: string,
  ) =>
    selfWrite<SelfProfile>(
      entry ? 'put' : 'post',
      `${profilePath(id)}/candidates${entry ? `/${encoded(entry)}` : ''}`,
      { version, field, value },
    ),
  candidateState: (id: string, entry: string, version: number, deleted: boolean) =>
    selfWrite<SelfProfile>('put', `${profilePath(id)}/candidates/${encoded(entry)}/state`, {
      version,
      deleted,
    }),
  address: (id: string, entry: string | undefined, version: number, input: SelfAddressInput) =>
    selfWrite<SelfProfile>(
      entry ? 'put' : 'post',
      `${profilePath(id)}/addresses${entry ? `/${encoded(entry)}` : ''}`,
      { version, ...input },
    ),
  addressState: (id: string, entry: string, version: number, deleted: boolean) =>
    selfWrite<SelfProfile>('put', `${profilePath(id)}/addresses/${encoded(entry)}/state`, {
      version,
      deleted,
    }),
  defaultAddress: (id: string, version: number, addressId: string | null) =>
    selfWrite<SelfProfile>('put', `${profilePath(id)}/default-address`, { version, addressId }),
  retryProfile: (id: string) => selfWrite<SelfProfile>('post', `${profilePath(id)}/retry-audit`),
}
export const profileClaimApi = {
  async list(state: string, page = 1) {
    return (
      await axiosInstance.get<SelfPage<ClaimReview>>(`${consoleBase}/profile-claims`, {
        params: { state, page, size: 20 },
      })
    ).data
  },
  async get(id: string) {
    return (await axiosInstance.get<ClaimReview>(`${consoleBase}/profile-claims/${encoded(id)}`))
      .data
  },
  decide: (id: string, action: 'approve' | 'reject' | 'revoke', input: ClaimDecision) =>
    selfWrite<ClaimReview>('post', `${consoleBase}/profile-claims/${encoded(id)}/${action}`, input),
  retry: (id: string) =>
    selfWrite<ClaimReview>('post', `${consoleBase}/profile-claims/${encoded(id)}/retry-audit`),
  async settings() {
    return (await axiosInstance.get<ReviewSettings>(`${consoleBase}/self-profile-settings`)).data
  },
  saveSettings: (version: number, reviewEmail: string) =>
    selfWrite<ReviewSettings>('put', `${consoleBase}/self-profile-settings`, {
      version,
      reviewEmail,
    }),
  retrySettings: () =>
    selfWrite<ReviewSettings>('post', `${consoleBase}/self-profile-settings/retry-audit`),
}
export interface RegistrationInvitation {
  id: string
  version: number
  businessRevision: string
  state: 'AVAILABLE' | 'EXPIRED' | 'REVOKED' | 'REVOKING' | 'REGISTERING' | 'UNKNOWN' | 'USED'
  createdAt: string
  expiresAt: string
  maxUses: number
  usedCount: number
  usedBy: string | null
  usedAt: string | null
  reason: string | null
  auditPending: boolean
}
export interface InvitationCommand {
  requestId: string
  token: string
  maxUses?: number
  expiresAt?: string
}
export const invitationApi = {
  async list(page = 1) {
    return (
      await axiosInstance.get<{
        eligible: boolean
        canConfigureLimits: boolean
        items: RegistrationInvitation[]
        activeCount: number
        maxActive: number
        unavailableReason: string | null
        page: number
        size: number
        total: number
      }>(`${uc}/registration-invitations`, { params: { page, size: 20 } })
    ).data
  },
  create: (input: InvitationCommand) =>
    selfWrite<RegistrationInvitation>('post', `${uc}/registration-invitations`, input),
  revoke: (value: RegistrationInvitation) =>
    selfWrite<RegistrationInvitation>(
      'post',
      `${uc}/registration-invitations/${encoded(value.id)}/revoke`,
      { version: value.version, businessRevision: value.businessRevision },
    ),
  retry: (id: string) =>
    selfWrite<RegistrationInvitation>(
      'post',
      `${uc}/registration-invitations/${encoded(id)}/retry-audit`,
    ),
}
export interface InvitationRevocationInput {
  requestId: string
  username: string
  accountCreatedAt: string
  reason: string
}
export interface InvitationRevocation {
  id: string
  state: 'PENDING' | 'FAILED' | 'COMPLETED' | 'ARCHIVED'
  account: { username: string; createdAt: string }
  source: 'MANUAL' | 'ACCOUNT_DISABLED' | 'ACCOUNT_DELETED'
  cutoff: string
  reason: string
  createdAt: string
  completedAt: string | null
  error: string | null
  auditPending: boolean
  canContinue: boolean
}
const revokePath = `${consoleBase}/profile-invitation-revocations`
export const invitationRevocationApi = {
  async list(username: string, accountCreatedAt: string, page = 1) {
    return (
      await axiosInstance.get<SelfPage<InvitationRevocation>>(revokePath, {
        params: { username, accountCreatedAt, page, size: 20 },
      })
    ).data
  },
  create: (input: InvitationRevocationInput) =>
    selfWrite<InvitationRevocation>('post', revokePath, input),
  async get(id: string) {
    return (await axiosInstance.get<InvitationRevocation>(`${revokePath}/${encoded(id)}`)).data
  },
  continue: (id: string) =>
    selfWrite<InvitationRevocation>('post', `${revokePath}/${encoded(id)}/continue`),
}
export function invitationCommand(): InvitationCommand {
  const alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ0123456789'
  const bytes = new Uint8Array(8)
  const cutoff = 256 - (256 % alphabet.length)
  let token: string
  do {
    token = ''
    while (token.length < 8) {
      for (const byte of crypto.getRandomValues(bytes)) {
        if (byte >= cutoff) continue
        token += alphabet.charAt(byte % alphabet.length)
        if (token.length === 8) break
      }
    }
  } while (!/[A-Z]/.test(token) || !/[0-9]/.test(token))
  return { requestId: crypto.randomUUID(), token }
}
