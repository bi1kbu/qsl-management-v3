import { beforeEach, expect, it, vi } from 'vitest'
import { telemetryApi } from './telemetry-api'

const { get, post } = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }))
vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get, post } }))
beforeEach(() => vi.clearAllMocks())

const base = '/apis/console.api.qsl.halo.run/v1alpha1/telemetry'

it('参与及两种退出传递当前版本与明确的统计选择，不访问原生存储接口', async () => {
  post.mockResolvedValue({ data: {} })
  const join = {
    version: 4,
    enabled: true,
    consentProtocolVersion: 2 as const,
    included: true,
    confirmSiteUrl: 'https://station.example.test',
  }
  await telemetryApi.participation(join)
  await telemetryApi.participation({ version: 5, enabled: false, included: true })
  await telemetryApi.participation({ version: 6, enabled: false, included: false })
  expect(post).toHaveBeenNthCalledWith(1, `${base}/participation`, join)
  expect(post).toHaveBeenNthCalledWith(2, `${base}/participation`, {
    version: 5,
    enabled: false,
    included: true,
  })
  expect(post).toHaveBeenNthCalledWith(3, `${base}/participation`, {
    version: 6,
    enabled: false,
    included: false,
  })
})

it('本站预览与参与状态补办使用不同动作，不提供手动上报入口', async () => {
  post.mockResolvedValue({ data: {} })
  await telemetryApi.preview()
  await telemetryApi.retry(9)
  await telemetryApi.retryAudit(10)
  expect(post).toHaveBeenNthCalledWith(1, `${base}/preview`)
  expect(post).toHaveBeenNthCalledWith(2, `${base}/retry`, { version: 9 })
  expect(post).toHaveBeenNthCalledWith(3, `${base}/audit-retry`, { version: 10 })
  expect(telemetryApi).not.toHaveProperty('report')
})

it('接口拒绝或超时原样传给页面，不伪装成功或返回空状态', async () => {
  const conflict = new Error('version conflict')
  post.mockRejectedValueOnce(conflict)
  await expect(telemetryApi.retry(8)).rejects.toBe(conflict)
  const offline = new Error('offline')
  get.mockRejectedValueOnce(offline)
  await expect(telemetryApi.get()).rejects.toBe(offline)
})

it('日志按服务端分页读取，详情按固定报告编号定位', async () => {
  get.mockResolvedValue({ data: {} })
  await telemetryApi.logs(3)
  await telemetryApi.log('report/2')
  expect(get).toHaveBeenNthCalledWith(1, `${base}/logs`, { params: { page: 3, size: 20 } })
  expect(get).toHaveBeenNthCalledWith(2, `${base}/logs/report%2F2`)
})
