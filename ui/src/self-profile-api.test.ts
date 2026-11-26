import { axiosInstance } from '@halo-dev/api-client'
import { afterEach, expect, it, vi } from 'vitest'
import {
  invitationApi,
  invitationCommand,
  invitationRevocationApi,
  profileClaimApi,
  selfProfileApi,
} from './self-profile-api'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), post: vi.fn(), put: vi.fn() },
}))
afterEach(() => vi.resetAllMocks())
const uc = '/apis/uc.api.qsl.halo.run/v1alpha1'
function ready() {
  vi.mocked(axiosInstance.get).mockResolvedValue({ data: { token: 'session-token' } })
  vi.mocked(axiosInstance.post).mockResolvedValue({ data: {} })
  vi.mocked(axiosInstance.put).mockResolvedValue({ data: {} })
}

it('全部自助写取得会话令牌并携带JSON和专用请求头，不从表单取得身份', async () => {
  ready()
  await selfProfileApi.email('claim/other', 4, 'owner@example.test')
  expect(axiosInstance.get).toHaveBeenCalledWith(`${uc}/self-profile-session`)
  expect(axiosInstance.put).toHaveBeenCalledWith(
    `${uc}/profiles/claim%2Fother/email`,
    { version: 4, email: 'owner@example.test' },
    {
      headers: { 'Content-Type': 'application/json', 'X-QSL-Self-CSRF': 'session-token' },
    },
  )
})

it('会话取得失败时不会继续提交业务请求或自动重试', async () => {
  const failure = { response: { status: 403 } }
  vi.mocked(axiosInstance.get).mockRejectedValue(failure)
  await expect(
    selfProfileApi.apply({ requestId: 'request', subject: 'AA1AA', reason: null }),
  ).rejects.toBe(failure)
  expect(axiosInstance.post).not.toHaveBeenCalled()
  expect(axiosInstance.get).toHaveBeenCalledTimes(1)
})

it('状态明确传false，默认地址可明确清空，地址只传本人可维护字段', async () => {
  ready()
  await selfProfileApi.candidateState('claim', 'entry', 2, false)
  expect(axiosInstance.put).toHaveBeenLastCalledWith(
    `${uc}/profiles/claim/candidates/entry/state`,
    { version: 2, deleted: false },
    expect.anything(),
  )
  await selfProfileApi.defaultAddress('claim', 2, null)
  expect(axiosInstance.put).toHaveBeenLastCalledWith(
    `${uc}/profiles/claim/default-address`,
    { version: 2, addressId: null },
    expect.anything(),
  )
  const address = {
    recipient: '本人',
    country: null,
    address: '地址',
    postalCode: null,
    phone: null,
    email: null,
    instructions: '寄送说明',
  }
  await selfProfileApi.address('claim', undefined, 2, address)
  expect(axiosInstance.post).toHaveBeenLastCalledWith(
    `${uc}/profiles/claim/addresses`,
    { version: 2, ...address },
    expect.anything(),
  )
})

it('后台审核沿用独立console动作且提交双版本', async () => {
  ready()
  const input = { version: 3, businessRevision: 'revision', reason: '材料核实' }
  await profileClaimApi.decide('claim/one', 'approve', input)
  expect(axiosInstance.post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/profile-claims/claim%2Fone/approve',
    input,
    expect.objectContaining({
      headers: expect.objectContaining({ 'X-QSL-Self-CSRF': 'session-token' }),
    }),
  )
})

it('邀请码原命令可原样重试，补记审计仍带JSON和写入防护', async () => {
  ready()
  const input = invitationCommand()
  expect(input.token).toMatch(/^[A-Za-z0-9_-]{43}$/)
  expect(Buffer.from(input.token, 'base64url')).toHaveLength(32)
  expect(invitationCommand().token).not.toBe(input.token)
  await invitationApi.create(input)
  await invitationApi.create(input)
  expect(vi.mocked(axiosInstance.post).mock.calls[0][1]).toBe(input)
  expect(vi.mocked(axiosInstance.post).mock.calls[1][1]).toBe(input)
  await invitationApi.retry('invite/id')
  expect(axiosInstance.post).toHaveBeenLastCalledWith(
    `${uc}/registration-invitations/invite%2Fid/retry-audit`,
    {},
    expect.anything(),
  )
})

it('邀请码历史分页交由服务端，名额不由本页条数推算', async () => {
  vi.mocked(axiosInstance.get).mockResolvedValue({
    data: { eligible: true, items: [], activeCount: 4, maxActive: 5, page: 3, size: 20, total: 41 },
  })
  const result = await invitationApi.list(3)
  expect(axiosInstance.get).toHaveBeenCalledWith(`${uc}/registration-invitations`, {
    params: { page: 3, size: 20 },
  })
  expect(result.activeCount).toBe(4)
  expect(result.total).toBe(41)
})

it('管理员撤码固定账号创建身份，按原任务续办且所有写经过CSRF', async () => {
  ready()
  const input = {
    requestId: 'same-request',
    username: 'old-account',
    accountCreatedAt: '2026-01-01T00:00:00Z',
    reason: '人工核实停用记录',
  }
  await invitationRevocationApi.create(input)
  expect(axiosInstance.post).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/profile-invitation-revocations',
    input,
    expect.objectContaining({
      headers: expect.objectContaining({ 'X-QSL-Self-CSRF': 'session-token' }),
    }),
  )
  await invitationRevocationApi.list(input.username, input.accountCreatedAt, 2)
  expect(axiosInstance.get).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/profile-invitation-revocations',
    {
      params: {
        username: input.username,
        accountCreatedAt: input.accountCreatedAt,
        page: 2,
        size: 20,
      },
    },
  )
  await invitationRevocationApi.continue('task/one')
  expect(axiosInstance.post).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/profile-invitation-revocations/task%2Fone/continue',
    {},
    expect.anything(),
  )
})
