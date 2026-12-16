import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { AxiosError } from 'axios'
import { exportApi, exportFailure, type ExportRequest } from './export-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { post: vi.fn() } }))
const post = vi.mocked(axiosInstance.post)

const request: ExportRequest = {
  scope: 'FILTERED',
  qsoIds: [],
  filters: {
    from: '2026-01-01',
    to: '',
    activityId: '',
    band: '20M',
    mode: '',
    call: '',
    keyword: ' Ja1 ',
    deleted: false,
  },
  format: 'ADX',
  corrections: [{ qsoId: 'qso/1', fieldName: 'QTH_INTL', value: '北京' }],
  versions: [{ qsoId: 'qso/1', version: 7 }],
  acknowledgeOmissions: true,
}

beforeEach(() => post.mockReset())

const sentRequest = {
  ...request,
  filters: {
    from: '2026-01-01',
    to: undefined,
    activityId: undefined,
    band: '20M',
    mode: undefined,
    call: undefined,
    keyword: 'Ja1',
    deleted: false,
  },
}

it('预览和下载保留范围、修正、版本及未输出确认，实例路径编码', async () => {
  const preview = {
    format: 'ADX',
    versions: request.versions,
    rows: [],
    issues: [],
    canDownload: true,
  }
  post.mockResolvedValueOnce({ data: preview })
  const blob = new Blob(['<ADX/>'], { type: 'application/xml' })
  post.mockResolvedValueOnce({
    data: blob,
    headers: { 'content-disposition': "attachment; filename*=UTF-8''%E6%97%A5%E5%BF%97.adx" },
  })

  expect(await exportApi.preview('radio/a', request)).toBe(preview)
  expect(post).toHaveBeenNthCalledWith(
    1,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/exports/preview',
    sentRequest,
  )
  expect(await exportApi.download('radio/a', request)).toEqual({ blob, filename: '日志.adx' })
  expect(post).toHaveBeenNthCalledWith(
    2,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/exports/download',
    sentRequest,
    { responseType: 'blob' },
  )
})

it('未设置筛选时不向日期解析器发送空字符串', async () => {
  post.mockResolvedValue({ data: {} })
  await exportApi.preview('radio/a', {
    ...request,
    filters: {
      from: '',
      to: '',
      activityId: '',
      band: '',
      mode: '',
      call: '  ',
      keyword: ' ',
      deleted: false,
    },
  })
  expect(JSON.parse(JSON.stringify(post.mock.calls[0]?.[1])).filters).toEqual({ deleted: false })
})

it('下载端点的 JSON 错误 Blob 可读取真实服务端消息与状态', async () => {
  const response = {
    data: new Blob([JSON.stringify({ message: '预览后记录已变更' })], {
      type: 'application/json',
    }),
    status: 409,
    headers: {},
  }
  const failure = await exportFailure(
    new AxiosError('Request failed', 'ERR_BAD_RESPONSE', undefined, null, response as never),
  )
  expect(failure).toEqual({ forbidden: false, status: 409, message: '预览后记录已变更' })
})

it('成功状态却返回 JSON 时拒绝当作下载文件', async () => {
  post.mockResolvedValue({
    data: new Blob([JSON.stringify({ message: '文件未生成' })], { type: 'application/json' }),
    headers: { 'content-type': 'application/json' },
  })
  await expect(exportApi.download('radio/a', request)).rejects.toThrow('文件未生成')
})

it.each(['CABRILLO_RST', 'CABRILLO_GRID'] as const)(
  'Cabrillo 布局 %s 下载保留服务端文件名，缺少文件名时使用 log 扩展名',
  async (format) => {
    const blob = new Blob(['START-OF-LOG: 3.0\nEND-OF-LOG:\n'], { type: 'text/plain' })
    post.mockResolvedValueOnce({
      data: blob,
      headers: { 'content-disposition': 'attachment; filename="contest.log"' },
    })
    expect(await exportApi.download('radio/a', { ...request, format })).toEqual({
      blob,
      filename: 'contest.log',
    })
    expect(post).toHaveBeenLastCalledWith(
      expect.any(String),
      { ...sentRequest, format },
      { responseType: 'blob' },
    )

    post.mockResolvedValueOnce({ data: blob, headers: {} })
    expect(await exportApi.download('radio/a', { ...request, format })).toEqual({
      blob,
      filename: 'qso-export.log',
    })
  },
)
