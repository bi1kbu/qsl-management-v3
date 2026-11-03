import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { backupApi } from './backup-api'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), post: vi.fn(), delete: vi.fn() },
}))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
const del = vi.mocked(axiosInstance.delete)

beforeEach(() => {
  get.mockReset()
  post.mockReset()
  del.mockReset()
})

it('编码任务路径，下载使用直接链接，上传保留原始文件及策略参数', async () => {
  const file = new File(['zip'], 'backup.zip')
  post.mockResolvedValue({ data: { id: 'job/1' } })
  await backupApi.upload(file, 'policy/a')
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/backups/import',
    file,
    {
      params: { policyName: 'policy/a' },
      headers: { 'Content-Type': 'application/zip' },
    },
  )
  expect(backupApi.downloadUrl('job/1')).toBe(
    '/apis/console.api.qsl.halo.run/v1alpha1/backups/job%2F1/download',
  )
  del.mockResolvedValue({ data: {} })
  await backupApi.clean('job/1')
  expect(del).toHaveBeenCalledWith('/apis/console.api.qsl.halo.run/v1alpha1/backups/job%2F1/files')
})

it('读取与恢复错误向调用方传播，不能当作空任务或成功', async () => {
  const error = new Error('denied')
  get.mockRejectedValue(error)
  post.mockRejectedValue(error)
  await expect(backupApi.list()).rejects.toBe(error)
  await expect(backupApi.restore('task 1', true, true)).rejects.toBe(error)
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/backups/task%201/restore',
    {
      detachAccounts: true,
      confirmMissingFiles: true,
    },
  )
})
