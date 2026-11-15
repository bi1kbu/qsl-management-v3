import { axiosInstance } from '@halo-dev/api-client'
import { beforeEach, expect, it, vi } from 'vitest'
import { migrationApi } from './migration-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
beforeEach(() => {
  get.mockReset()
})

it('目录只请求分页摘要，原文采用独立逐条读取端点并编码任务编号', async () => {
  get.mockResolvedValueOnce({ data: { page: 2, total: 21, kinds: ['CardRecord'], items: [] } })
  const page = await migrationApi.archive('task/one', 2, 'CardRecord')
  expect(get).toHaveBeenNthCalledWith(
    1,
    '/apis/console.api.qsl.halo.run/v1alpha1/v2-migration/task%2Fone/archive',
    { params: { page: 2, kind: 'CardRecord' } },
  )
  expect(page.page).toBe(2)
  get.mockResolvedValueOnce({
    data: { ordinal: 20, kind: 'CardRecord', name: 'source-20', originalJson: '{}' },
  })
  const source = await migrationApi.archivedSource('task/one', 20)
  expect(get).toHaveBeenNthCalledWith(
    2,
    '/apis/console.api.qsl.halo.run/v1alpha1/v2-migration/task%2Fone/archive/20',
  )
  expect(source.ordinal).toBe(20)
})

it('全部类型不附带空筛选，目录与原文错误原样传播', async () => {
  const failure = new Error('not permitted')
  get.mockRejectedValue(failure)
  await expect(migrationApi.archive('job', 1)).rejects.toBe(failure)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/v2-migration/job/archive',
    { params: { page: 1, kind: undefined } },
  )
  await expect(migrationApi.archivedSource('job', 0)).rejects.toBe(failure)
})
