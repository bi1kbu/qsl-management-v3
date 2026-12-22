import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import {
  applicationApi,
  applicationDecisionActor,
  applicationFilters,
  buildConfirmation,
  buildPresentation,
  correctionDeadline,
  correctionPageUrl,
  notificationFailure,
  stationNotificationFailure,
  stationNotificationStates,
  type ApplicationBuild,
  type ApplicationDelivery,
} from './application-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn(), post: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
const root = '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/applications'
const record = `${root}/application%2F1`

beforeEach(() => {
  get.mockReset()
  post.mockReset()
})

it('申请列表和详情使用编码后的实例与申请路径以及准确呼号筛选', async () => {
  const page = { items: [], page: 3, size: 20, total: 0 }
  get.mockResolvedValue({ data: page })
  await expect(
    applicationApi.list('radio/a', 3, { kind: 'QSL', state: 'PENDING', call: 'BG1ABC/P' }),
  ).resolves.toBe(page)
  await applicationApi.get('radio/a', 'application/1')
  await applicationApi.build('radio/a', 'application/1')
  expect(get).toHaveBeenNthCalledWith(1, root, {
    params: { page: 3, size: 20, kind: 'QSL', state: 'PENDING', call: 'BG1ABC/P' },
  })
  expect(get).toHaveBeenNthCalledWith(2, record)
  expect(get).toHaveBeenNthCalledWith(3, `${record}/build`)
})

it('审核和结束命令保持版本与申请人可见原因，继续受理不虚构请求体', async () => {
  post.mockResolvedValue({ data: { state: 'REJECTED' } })
  await applicationApi.approve('radio/a', 'application/1', 4)
  await applicationApi.reject('radio/a', 'application/1', {
    version: 4,
    reason: '资料不符，请重新申请',
  })
  await applicationApi.resumeSubmission('radio/a', 'application/1')
  await applicationApi.endItem('radio/a', 'application/1', {
    version: 8,
    number: 2,
    reason: '该款不再办理',
  })
  expect(post).toHaveBeenNthCalledWith(1, `${record}/approve`, { version: 4 })
  expect(post).toHaveBeenNthCalledWith(2, `${record}/reject`, {
    version: 4,
    reason: '资料不符，请重新申请',
  })
  expect(post).toHaveBeenNthCalledWith(3, `${record}/continue-submission`)
  expect(post).toHaveBeenNthCalledWith(4, `${record}/end-item`, {
    version: 8,
    number: 2,
    reason: '该款不再办理',
  })
})

it('补正要求保留默认期限和稳定请求编号，代录仅发送允许更正的内容', async () => {
  post.mockResolvedValue({ data: { token: 'PRIVATE_CREDENTIAL' } })
  const input = {
    requestId: 'fixed-request',
    version: 4,
    instructions: '请补全地址',
    deadline: null,
  }
  const delivery: ApplicationDelivery = {
    route: 'DIRECT',
    contact: {
      recipient: '收件人',
      addressLine1: null,
      addressLine2: '完整地址',
      country: null,
      postalCode: null,
      phone: null,
    },
    bureauId: null,
    proposedBureau: null,
  }
  const corrected = {
    correctionId: 'round-1',
    version: 5,
    content: { requestId: 'fixed-submission', delivery, explanation: '已核对' },
  }
  await expect(
    applicationApi.requestCorrection('radio/a', 'application/1', input),
  ).resolves.toBeUndefined()
  await applicationApi.submitCorrection('radio/a', 'application/1', corrected)
  expect(post).toHaveBeenNthCalledWith(1, `${record}/request-correction`, input)
  expect(post).toHaveBeenNthCalledWith(2, `${record}/submit-correction`, corrected)
  expect(corrected.content).not.toHaveProperty('email')
})

it('建卡只发送当前版本、不提交客户端分组；空卡款仍允许恢复已保存卡片回执', async () => {
  post.mockResolvedValue({ data: { state: 'PAUSED' } })
  const empty = { application: { version: 7 }, designs: [] } as unknown as ApplicationBuild
  const populated = {
    application: { version: 8 },
    reservationPlan: { reservedCards: 3, plannedCards: 2 },
    items: [
      { plan: { number: 4, cardDesignId: 'design-a', qsos: [] }, result: null },
      { plan: { number: 5, cardDesignId: 'design-b', qsos: [] }, result: null },
    ],
    designs: [
      { cardDesignId: 'design-a', version: 3 },
      { cardDesignId: 'design-b', version: 9 },
    ],
  } as unknown as ApplicationBuild
  expect(buildConfirmation(empty)).toEqual({ version: 7, designVersions: {} })
  expect(buildConfirmation(populated)).toEqual({
    version: 8,
    designVersions: { 'design-a': 3, 'design-b': 9 },
  })
  await applicationApi.confirmBuild('radio/a', 'application/1', buildConfirmation(empty))
  expect(post).toHaveBeenCalledWith(`${record}/build`, { version: 7, designVersions: {} })
})

