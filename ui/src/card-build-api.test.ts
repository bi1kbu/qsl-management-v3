import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import {
  canOpenCardBuild,
  cardBuildApi,
  cardBuildFilters,
  cardBuildSelection,
  hasCardBuildCallsigns,
} from './card-build-api'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn(), post: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)

beforeEach(() => {
  get.mockReset()
  post.mockReset()
})

it('任务读取端点编码实例和任务ID并传递分页', async () => {
  const page = { items: [], page: 2, size: 10, total: 0 }
  const task = { id: 'task-1' }
  const items = { items: [], page: 3, size: 10, total: 0 }
  get
    .mockResolvedValueOnce({ data: page })
    .mockResolvedValueOnce({ data: task })
    .mockResolvedValueOnce({ data: items })

  await expect(cardBuildApi.list('radio/a', 2, 10)).resolves.toBe(page)
  await expect(cardBuildApi.get('radio/a', 'task/1')).resolves.toBe(task)
  await expect(cardBuildApi.items('radio/a', 'task/1', 3, 10)).resolves.toBe(items)
  expect(get).toHaveBeenNthCalledWith(
    1,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/card-builds',
    { params: { page: 2, size: 10 } },
  )
  expect(get).toHaveBeenNthCalledWith(
    2,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/card-builds/task%2F1',
  )
  expect(get).toHaveBeenNthCalledWith(
    3,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/card-builds/task%2F1/items',
    { params: { page: 3, size: 10 } },
  )
})

it('创建草稿、确认与继续使用各自请求体和端点', async () => {
  const task = { id: 'task-1' }
  const input = {
    requestId: 'request-1',
    cardDesignId: 'design-1',
    scope: 'SELECTED' as const,
    qsoIds: ['qso-1'],
    filters: null,
  }
  const transition = { version: 4, designVersion: 2 }
  post.mockResolvedValue({ data: task })

  await expect(cardBuildApi.create('radio', input)).resolves.toBe(task)
  await expect(cardBuildApi.confirm('radio', 'task-1', transition)).resolves.toBe(task)
  await expect(cardBuildApi.continueTask('radio', 'task-1', transition)).resolves.toBe(task)
  expect(post).toHaveBeenNthCalledWith(
    1,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio/card-builds',
    input,
  )
  expect(post).toHaveBeenNthCalledWith(
    2,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio/card-builds/task-1/confirm',
    transition,
  )
  expect(post).toHaveBeenNthCalledWith(
    3,
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio/card-builds/task-1/continue',
    transition,
  )
})

it('过滤器转为建卡任务契约并移除删除筛选状态', () => {
  expect(
    cardBuildFilters({
      from: '2026-01-01',
      to: '2026-01-31',
      activityId: 'activity-1',
      band: '20m',
      mode: 'FT8',
      call: ' BI1ABC ',
      keyword: ' 1a ',
      deleted: true,
    }),
  ).toEqual({
    from: '2026-01-01',
    to: '2026-01-31',
    activityId: 'activity-1',
    band: '20m',
    mode: 'FT8',
    call: 'BI1ABC',
    keyword: '1a',
  })
})

it('SELECTED只发送手选QSO且filters为null，FILTERED清空QSO IDs并发送过滤器', () => {
  const filters = {
    from: '2026-01-01',
    to: '',
    activityId: 'activity-1',
    band: '',
    mode: 'FT8',
    call: ' BI1ABC ',
    keyword: ' 1a ',
    deleted: false,
  }
  expect(cardBuildSelection('SELECTED', ['qso-1', 'qso-2'], filters)).toEqual({
    scope: 'SELECTED',
    qsoIds: ['qso-1', 'qso-2'],
    filters: null,
  })
  expect(cardBuildSelection('FILTERED', ['qso-1'], filters)).toEqual({
    scope: 'FILTERED',
    qsoIds: [],
    filters: {
      from: '2026-01-01',
      to: null,
      activityId: 'activity-1',
      band: '',
      mode: 'FT8',
      call: 'BI1ABC',
      keyword: '1a',
    },
  })
})

it('无日期筛选发送null，避免空日期被服务器视为非法日期', () => {
  expect(
    cardBuildFilters({
      from: '',
      to: '',
      activityId: '',
      band: '',
      mode: '',
      call: '',
      keyword: '',
      deleted: false,
    }),
  ).toMatchObject({ from: null, to: null })
})

it('批量建卡入口要求P03、实例未封锁且当前不是已删除通联', () => {
  expect(canOpenCardBuild(true, false, false)).toBe(true)
  expect(canOpenCardBuild(false, false, false)).toBe(false)
  expect(canOpenCardBuild(true, true, false)).toBe(false)
  expect(canOpenCardBuild(true, false, true)).toBe(false)
})

it('建卡必须有双方完整呼号', () => {
  expect(hasCardBuildCallsigns('BI1ABC', 'JA1XYZ')).toBe(true)
  expect(hasCardBuildCallsigns(null, 'JA1XYZ')).toBe(false)
  expect(hasCardBuildCallsigns('BI1ABC', '  ')).toBe(false)
})
