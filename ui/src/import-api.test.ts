import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { importApi } from './import-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn(), post: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)

beforeEach(() => {
  get.mockReset()
  post.mockReset()
})

it('实例和批次路径均编码，预览格式与分页通过查询参数发送', async () => {
  const preview = { items: [], page: 2, size: 10, total: 0 }
  get.mockResolvedValue({ data: preview })

  expect(await importApi.preview('radio/a', 'batch 1', 'ADI_UTF8', 2, 10)).toBe(preview)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports/batch%201/preview',
    { params: { format: 'ADI_UTF8', page: 2, size: 10 } },
  )
})

it('上传保留文件和用户明确选择的格式', async () => {
  const batch = { id: 'batch-1' }
  post.mockResolvedValue({ data: batch })
  const file = new File(['<adif/>'], 'log.adx', { type: 'application/xml' })

  expect(await importApi.upload('radio/a', file, 'ADX')).toBe(batch)
  const [url, body] = post.mock.calls[0]
  expect(url).toBe('/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports')
  expect(body).toBeInstanceOf(FormData)
  expect((body as FormData).get('file')).toBe(file)
  expect((body as FormData).get('format')).toBe('ADX')
})

it('续传仅发送当前版本，确保服务端进行乐观并发检查', async () => {
  const batch = { id: 'batch-1', version: 7 }
  post.mockResolvedValue({ data: batch })

  expect(await importApi.continue('radio/a', 'batch-1', 7)).toBe(batch)
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports/batch-1/continue',
    { version: 7 },
  )
})

it('人工核对读取目标差异并提交逐字段选择及目标版本', async () => {
  get.mockResolvedValue({ data: { number: 4 } })
  post.mockResolvedValue({ data: { state: 'MERGED' } })

  await importApi.review('radio/a', 'batch 1', 4, 'qso/1', 2, 10)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports/batch%201/entries/4/review',
    { params: { targetId: 'qso/1', page: 2, size: 10 } },
  )

  const input = {
    version: 7,
    action: 'MERGE' as const,
    targetId: 'qso/1',
    targetVersion: 12,
    fieldChoices: { qth: 'EXISTING' as const },
    retainedChoices: { APP_NOTE: 'INCOMING' as const },
    confirmFrequencyConflict: true,
  }
  await importApi.resolve('radio/a', 'batch 1', 4, input)
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports/batch%201/entries/4/resolve',
    input,
  )
})

it('来源查询与原决定继续使用当前实例路径和版本', async () => {
  get.mockResolvedValue({ data: { origins: [], identities: [], retainedValues: [] } })
  post.mockResolvedValue({ data: { state: 'SKIPPED' } })

  await importApi.sources('radio/a', 'qso/1')
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/qsos/qso%2F1/sources',
  )
  await importApi.continueEntry('radio/a', 'batch 1', 4, 8)
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/imports/batch%201/entries/4/continue',
    { version: 8 },
  )
})

it.each(['CABRILLO_RST', 'CABRILLO_GRID'] as const)(
  'Cabrillo 上传、预览和确认均保留用户选择的布局 %s',
  async (format) => {
    post.mockResolvedValue({ data: { id: 'contest-batch' } })
    get.mockResolvedValue({ data: { items: [] } })
    const file = new File(['START-OF-LOG: 3.0\nEND-OF-LOG:\n'], 'contest.log', {
      type: 'text/plain',
    })
    await importApi.upload('radio/a', file, format)
    const body = post.mock.calls[0][1] as FormData
    expect(body.get('file')).toBe(file)
    expect(body.get('format')).toBe(format)

    await importApi.preview('radio/a', 'contest-batch', format)
    expect(get).toHaveBeenLastCalledWith(expect.any(String), {
      params: { format, page: 1, size: 20 },
    })
    const confirmation = {
      version: 1,
      format,
      activityId: null,
      sourceLabel: '',
      acknowledgeMissingIdentity: false,
      sourceLibrary: null,
      sourceIdField: null,
    }
    await importApi.confirm('radio/a', 'contest-batch', confirmation)
    expect(post).toHaveBeenLastCalledWith(expect.any(String), confirmation)
  },
)