it('真实已建卡与执行会话分开：部分办理隐藏整单审核，完成无会话也不显示尚未开始', () => {
  const partial = buildPreview({ hasCreatedCards: true })
  expect(buildPresentation(partial)).toEqual({
    started: true,
    completed: false,
    status: '已有卡片，剩余项待继续办理',
    runner: '继续办理执行人将在确认时确定',
  })
  const completed = {
    ...partial,
    application: { ...partial.application, state: 'COMPLETED' as const },
  }
  expect(buildPresentation(completed)).toEqual({
    started: true,
    completed: true,
    status: '办理完成',
    runner: '执行人未记录',
  })
})

it('新申请仍待首次确认，只有CREATED回执不会被呈现逻辑当成真实卡片', () => {
  const value = buildPreview()
  const expected = {
    started: false,
    completed: false,
    status: '尚未确认开始建卡',
    runner: '原执行人：首次确认时确定',
  }
  expect(buildPresentation(value)).toEqual(expected)
  value.items.push({
    plan: { number: 1, cardDesignId: 'design-a', qsos: [] },
    result: { number: 1, state: 'CREATED', cardId: 'card-a', reason: null, actor: null, at: null },
  })
  expect(buildPresentation(value)).toEqual(expected)
})

it('已开始但还没有卡片的运行仍保持原审核边界与执行人', () => {
  expect(buildPresentation(buildPreview({ state: 'RUNNING', runner: 'operator' }))).toEqual({
    started: true,
    completed: false,
    status: '正在办理',
    runner: '原执行人：operator',
  })
  expect(buildPresentation(buildPreview({ state: 'PAUSED', runner: 'operator' }))).toMatchObject({
    started: true,
    completed: false,
    status: '已暂停，需人工继续',
  })
})

function buildPreview(overrides: Partial<ApplicationBuild> = {}): ApplicationBuild {
  return {
    application: {
      id: 'application-a',
      callsignId: 'instance-a',
      version: 1,
      kind: 'EYEBALL',
      stationCallsign: 'BI1ABC',
      call: 'BG1ABC',
      submittedAt: '2026-11-11T01:02:03Z',
      state: 'APPROVED',
      route: 'DIRECT',
      selectionCount: 1,
      preparationPending: false,
      auditPending: false,
    },
    runner: null,
    startedAt: null,
    state: null,
    reason: null,
    endPending: false,
    hasCreatedCards: false,
    reservationPlan: null,
    items: [],
    designs: [],
    ...overrides,
  }
}

it('每次复制请求重新读取当前补正链接，原链接不缓存；拒绝读取时不返回旧凭据', async () => {
  const link = {
    applicationId: 'application/1',
    correctionId: 'round-1',
    token: 'private-token',
    deadline: '2026-11-18T12:00:00Z',
  }
  get
    .mockResolvedValueOnce({ data: link })
    .mockResolvedValueOnce({ data: { ...link, correctionId: 'round-2' } })
  expect((await applicationApi.correctionLink('radio/a', 'application/1')).correctionId).toBe(
    'round-1',
  )
  expect((await applicationApi.correctionLink('radio/a', 'application/1')).correctionId).toBe(
    'round-2',
  )
  expect(get).toHaveBeenCalledTimes(2)
  expect(get).toHaveBeenNthCalledWith(1, `${record}/correction-link`)
  expect(get).toHaveBeenNthCalledWith(2, `${record}/correction-link`)
  const error = new Error('当前轮次已失效')
  get.mockRejectedValueOnce(error)
  await expect(applicationApi.correctionLink('radio/a', 'application/1')).rejects.toBe(error)
})

