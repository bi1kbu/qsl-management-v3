import { axiosInstance } from '@halo-dev/api-client'
import { AxiosError } from 'axios'
import { beforeEach, expect, it, vi } from 'vitest'
import { exportRecords, recordExportFailure } from './record-export-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
beforeEach(() => get.mockReset())

it.each(['qsos', 'cards', 'received-items', 'eyeball-exchanges', 'preissued-cards'] as const)(
  '%s 下载保留当前实例与筛选，不向请求添加分页或所选编号',
  async (kind) => {
    const blob = new Blob(['编号,内容\r\n001,"中文,换行\n原文"\r\n'], {
      type: 'text/csv;charset=UTF-8',
    })
    get.mockResolvedValue({
      data: blob,
      headers: { 'content-disposition': "attachment; filename*=UTF-8''%E6%98%8E%E7%BB%86.csv" },
    })
    const query = { keyword: 'BG1ABC/P', deleted: true, idOrder: 'ASC' }
    expect(await exportRecords('scope/a', kind, query)).toEqual({ blob, filename: '明细.csv' })
    expect(get).toHaveBeenCalledExactlyOnceWith(
      `/apis/console.api.qsl.halo.run/v1alpha1/instances/scope%2Fa/record-exports/${kind}`,
      { params: query, responseType: 'blob' },
    )
  },
)

it.each([
  ["attachment; filename*=UTF-8''%ZZ", 'cards.csv'],
  ['attachment; filename="../cards.csv"', '.._cards.csv'],
  ['attachment; filename=card-records.csv', 'card-records.csv'],
  [undefined, 'cards.csv'],
])('下载文件名 %s 不生成路径或无效编码', async (header, filename) => {
  const blob = new Blob(['id\r\n001\r\n'], { type: 'text/csv' })
  get.mockResolvedValue({ data: blob, headers: { 'content-disposition': header } })
  expect((await exportRecords('scope', 'cards', {})).filename).toBe(filename)
})

it('成功状态的错误 JSON 或 HTML 不会被当成 CSV 保存', async () => {
  get.mockResolvedValueOnce({
    data: new Blob(['{"message":"超过 5000 条，请收窄筛选"}'], { type: 'application/json' }),
    headers: {},
  })
  await expect(exportRecords('scope', 'cards', {})).rejects.toThrow('超过 5000 条，请收窄筛选')
  get.mockResolvedValueOnce({
    data: new Blob(['<html>登录</html>'], { type: 'text/html' }),
    headers: {},
  })
  await expect(exportRecords('scope', 'cards', {})).rejects.toThrow('服务端未返回 CSV 文件')
})

it.each([403, 503])('失败 Blob %s 保留权限或业务错误，不丢失错误状态', async (status) => {
  const error = new AxiosError('failure', 'ERR_BAD_RESPONSE', undefined, null, {
    data: new Blob(['{"message":"数据读取失败，未生成文件"}'], { type: 'application/json' }),
    status,
    headers: {},
  } as never)
  expect(await recordExportFailure(error)).toEqual({
    status,
    forbidden: status === 403,
    message:
      status === 403 ? '当前账号无权访问此内容，请联系呼号管理员。' : '数据读取失败，未生成文件',
  })
})
