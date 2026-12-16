import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import {
  paperMailApi,
  paperMailCanSend,
  paperMailCanSkip,
  paperMailStateLabels,
  type PaperMailState,
} from './paper-mail-api'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), post: vi.fn(), put: vi.fn() },
}))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
const put = vi.mocked(axiosInstance.put)
const base = '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/paper-mail'
beforeEach(() => {
  get.mockReset()
  post.mockReset()
  put.mockReset()
})

it('卡片来源查询保持实例隔离并将来源编号作为筛选参数', async () => {
  const result = { items: [], page: 2, size: 20, total: 0 }
  get.mockResolvedValue({ data: result })
  await expect(paperMailApi.list('radio/a', 2, 'card/1')).resolves.toBe(result)
  expect(get).toHaveBeenCalledWith(base, { params: { page: 2, size: 20, sourceId: 'card/1' } })
})

it('模板预览只读并保留所选场景，不创建测试邮件', async () => {
  const preview = { subject: '样例标题', body: '样例正文', receiptUrl: null }
  get.mockResolvedValue({ data: preview })
  await expect(paperMailApi.preview('radio/a', 'DISPATCHED')).resolves.toBe(preview)
  expect(get).toHaveBeenCalledWith(`${base}/preview`, { params: { scene: 'DISPATCHED' } })
  expect(post).not.toHaveBeenCalled()
})

it('失败、未知和已经开始的通知即使带旧可发送标记也不开放再次发送或跳过', () => {
  const terminal: PaperMailState[] = [
    'STARTED',
    'SUBMITTED_TO_SMTP',
    'FAILED',
    'UNKNOWN',
    'SKIPPED',
  ]
  for (const state of terminal) {
    expect(paperMailCanSend({ state, canSend: true, auditPending: false })).toBe(false)
    expect(paperMailCanSkip({ state, canSkip: true, auditPending: false })).toBe(false)
  }
  expect(paperMailCanSend({ state: 'WAITING', canSend: true, auditPending: false })).toBe(true)
  expect(paperMailCanSend({ state: 'WAITING', canSend: true, auditPending: true })).toBe(false)
  expect(paperMailCanSend({ state: 'WAITING', canSend: false, auditPending: false })).toBe(false)
  expect(paperMailStateLabels.SUBMITTED_TO_SMTP).toBe('SMTP服务器已接受')
})

it('发送命令固定记录版本，批量操作保留选中范围，补全仅限指定来源', async () => {
  post.mockResolvedValue({ data: {} })
  await paperMailApi.send('radio/a', 'notice/1', 7)
  await paperMailApi.skip('radio/a', 'notice/2', 9)
  await paperMailApi.batchSend('radio/a', ['notice/1', 'notice/2'])
  await paperMailApi.recover('radio/a', 'parcel/3')
  expect(post).toHaveBeenNthCalledWith(1, `${base}/notice%2F1/send`, { version: 7 })
  expect(post).toHaveBeenNthCalledWith(2, `${base}/notice%2F2/skip`, { version: 9 })
  expect(post).toHaveBeenNthCalledWith(3, `${base}/batch-send`, { ids: ['notice/1', 'notice/2'] })
  expect(post).toHaveBeenNthCalledWith(4, `${base}/recover`, { sourceId: 'parcel/3' })
})

it('实例策略不携带团队开关，测试发送保留人工确认的邮箱和请求标识', async () => {
  put.mockResolvedValue({ data: {} })
  post.mockResolvedValue({ data: {} })
  const settings = {
    version: 1,
    produced: 'MANUAL',
    dispatched: 'AUTO_SEND',
    received: 'AUTO_SKIP',
  } as const
  await paperMailApi.saveSettings('radio/a', settings)
  const test = {
    requestId: 'fixed-request',
    scene: 'PRODUCED',
    email: 'operator@example.test',
  } as const
  await paperMailApi.test('radio/a', test)
  expect(put).toHaveBeenCalledWith(`${base}/settings`, settings)
  expect(post).toHaveBeenCalledWith(`${base}/test`, test)
})