it('补正链接只将编码后的凭据放在片段，使用已接入的公开页面且不带后台查询参数', () => {
  const url = new URL(
    correctionPageUrl('https://radio.example/console?callsignId=radio-a', {
      applicationId: 'application/1',
      correctionId: 'round #2',
      token: 'private+/token',
      deadline: '2026-11-18T12:00:00Z',
    }),
  )
  expect(url.origin).toBe('https://radio.example')
  expect(url.pathname).toBe('/apis/api.qsl.halo.run/v1alpha1/application-correction')
  expect(url.search).toBe('')
  expect(url.hash.slice(1).split('/').map(decodeURIComponent)).toEqual([
    'application/1',
    'round #2',
    'private+/token',
  ])
  expect(url.href.split('#')[0]).not.toContain('private')
})

it('后台补正回执没有凭据时不能拼出匿名链接', () => {
  expect(() =>
    correctionPageUrl('https://radio.example', {
      applicationId: 'application-a',
      correctionId: 'round-a',
      token: null,
      deadline: '2026-11-18T01:02:03Z',
    }),
  ).toThrow('本轮补正仅由后台代录，没有公开链接。')
})

it('截止日期明确按UTC解释，空值交由服务器起算七天，不归一化无效日期', () => {
  expect(correctionDeadline('')).toBeNull()
  expect(correctionDeadline('2026-11-11T15:30')).toBe('2026-11-11T15:30:00.000Z')
  expect(correctionDeadline('2026-11-11T15:30:45')).toBe('2026-11-11T15:30:45.000Z')
  expect(() => correctionDeadline('2026-02-30T15:30')).toThrow()
  expect(() => correctionDeadline('2026-11-11T24:00')).toThrow()
  expect(() => correctionDeadline('2026-11-11T15:30+08:00')).toThrow()
})

it('通知失败显示业务含义，未知原因不会直接输出存储内容', () => {
  expect(notificationFailure('HALO_SUBSCRIPTION_FAILED')).toContain('后续通知不再提交')
  expect(notificationFailure('HALO_SUBMISSION_FAILED')).toContain('结果可能未知')
  expect(notificationFailure('INTERRUPTED_NO_RETRY')).toContain('不再提交')
  expect(notificationFailure('unexpected-private-storage-value')).toBe(
    '未记录详细原因，请核对通知状态。',
  )
})

it('列表筛选忽略其他页面参数及多值参数，将呼号条件交给服务端处理', () => {
  expect(
    applicationFilters({
      kind: 'QSL',
      state: 'WAITING_CORRECTION',
      call: ' BG1ABC/P ',
      token: 'private',
      page: '2',
    }),
  ).toEqual({ kind: 'QSL', state: 'WAITING_CORRECTION', call: 'BG1ABC/P' })
  expect(applicationFilters({ kind: ['QSL'], state: 'unknown', call: ['BG1ABC'] })).toEqual({})
})

it('读取和保存失败原样暴露，不能当作空列表或成功', async () => {
  const error = new Error('storage unavailable')
  get.mockRejectedValue(error)
  post.mockRejectedValue(error)
  await expect(applicationApi.list('radio/a')).rejects.toBe(error)
  await expect(
    applicationApi.requestCorrection('radio/a', 'application/1', {
      requestId: 'fixed',
      version: 4,
      instructions: '补全地址',
      deadline: null,
    }),
  ).rejects.toBe(error)
})

it('系统批准与系统拒绝分别展示，人工审批保留操作者', () => {
  expect(applicationDecisionActor({ result: 'APPROVED', actor: 'system:qsl-applications' })).toBe(
    '系统自动批准',
  )
  expect(applicationDecisionActor({ result: 'REJECTED', actor: 'system:qsl-applications' })).toBe(
    '系统自动处理',
  )
  expect(applicationDecisionActor({ result: 'APPROVED', actor: 'operator-a' })).toBe('operator-a')
})

it('本台通知区分策略跳过、邮箱缺项和未知提交，未知原因不泄露存储内容', () => {
  expect(stationNotificationFailure('POLICY_DISABLED')).toContain('未启用本台通知')
  expect(stationNotificationFailure('NO_STATION_EMAIL')).toContain('基本资料未填写邮箱')
  expect(stationNotificationFailure('HALO_SUBMISSION_FAILED')).toContain('结果可能未知')
  expect(stationNotificationFailure('unknown-private-value')).toBe(
    '未记录详细原因，请核对通知状态。',
  )
})

it('本台通知未开始与已开始但结果未知分别呈现', () => {
  expect(stationNotificationStates.NOT_STARTED).toBe('未提交（不自动补发）')
  expect(stationNotificationStates.UNKNOWN).toBe('结果未知')
})
