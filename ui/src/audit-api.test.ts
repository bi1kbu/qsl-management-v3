import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { auditApi } from './audit-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
beforeEach(() => {
  get.mockReset()
})

it('全站和实例审计使用各自端点，实例ID编码且准确传递筛选', async () => {
  const params = { from: '2024-01-01', to: '2026-10-21', resource: 'Qso', page: 2, size: 20 }
  const result = { items: [], page: 2, total: 0 }
  get.mockResolvedValue({ data: result })
  expect(await auditApi.list(params)).toBe(result)
  expect(get).toHaveBeenLastCalledWith('/apis/console.api.qsl.halo.run/v1alpha1/audit', { params })
  await auditApi.list(params, 'instance/a')
  expect(get).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/instance%2Fa/audit',
    { params },
  )
})

it('审计实例选择器使用受超管控制的端点并保留未完成实例', async () => {
  const result = { items: [], incompleteItems: [{ callsignId: 'pending' }] }
  get.mockResolvedValue({ data: result })
  expect(await auditApi.instances()).toBe(result)
  expect(get).toHaveBeenCalledWith('/apis/console.api.qsl.halo.run/v1alpha1/audit/instances')
})

it('实例端点移除额外callsignId，防止后端因重复范围返回400且不修改输入', async () => {
  const params = { from: '2026-10-15', to: '2026-10-21', callsignId: 'other', page: 1, size: 20 }
  get.mockResolvedValue({ data: { items: [] } })
  await auditApi.list(params, 'mine')
  expect(get).toHaveBeenCalledWith('/apis/console.api.qsl.halo.run/v1alpha1/instances/mine/audit', {
    params: { from: params.from, to: params.to, page: 1, size: 20 },
  })
  expect(params.callsignId).toBe('other')
})

it('实例范围缺项不降为全站查询，拒绝与读取失败按原异常返回', async () => {
  const params = { from: '2026-10-15', to: '2026-10-21', page: 1, size: 20 }
  const failure = new Error('forbidden')
  get.mockRejectedValue(failure)
  await expect(auditApi.list(params, '')).rejects.toBe(failure)
  expect(get).toHaveBeenCalledWith('/apis/console.api.qsl.halo.run/v1alpha1/instances//audit', {
    params,
  })
  await expect(auditApi.instances()).rejects.toBe(failure)
})
